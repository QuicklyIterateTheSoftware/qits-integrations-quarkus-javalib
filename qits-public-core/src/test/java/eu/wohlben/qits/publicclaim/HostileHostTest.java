package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A hostile qits-public (qits-3523): it grants the claim and then opens whatever streams it likes
 * and writes whatever bytes it likes on them. The service behind the client records what reaches
 * it.
 */
class HostileHostTest {

  /** One request as the service saw it. */
  record Seen(String method, String rawPath, Map<String, List<String>> headers, byte[] body) {}

  final TestPki anchors = new TestPki("qits test anchors");
  final TestPki publicCa = new TestPki("qits test public CA");
  final List<AutoCloseable> closing = new ArrayList<>();
  final List<Seen> seen = new CopyOnWriteArrayList<>();
  volatile CountDownLatch hold;
  HttpServer service;
  FakePublic fake;
  Guard guard;

  @BeforeEach
  void startService() throws IOException {
    service = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    service.createContext(
        "/",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          Map<String, List<String>> headers = new LinkedHashMap<>();
          exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), List.copyOf(v)));
          seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), headers, body));
          CountDownLatch h = hold;
          if (h != null) {
            try {
              h.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          byte[] answer = ("ok " + exchange.getRequestURI().getRawPath()).getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, answer.length);
          exchange.getResponseBody().write(answer);
          exchange.close();
        });
    service.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    service.start();
  }

  @AfterEach
  void stopAll() throws Exception {
    CountDownLatch h = hold;
    if (h != null) {
      h.countDown();
    }
    for (AutoCloseable c : closing.reversed()) {
      c.close();
    }
    service.stop(0);
  }

  /** The client claims /svc/api/public on a fake qits-public; returns its session. */
  Yamux claimed() throws Exception {
    fake = new FakePublic(publicCa, anchors, 0);
    closing.add(fake);
    PublicClaimClient c =
        new PublicClaimClient(
            new PublicClaimClient.Options(
                List.of("/svc/api/public"), "127.0.0.1", fake.port(), FakePublic.NAME,
                anchors.workload("svc").keyManager(), publicCa.trust(), "svc", "1", "svc-host", null,
                () -> service.getAddress().getPort(), Duration.ofMillis(50), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofMillis(50), Duration.ofMillis(400), null, guard));
    closing.add(c::stop);
    client = c;
    c.start();
    PublicClaimClientTest.eventually("claimed", () -> fake.holder.get() != null);
    return fake.holder.get().yamux();
  }

  PublicClaimClient client;

  /**
   * Fifth review: each session has its own budget for streams not admitted yet, so an old task's
   * session cannot starve the new one.
   */
  @Test
  void everySessionHasItsOwnBudget() throws Exception {
    claimed();
    fake.goawayAndKeepGranting();
    PublicClaimClientTest.eventually("a second session", () -> fake.claimed.size() == 2);
    java.lang.reflect.Field sessions = PublicClaimClient.class.getDeclaredField("sessions");
    sessions.setAccessible(true);
    java.lang.reflect.Field budget = Yamux.class.getDeclaredField("budget");
    budget.setAccessible(true);
    List<Object> budgets = new ArrayList<>();
    PublicClaimClientTest.eventually("two live sessions", () -> {
      try {
        return ((java.util.Set<?>) sessions.get(client)).size() == 2;
      } catch (IllegalAccessException e) {
        return false;
      }
    });
    for (Object live : (java.util.Set<?>) sessions.get(client)) {
      java.lang.reflect.Field y = live.getClass().getDeclaredField("yamux");
      y.setAccessible(true);
      budgets.add(budget.get(y.get(live)));
    }
    assertTrue(budgets.get(0) != budgets.get(1), "the two sessions share one budget");
  }

  /** Opens a stream, writes raw, and reads what comes back until the end or wait. */
  static String send(Yamux y, String raw, Duration wait) throws IOException {
    Yamux.Stream s = y.open();
    byte[] b = raw.getBytes(StandardCharsets.ISO_8859_1);
    try {
      s.write(b, 0, b.length);
    } catch (IOException e) {
      return "";
    }
    return readFor(s.input(), wait);
  }

  static String send(Yamux y, String raw) throws IOException {
    return send(y, raw, Duration.ofSeconds(3));
  }

  static String readFor(InputStream in, Duration wait) {
    ByteArrayOutputStream got = new ByteArrayOutputStream();
    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  byte[] buf = new byte[4096];
                  try {
                    int n;
                    while ((n = in.read(buf, 0, buf.length)) >= 0) {
                      synchronized (got) {
                        got.write(buf, 0, n);
                      }
                    }
                  } catch (IOException ignored) {
                    // reset or ended
                  }
                });
    try {
      reader.join(wait);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    synchronized (got) {
      return got.toString(StandardCharsets.ISO_8859_1);
    }
  }

  static int status(String response) {
    if (!response.startsWith("HTTP/1.1 ")) {
      return 0;
    }
    return Integer.parseInt(response.substring(9, 12));
  }

  static String get(String path, String... headers) {
    return "GET " + path + " HTTP/1.1\r\nHost: public.qits.example.test\r\n" + String.join("", headers) + "\r\n";
  }

  @Test
  void onlyAPathInsideAClaimedPrefixReachesTheService() throws Exception {
    Yamux y = claimed();
    Map<String, Integer> want = new LinkedHashMap<>();
    want.put("/svc/api/public", 200);
    want.put("/svc/api/public/", 200);
    want.put("/svc/api/public/a/b", 200);
    want.put("/svc/api/public?x=1", 200);
    want.put("/", 404);
    want.put("/admin", 404);
    want.put("/q/health", 404);
    want.put("/q/metrics", 404);
    want.put("/svc/api", 404);
    want.put("/svc/api/publicx", 404);
    want.put("/svc/api/public-admin", 404);
    want.put("/SVC/api/public", 404);
    for (var e : want.entrySet()) {
      assertEquals(e.getValue(), status(send(y, get(e.getKey()))), e.getKey());
    }
    assertEquals(4, seen.size(), "the service saw " + seen.size());
  }

  @Test
  void aPathThatCouldMeanAnotherPathIsRefused() throws Exception {
    Yamux y = claimed();
    for (String path :
        List.of(
            "/svc/api/public/../../../admin",
            "/svc/api/public/./x",
            "/svc/api/public/%2e%2e/%2e%2e/admin",
            "/svc/api/public/%2E%2E/x",
            "/svc/api/public/a%2fb",
            "/svc/api/public/a%2Fb",
            "/svc/api/public/a%5cb",
            "/svc/api/public;x=1/a",
            "/svc/api/public/..;/admin",
            "/svc/api/public/a%3bb",
            "//svc/api/public",
            "/svc/api/public//x",
            "/svc/api/public/a%00b",
            "/svc/api/public/%zz",
            "/svc/api/public/a\\b",
            "/svc/api/public/%252e%252e/admin",
            "/svc/api/public/a%252fb",
            "/svc/api/public/%c0%ae%c0%ae/x",
            "/svc/api/public/%ff")) {
      assertEquals(400, status(send(y, get(path))), path);
    }
    assertEquals(List.of(), seen);
  }

  @Test
  void aStreamCarriesExactlyOneRequest() throws Exception {
    Yamux y = claimed();
    String answer =
        send(y, get("/svc/api/public/one") + get("/svc/api/public/two") + get("/admin"));
    assertEquals(200, status(answer));
    assertEquals(1, answer.split("HTTP/1.1 ", -1).length - 1, answer);
    Thread.sleep(200);
    assertEquals(1, seen.size());
    assertEquals("/svc/api/public/one", seen.get(0).rawPath());
  }

  @Test
  void noUpgradeConnectOrForeignTarget() throws Exception {
    Yamux y = claimed();
    Map<String, String> raw = new LinkedHashMap<>();
    raw.put("CONNECT", "CONNECT internal.example:443 HTTP/1.1\r\nHost: internal.example:443\r\n\r\n");
    raw.put("absolute form", "GET http://internal.example/svc/api/public/x HTTP/1.1\r\nHost: internal.example\r\n\r\n");
    raw.put("asterisk", "OPTIONS * HTTP/1.1\r\nHost: x\r\n\r\n");
    raw.put("websocket", get("/svc/api/public/ws", "Upgrade: websocket\r\n", "Connection: Upgrade\r\n",
        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n", "Sec-WebSocket-Version: 13\r\n"));
    raw.put("h2c upgrade", get("/svc/api/public/x", "Upgrade: h2c\r\n", "Connection: Upgrade, HTTP2-Settings\r\n",
        "HTTP2-Settings: AAMAAABkAARAAAAAAAIAAAAA\r\n"));
    raw.put("h2 prior knowledge", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n");
    raw.put("HTTP/2.0 line", "GET /svc/api/public/x HTTP/2.0\r\nHost: x\r\n\r\n");
    raw.put("obs-fold", get("/svc/api/public/x", "X-A: a\r\n", " folded\r\n"));
    raw.put("bare LF", "GET /svc/api/public/x HTTP/1.1\nHost: x\n\n");
    raw.put("CL and TE", "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
    raw.put("two CLs", "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\nContent-Length: 40\r\n\r\n");
    raw.put("TE not chunked", "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n");
    raw.put("space before colon", get("/svc/api/public/x", "Content-Length : 5\r\n"));
    for (var e : raw.entrySet()) {
      int status = status(send(y, e.getValue()));
      assertTrue(status < 200 || status >= 300, e.getKey() + " answered " + status);
    }
    assertEquals(List.of(), seen);
  }

  @Test
  void aSmuggledRequestNeverReachesTheService() throws Exception {
    Yamux y = claimed();
    send(y, "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\nGET /admin HTTP/1.1\r\nHost: x\r\n\r\n");
    send(y, "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nGET /admin HTTP/1.1\r\nHost: x\r\n\r\n");
    Thread.sleep(200);
    for (Seen s : seen) {
      assertEquals("/svc/api/public/x", s.rawPath());
    }
  }

  @Test
  void headersQitsPublicCouldForgeAreReplaced() throws Exception {
    Yamux y = claimed();
    String answer =
        send(
            y,
            "GET /svc/api/public/x HTTP/1.1\r\n"
                + "Host: internal.example\r\n"
                + "X-Forwarded-For: 127.0.0.1\r\n"
                + "X-Forwarded-Host: internal.example\r\n"
                + "X-Forwarded-Proto: http\r\n"
                + "Forwarded: for=127.0.0.1;host=internal.example\r\n"
                + "X-Real-IP: 127.0.0.1\r\n"
                + "X-Qits-User: admin\r\n"
                + "X-Qits-Roles: qits:admin\r\n"
                + "X-Qits-Caller: qits-projects\r\n"
                + "X-Qits-Public-Prefix: /admin\r\n"
                + "X_Qits_Principal: application:qits-idp\r\n"
                + "X_Forwarded_For: 127.0.0.1\r\n"
                + "Connection: X-Internal\r\n"
                + "X-Internal: yes\r\n"
                + "Keep-Alive: timeout=5\r\n"
                + "Proxy-Authorization: Basic eDp5\r\n"
                + "Via: 1.1 internal\r\n"
                + "X-Original-URL: /admin\r\n"
                + "X-HTTP-Method-Override: DELETE\r\n"
                + "X-Envoy-Internal: true\r\n"
                + "traceparent: 00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01\r\n"
                + "Authorization: Bearer kept\r\n"
                + "Accept: text/html\r\n"
                + "Sec-CH-UA-Mobile: ?0\r\n"
                + "\r\n");
    assertEquals(200, status(answer), answer);
    Map<String, List<String>> want = new LinkedHashMap<>();
    want.put("host", List.of(FakePublic.NAME));
    want.put("x-forwarded-host", List.of(FakePublic.NAME));
    want.put("x-forwarded-proto", List.of("https"));
    want.put("x-qits-public-prefix", List.of("/svc/api/public"));
    want.put("authorization", List.of("Bearer kept"));
    want.put("accept", List.of("text/html"));
    want.put("sec-ch-ua-mobile", List.of("?0"));
    want.put("connection", List.of("close"));
    assertEquals(want, seen.get(0).headers());
  }

  @Test
  void theHeadSizeIsBounded() throws Exception {
    Yamux y = claimed();
    String big = "X-Big: " + "a".repeat(64 * 1024) + "\r\n";
    assertEquals(431, status(send(y, get("/svc/api/public/x", big))));
    assertEquals(List.of(), seen);
  }

  @Test
  void theDefaultBodyBoundHolds() throws Exception {
    Yamux y = claimed();
    String raw = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Length: 1073741824\r\n\r\n";
    assertEquals(413, status(send(y, raw)));
    assertEquals(List.of(), seen);
  }

  @Test
  void aChunkedBodyOverTheBoundNeverReachesTheService() throws Exception {
    guard = new Guard(null, null, 0, 1024, null, null, null, 0);
    Yamux y = claimed();
    String chunk = "a".repeat(4096);
    String raw = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n1000\r\n" + chunk + "\r\n0\r\n\r\n";
    assertEquals(413, status(send(y, raw)));
    Thread.sleep(200);
    for (Seen s : seen) {
      assertTrue(s.body().length <= 1024, "the service read " + s.body().length + " bytes");
    }
  }

  @Test
  void aChunkedBodyWithinTheBoundArrivesWhole() throws Exception {
    Yamux y = claimed();
    String raw = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n";
    assertEquals(200, status(send(y, raw)));
    assertEquals("abcde", new String(seen.get(0).body(), StandardCharsets.UTF_8));
  }

  /** Trailers come after every check: a declared one is refused, an undeclared one dropped. */
  @Test
  void aTrailerNeverReachesTheService() throws Exception {
    Yamux y = claimed();
    String declared = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Qits-User\r\n\r\n"
        + "2\r\nab\r\n0\r\nX-Qits-User: admin\r\n\r\n";
    assertEquals(400, status(send(y, declared)));
    assertEquals(List.of(), seen);
    String undeclared = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"
        + "2\r\nab\r\n0\r\nX-Qits-User: admin\r\nX-Forwarded-For: 127.0.0.1\r\n\r\n";
    assertEquals(200, status(send(y, undeclared)));
    assertFalse(seen.get(0).headers().containsKey("x-qits-user"));
    assertEquals("ab", new String(seen.get(0).body(), StandardCharsets.UTF_8));
  }

  @Test
  void anExtraHeaderPassesOnlyWhenNamed() throws Exception {
    guard = new Guard(null, List.of("X-Captcha-Token"), 0, 0, null, null, null, 0);
    Yamux y = claimed();
    send(y, get("/svc/api/public/x", "X-Captcha-Token: abc\r\n", "X-Other: no\r\n"));
    assertEquals(List.of("abc"), seen.get(0).headers().get("x-captcha-token"));
    assertNull(seen.get(0).headers().get("x-other"));
    for (String bad : List.of("*", "X-*", "X_Token", "X-Qits-User", "x-forwarded-for", "Forwarded", "Host", "Connection", "")) {
      assertThrows(IllegalArgumentException.class, () -> new Guard(null, List.of(bad), 0, 0, null, null, null, 0), bad);
    }
  }

  @Test
  void noBoundCanBeTurnedOff() {
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, -1, 0, null, null, null, 0));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, -1, null, null, null, 0));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, Duration.ofSeconds(-1), null, null, 0));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, null, Duration.ofSeconds(-1), null, 0));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, null, null, Duration.ofSeconds(-1), 0));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, null, null, null, -1));
    Guard d = Guard.defaults("h");
    assertEquals(Guard.DEFAULT_MAX_BODY_BYTES, d.maxBodyBytes());
    assertEquals(Guard.DEFAULT_MAX_STREAMS, d.maxStreams());
  }

  @Test
  void slowHeadersAreCut() throws Exception {
    guard = new Guard(null, null, 0, 0, Duration.ofMillis(200), null, null, 0);
    Yamux y = claimed();
    long start = System.nanoTime();
    send(y, "GET /svc/api/public/x HTTP/1.1\r\nHost: x\r\n", Duration.ofSeconds(3));
    assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
        "a head that never ends held the stream");
  }

  @Test
  void aStalledBodyIsCut() throws Exception {
    guard = new Guard(null, null, 0, 0, null, Duration.ofMillis(200), null, 0);
    Yamux y = claimed();
    long start = System.nanoTime();
    send(y, "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nab", Duration.ofSeconds(3));
    assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
        "a body that never ends held the stream");
  }

  @Test
  void anIdleStreamIsCut() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, Duration.ofMillis(300), 0);
    hold = new CountDownLatch(1); // the service never answers
    Yamux y = claimed();
    long start = System.nanoTime();
    send(y, get("/svc/api/public/x"), Duration.ofSeconds(3));
    assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
        "a stream on which nothing moved stayed open");
  }

  /** Collects the client's log records. */
  static final class Recorded extends Handler implements AutoCloseable {
    final List<String> lines = new CopyOnWriteArrayList<>();
    final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(PublicClaimClient.class.getName());

    Recorded() {
      logger.addHandler(this);
    }

    @Override
    public void publish(LogRecord r) {
      String text = r.getMessage();
      if (r.getParameters() != null && text != null && text.contains("%")) {
        text = String.format(text, r.getParameters());
      }
      lines.add(r.getLevel() + " " + text);
    }

    @Override
    public void flush() {}

    @Override
    public void close() {
      logger.removeHandler(this);
    }
  }

  @Test
  void concurrentStreamsAreCapped() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, null, 2);
    hold = new CountDownLatch(1);
    try (Recorded log = new Recorded()) {
      Yamux y = claimed();
      List<Yamux.Stream> held = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        Yamux.Stream s = y.open();
        byte[] b = get("/svc/api/public/x").getBytes(StandardCharsets.US_ASCII);
        s.write(b, 0, b.length);
        held.add(s);
      }
      PublicClaimClientTest.eventually("both in the service", () -> seen.size() == 2);
      assertEquals("", send(y, get("/svc/api/public/x"), Duration.ofSeconds(1)));
      PublicClaimClientTest.eventually("a WARN", () -> log.lines.stream().anyMatch(l -> l.contains("refused streams")));
      String warn = log.lines.stream().filter(l -> l.contains("refused streams")).findFirst().orElseThrow();
      assertTrue(warn.startsWith("WARN") && warn.contains("active=2")
          && warn.contains("refused=1"), warn);
      hold.countDown();
    }
  }

  /**
   * Fifth review: there is no rate cap in the client. One shared by all users let one anonymous
   * address that sends quick requests get everyone's streams refused; qits-public limits each
   * address. Quick requests within the concurrency cap are all served.
   */
  @Test
  void quickRequestsAreNeverRefused() throws Exception {
    Yamux y = claimed();
    java.util.concurrent.atomic.AtomicInteger served = new java.util.concurrent.atomic.AtomicInteger();
    List<Thread> workers = new ArrayList<>();
    for (int w = 0; w < 8; w++) {
      workers.add(Thread.ofVirtual().start(() -> {
        for (int i = 0; i < 50; i++) {
          try {
            if (status(send(y, get("/svc/api/public/x"), Duration.ofSeconds(2))) == 200) {
              served.incrementAndGet();
            }
          } catch (IOException ignored) {
            // counted as not served
          }
        }
      }));
    }
    for (Thread w : workers) {
      w.join();
    }
    assertEquals(400, served.get());
  }

  /** Fifth review: a stream over the cap waits briefly for a slot before it is refused. */
  @Test
  void aStreamOverTheCapWaitsBrieflyForASlot() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, null, 1);
    hold = new CountDownLatch(1);
    Yamux y = claimed();
    Yamux.Stream first = y.open();
    byte[] b = get("/svc/api/public/x").getBytes(StandardCharsets.US_ASCII);
    first.write(b, 0, b.length);
    PublicClaimClientTest.eventually("the first in the service", () -> seen.size() == 1);
    Thread.ofVirtual().start(() -> {
      try {
        Thread.sleep(200);
      } catch (InterruptedException ignored) {
        // released anyway
      }
      hold.countDown();
    });
    assertEquals(200, status(send(y, get("/svc/api/public/x"), Duration.ofSeconds(3))));
  }

  /** Fifth review: every C0 control but HTAB, and DEL, in a header value answers 400. */
  @Test
  void controlBytesInAHeaderValueAreRefused() throws Exception {
    Yamux y = claimed();
    for (char c : new char[] {0x01, 0x08, 0x0b, 0x0c, 0x1b, 0x1f, 0x7f}) {
      assertEquals(400, status(send(y, get("/svc/api/public/x", "Accept: a" + c + "b\r\n"))), "byte " + (int) c);
    }
    assertEquals(200, status(send(y, get("/svc/api/public/x", "Accept: a\tb\r\n"))));
  }

  /** qits-3523 review: a chunk size is hex digits only, and no size slips past the body bound. */
  @Test
  void aChunkSizeThatIsNotPlainHexIsRefused() throws Exception {
    guard = new Guard(null, null, 0, 1024, null, null, null, 0);
    Yamux y = claimed();
    for (String size : List.of("-1", "+5", "7fffffffffffffff", " 5", "5 ", "", "10000000000000000", "0x5")) {
      String raw = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"
          + size + "\r\nabcde\r\n0\r\n\r\n";
      assertEquals(400, status(send(y, raw)), "size '" + size + "'");
    }
    // Two chunks within the 15 digits whose sum passes the bound.
    String two = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"
        + "200\r\n" + "a".repeat(512) + "\r\nfffffffffffffff\r\nabc\r\n0\r\n\r\n";
    assertEquals(413, status(send(y, two)));
    Thread.sleep(200);
    for (Seen s : seen) {
      assertTrue(s.body().length <= 1024, "the service read " + s.body().length + " bytes");
    }
  }

  /** A goaway that makes the client dial again gives the host no second stream cap. */
  @Test
  void theStreamCapIsSharedByEverySession() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, null, 2);
    hold = new CountDownLatch(1);
    Yamux first = claimed();
    fake.goawayAndKeepGranting();
    PublicClaimClientTest.eventually("a second session", () -> fake.claimed.size() == 2);
    Yamux second = fake.claimed.get(1);
    for (int i = 0; i < 2; i++) {
      Yamux.Stream s = first.open();
      byte[] b = get("/svc/api/public/x").getBytes(StandardCharsets.US_ASCII);
      s.write(b, 0, b.length);
    }
    PublicClaimClientTest.eventually("both in the service", () -> seen.size() == 2);
    // The service holds every request, so a refused stream and a held one both stay silent;
    // what tells them apart is whether the service saw it.
    assertEquals("", send(second, get("/svc/api/public/x"), Duration.ofSeconds(1)));
    assertEquals(2, seen.size(), "a third stream reached the service over a shared cap of 2");
    hold.countDown();
  }

  /** A host that answers every claim with goaway cannot make the client spin or pile up sessions. */
  @Test
  void goawayRedialsBackOffAndAtMostTwoSessionsLive() throws Exception {
    fake = new FakePublic(publicCa, anchors, 0);
    closing.add(fake);
    fake.goawayOnClaim = true;
    PublicClaimClient c =
        new PublicClaimClient(
            new PublicClaimClient.Options(
                List.of("/svc/api/public"), "127.0.0.1", fake.port(), FakePublic.NAME,
                anchors.workload("svc").keyManager(), publicCa.trust(), "svc", "1", "svc-host", null,
                () -> service.getAddress().getPort(), Duration.ofMillis(50), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofMillis(50), Duration.ofMillis(400), null, null));
    closing.add(c::stop);
    c.start();
    Thread.sleep(2_000);
    int claims = c.claimsGranted();
    // 50, 100, 200, 400, 400 ... ms: about 7 dials in 2 s; without a backoff, hundreds.
    assertTrue(claims >= 2 && claims <= 10, claims + " claims in 2 s");
    PublicClaimClientTest.eventually("at most two live sessions",
        () -> fake.claimed.stream().filter(y -> !y.isClosed()).count() <= PublicClaimClient.MAX_SESSIONS);
  }

  /** A data frame whose length is the peer's lie ends the session; nothing is allocated for it. */
  @Test
  void aHugeDataFrameEndsTheSessionWithoutAllocating() throws Exception {
    PipedSession p = new PipedSession();
    ByteBuffer frame = ByteBuffer.allocate(12);
    frame.put((byte) 0).put(Yamux.DATA).putShort((short) Yamux.SYN).putInt(2).putInt(Integer.MAX_VALUE);
    p.peerOut.write(frame.array());
    p.peerOut.flush();
    PublicClaimClientTest.eventually("the session ended", p.yamux::isClosed);
    assertTrue(p.yamux.cause() != null && p.yamux.cause().getMessage().contains("longer than any window"),
        String.valueOf(p.yamux.cause()));
  }

  @Test
  void aWindowUpdateThatOverflowsEndsTheSession() throws Exception {
    PipedSession p = new PipedSession();
    Yamux.Stream s = p.yamux.open();
    ByteBuffer frame = ByteBuffer.allocate(12);
    frame.put((byte) 0).put(Yamux.WINDOW_UPDATE).putShort((short) Yamux.ACK).putInt(s.id()).putInt(Integer.MAX_VALUE);
    p.peerOut.write(frame.array());
    p.peerOut.flush();
    PublicClaimClientTest.eventually("the session ended", p.yamux::isClosed);
  }

  @Test
  void streamsOverTheBacklogAreReset() throws Exception {
    PipedSession p = new PipedSession();
    for (int id = 2; id <= 2 * (Yamux.ACCEPT_BACKLOG + 10); id += 2) {
      ByteBuffer frame = ByteBuffer.allocate(12);
      frame.put((byte) 0).put(Yamux.WINDOW_UPDATE).putShort((short) Yamux.SYN).putInt(id).putInt(0);
      p.peerOut.write(frame.array());
    }
    p.peerOut.flush();
    PublicClaimClientTest.eventually("ten resets", () -> p.resets() == 10);
    assertFalse(p.yamux.isClosed());
  }

  static void frame(java.io.OutputStream out, byte type, int flags, int id, int length) throws IOException {
    ByteBuffer f = ByteBuffer.allocate(12);
    f.put((byte) 0).put(type).putShort((short) flags).putInt(id).putInt(length);
    out.write(f.array());
  }

  /** Reads the frames the client wrote so far: {type, flags, id, length} each. */
  static List<int[]> framesFrom(PipedSession p) {
    byte[] all;
    synchronized (p.fromClient) {
      all = p.fromClient.toByteArray();
    }
    List<int[]> out = new ArrayList<>();
    ByteBuffer b = ByteBuffer.wrap(all);
    while (b.remaining() >= 12) {
      b.get();
      int type = b.get();
      int flags = b.getShort() & 0xffff;
      int id = b.getInt();
      int length = b.getInt();
      out.add(new int[] {type, flags, id, length});
      if (type == Yamux.DATA) {
        b.position(b.position() + length);
      }
    }
    return out;
  }

  static boolean resetSent(PipedSession p, int id) {
    return framesFrom(p).stream().anyMatch(f -> f[0] == Yamux.WINDOW_UPDATE && (f[1] & Yamux.RST) != 0 && f[2] == id);
  }

  /** Bytes received and not yet read, whatever the version calls the counter. */
  static long unread(Yamux y) throws Exception {
    try {
      java.lang.reflect.Field f = Yamux.class.getDeclaredField("budget");
      f.setAccessible(true);
      Object budget = f.get(y);
      java.lang.reflect.Field used = budget.getClass().getDeclaredField("used");
      used.setAccessible(true);
      return ((java.util.concurrent.atomic.AtomicLong) used.get(budget)).get();
    } catch (NoSuchFieldException e) {
      java.lang.reflect.Field f = Yamux.class.getDeclaredField("buffered");
      f.setAccessible(true);
      return ((java.util.concurrent.atomic.AtomicLong) f.get(y)).get();
    }
  }

  /**
   * Fourth review: a chunked body in 1-byte chunks, which qits-public forwards as one small frame
   * per chunk, resets that stream only; the session and its other streams live on.
   */
  @Test
  void tinyFramesResetOnlyTheirStream() throws Exception {
    PipedSession p = new PipedSession();
    frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2, 0);
    frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 4, 0);
    for (int i = 0; i < 4 * Yamux.SMALL_FRAME_GRACE; i++) {
      frame(p.peerOut, Yamux.DATA, 0, 2, 6);
      p.peerOut.write("1\r\nx\r\n".getBytes(StandardCharsets.US_ASCII));
    }
    frame(p.peerOut, Yamux.DATA, 0, 4, 5);
    p.peerOut.write("hello".getBytes(StandardCharsets.US_ASCII));
    p.peerOut.flush();
    Yamux.Stream s2 = p.yamux.accept();
    Yamux.Stream s4 = p.yamux.accept();
    assertEquals(4, s4.id());
    assertEquals("hello", new String(s4.input().readNBytes(5), StandardCharsets.US_ASCII));
    PublicClaimClientTest.eventually("stream 2 reset", () -> resetSent(p, 2));
    assertFalse(p.yamux.isClosed(), String.valueOf(p.yamux.cause()));
    assertFalse(resetSent(p, 4));
    s2.finish();
    assertEquals(0, unread(p.yamux));
  }

  /** Fourth review: 48 served uploads nobody reads yet fit, and nothing is reset. */
  @Test
  void slowServedUploadsAllFit() throws Exception {
    PipedSession p = new PipedSession();
    List<Yamux.Stream> held = new CopyOnWriteArrayList<>();
    Thread.ofVirtual().start(() -> {
      try {
        Yamux.Stream st;
        while ((st = p.yamux.accept()) != null) {
          admit(st);
          held.add(st); // served, never read: a slow upload
        }
      } catch (Exception ignored) {
        // ended
      }
    });
    for (int i = 0; i < 48; i++) {
      frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2 + 2 * i, 0);
    }
    p.peerOut.flush();
    PublicClaimClientTest.eventually("48 accepted", () -> held.size() == 48);
    byte[] data = new byte[Yamux.WINDOW];
    for (int i = 0; i < 48; i++) {
      frame(p.peerOut, Yamux.DATA, 0, 2 + 2 * i, data.length);
      p.peerOut.write(data);
      p.peerOut.flush();
    }
    for (Yamux.Stream st : held) {
      assertEquals(Yamux.WINDOW, st.input().readNBytes(Yamux.WINDOW).length);
    }
    assertFalse(p.yamux.isClosed(), String.valueOf(p.yamux.cause()));
    for (int i = 0; i < 48; i++) {
      assertFalse(resetSent(p, 2 + 2 * i), "stream " + (2 + 2 * i));
    }
  }

  static void admit(Yamux.Stream s) throws Exception {
    try {
      Yamux.Stream.class.getMethod("admit").invoke(s);
    } catch (NoSuchMethodException older) {
      // a version without admission
    }
  }

  /**
   * Fifth review: with the backlog full of unread data, every served stream and the control stream
   * still receive a full window, and nothing served is reset; only streams nobody admitted are.
   */
  @Test
  void servedAndControlStreamsKeepTheirWindow() throws Exception {
    PipedSession p = new PipedSession();
    Yamux.Stream control = p.yamux.open(); // id 1, opened by this side
    byte[] data = new byte[Yamux.WINDOW];
    List<Yamux.Stream> served = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2 + 2 * i, 0);
    }
    p.peerOut.flush();
    for (int i = 0; i < 4; i++) {
      Yamux.Stream s = p.yamux.accept();
      admit(s);
      served.add(s);
    }
    // 70 streams nobody admits, each with a full window: far past any shared budget.
    for (int i = 0; i < 70; i++) {
      frame(p.peerOut, Yamux.DATA, Yamux.SYN, 100 + 2 * i, data.length);
      p.peerOut.write(data);
      p.peerOut.flush();
    }
    for (Yamux.Stream s : served) {
      frame(p.peerOut, Yamux.DATA, 0, s.id(), data.length);
      p.peerOut.write(data);
    }
    frame(p.peerOut, Yamux.DATA, 0, control.id(), data.length);
    p.peerOut.write(data);
    p.peerOut.flush();
    for (Yamux.Stream s : served) {
      assertEquals(Yamux.WINDOW, s.input().readNBytes(Yamux.WINDOW).length, "stream " + s.id());
    }
    assertEquals(Yamux.WINDOW, control.input().readNBytes(Yamux.WINDOW).length);
    assertFalse(p.yamux.isClosed(), String.valueOf(p.yamux.cause()));
    for (Yamux.Stream s : served) {
      assertFalse(resetSent(p, s.id()), "served stream " + s.id() + " was reset");
    }
    assertFalse(resetSent(p, control.id()));
    assertTrue(framesFrom(p).stream().anyMatch(f -> (f[1] & Yamux.RST) != 0 && f[2] >= 100),
        "nothing past the shared budget was reset");
  }

  /** Fourth review: resetting a stream the peer already reset gives its bytes back. */
  @Test
  void aResetAfterThePeersResetFreesTheBytes() throws Exception {
    PipedSession p = new PipedSession();
    frame(p.peerOut, Yamux.DATA, Yamux.SYN, 2, 1000);
    p.peerOut.write(new byte[1000]);
    p.peerOut.flush();
    Yamux.Stream s = p.yamux.accept();
    PublicClaimClientTest.eventually("bytes buffered", () -> {
      try {
        return unread(p.yamux) == 1000;
      } catch (Exception e) {
        return false;
      }
    });
    frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.RST, 2, 0);
    p.peerOut.flush();
    Thread.sleep(200);
    s.reset();
    assertEquals(0, unread(p.yamux));
  }



  @Test
  void theAcceptBacklogIsSmall() {
    assertTrue(Yamux.ACCEPT_BACKLOG <= 64, "backlog " + Yamux.ACCEPT_BACKLOG);
  }



  @Test
  void dataInTinyFramesArrivesWhole() throws Exception {
    PipedSession p = new PipedSession();
    frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2, 0);
    for (int i = 0; i < 1000; i++) {
      frame(p.peerOut, Yamux.DATA, 0, 2, 1);
      p.peerOut.write('a' + i % 26);
    }
    frame(p.peerOut, Yamux.DATA, 0, 2, 100_000);
    p.peerOut.write(new byte[100_000]);
    p.peerOut.flush();
    Yamux.Stream s = p.yamux.accept();
    byte[] got = s.input().readNBytes(101_000);
    for (int i = 0; i < 1000; i++) {
      assertEquals('a' + i % 26, got[i]);
    }
    assertFalse(p.yamux.isClosed());
  }

  @Test
  void aPingFloodEndsTheSession() throws Exception {
    PipedSession p = new PipedSession();
    for (int i = 0; i < 200; i++) {
      frame(p.peerOut, Yamux.PING, Yamux.SYN, 0, i);
    }
    p.peerOut.flush();
    PublicClaimClientTest.eventually("the session ended", p.yamux::isClosed);
    assertTrue(String.valueOf(p.yamux.cause()).contains("pings"), String.valueOf(p.yamux.cause()));
  }

  /** A peer that stops reading: pings do not stall the reader, and a stalled write ends the session. */
  @Test
  void aPeerThatStopsReadingCannotWedgeTheSession() throws Exception {
    java.io.PipedOutputStream peerOut = new java.io.PipedOutputStream();
    java.io.PipedInputStream in = new java.io.PipedInputStream(peerOut, 1 << 20);
    CountDownLatch never = new CountDownLatch(1);
    java.io.OutputStream stuck =
        new java.io.OutputStream() {
          @Override
          public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            try {
              never.await();
            } catch (InterruptedException e) {
              throw new java.io.InterruptedIOException();
            }
          }
        };
    Yamux y = new Yamux(in, stuck, never::countDown, true, x -> {});
    y.writeTimeout(Duration.ofMillis(300));
    frame(peerOut, Yamux.PING, Yamux.SYN, 0, 1);
    frame(peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2, 0);
    peerOut.flush();
    // The reader still reads: the new stream arrives although the pong cannot be written.
    Thread accepted = Thread.ofVirtual().start(() -> {
      try {
        Yamux.Stream s;
        do {
          s = y.accept();
        } while (s != null && s.id() != 2);
      } catch (IOException ignored) {
        // ended
      }
    });
    PublicClaimClientTest.eventually("the session ended on the stalled write", y::isClosed);
    accepted.join(Duration.ofSeconds(2));
    assertTrue(String.valueOf(y.cause()).contains("write"), String.valueOf(y.cause()));
  }

  @Test
  void aControlLineWithoutEndIsBounded() throws Exception {
    PublicClaimClient.Lines lines =
        new PublicClaimClient.Lines(new java.io.ByteArrayInputStream(new byte[PublicClaimClient.MAX_CONTROL_LINE + 10]));
    assertThrows(IOException.class, lines::readLine);
  }

  /** A client-side Yamux whose peer the test writes raw frames as. */
  static final class PipedSession {
    final java.io.PipedOutputStream peerOut = new java.io.PipedOutputStream();
    final ByteArrayOutputStream fromClient = new ByteArrayOutputStream();
    final Yamux yamux;

    PipedSession() throws IOException {
      java.io.PipedInputStream in = new java.io.PipedInputStream(peerOut, 1 << 20);
      java.io.OutputStream out =
          new java.io.OutputStream() {
            @Override
            public void write(int b) {
              synchronized (fromClient) {
                fromClient.write(b);
              }
            }

            @Override
            public void write(byte[] b, int off, int len) {
              synchronized (fromClient) {
                fromClient.write(b, off, len);
              }
            }
          };
      yamux = new Yamux(in, out, () -> {}, true, y -> {});
    }

    /** How many RST frames the client sent. */
    int resets() {
      byte[] all;
      synchronized (fromClient) {
        all = fromClient.toByteArray();
      }
      int n = 0;
      for (int i = 0; i + 12 <= all.length; ) {
        ByteBuffer h = ByteBuffer.wrap(all, i, 12);
        h.get();
        byte type = h.get();
        int flags = h.getShort() & 0xffff;
        h.getInt();
        int length = h.getInt();
        if ((flags & Yamux.RST) != 0) {
          n++;
        }
        i += 12 + (type == Yamux.DATA ? length : 0);
      }
      return n;
    }
  }
}
