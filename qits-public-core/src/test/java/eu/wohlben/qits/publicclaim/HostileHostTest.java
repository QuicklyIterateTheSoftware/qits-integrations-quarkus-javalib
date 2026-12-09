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
    want.put("accept", List.of("text/html"));
    want.put("sec-ch-ua-mobile", List.of("?0"));
    want.put("connection", List.of("close"));
    assertEquals(want, seen.get(0).headers());
  }

  /** Seventh review: no platform credential reaches the service with a public request. */
  @Test
  void aPublicRequestReachesTheServiceAnonymous() throws Exception {
    Yamux y = claimed();
    String answer =
        send(
            y,
            "GET /svc/api/public/x HTTP/1.1\r\n"
                + "Host: x\r\n"
                + "Authorization: Bearer eyJhbGciOiJSUzI1NiJ9.e30.sig\r\n"
                + "Cookie: theme=dark; qits-session=stolen; QITS-SESSION=upper\r\n"
                + "Cookie: qits-device=dev;tz=CET\r\n"
                + "X-Forwarded-User: admin\r\n"
                + "X-Remote-User: admin\r\n"
                + "Sec-WebSocket-Protocol: qits.bearer.abc\r\n"
                + "\r\n");
    assertEquals(200, status(answer), answer);
    Map<String, List<String>> h = seen.get(0).headers();
    assertNull(h.get("authorization"), "Authorization reached the service");
    assertEquals(List.of("theme=dark; tz=CET"), h.get("cookie"));
    assertNull(h.get("x-forwarded-user"));
    assertNull(h.get("x-remote-user"));
    assertNull(h.get("sec-websocket-protocol"));
    assertThrows(IllegalArgumentException.class,
        () -> new Guard(null, List.of("Authorization"), 0, 0, null, null, null, 0, null));
  }

  /**
   * Eighth review: the client writes Cookie anew from the pairs that parse strictly, so no spelling
   * of a platform cookie reaches the service, read raw or by Netty's decoders.
   */
  @Test
  void noSpellingOfAPlatformCookieReachesTheService() throws Exception {
    Yamux y = claimed();
    for (String cookie : HostileCookies.ATTACKS) {
      seen.clear();
      String answer = send(y, get("/svc/api/public/x", "Cookie: " + cookie + "\r\n"));
      if (status(answer) == 400) {
        continue;
      }
      assertEquals(200, status(answer), cookie);
      List<String> got = seen.get(0).headers().get("cookie");
      String header = got == null ? null : String.join("; ", got);
      assertEquals(List.of(), HostileCookies.platformCookiesIn(header), "sent " + cookie.replace("\0", "\\0"));
    }
    seen.clear();
    send(y, get("/svc/api/public/x",
        "Cookie: theme=dark;  tz=CET; a=\"q\"; $x=1; b=c d; c=d; e.f=1; g%2Dh=1; i_j=2; "
            + "k=" + "v".repeat(PublicCookies.MAX_VALUE + 1) + "; " + "n".repeat(PublicCookies.MAX_NAME + 1) + "=1\r\n"));
    assertEquals(List.of("theme=dark; a=\"q\"; c=d; i_j=2"), seen.get(0).headers().get("cookie"),
        "only the pairs that parse, written anew");
    seen.clear();
    send(y, get("/svc/api/public/x", "Cookie: " + "a=b; ".repeat(PublicCookies.MAX_PAIRS) + "c=d\r\n"));
    assertNull(seen.get(0).headers().get("cookie"), "too many pairs: no cookies at all");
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
    guard = new Guard(null, null, 0, 1024, null, null, null, 0, null);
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

  /**
   * Ninth review: the body bound counts the bytes the client splices, so a compressed body would
   * pass it and grow past it in a service that decompresses. Any Content-Encoding but identity is
   * refused with 415, and the header never reaches the service.
   */
  @Test
  void aCompressedBodyIsRefused() throws Exception {
    Yamux y = claimed();
    for (String encoding :
        List.of("gzip", "GZIP", "deflate", "br", "zstd", "identity, gzip", "x-gzip", "compress")) {
      String raw = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Encoding: " + encoding
          + "\r\nContent-Length: 2\r\n\r\nab";
      assertEquals(415, status(send(y, raw)), encoding);
    }
    String twice = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Encoding: identity\r\n"
        + "Content-Encoding: gzip\r\nContent-Length: 2\r\n\r\nab";
    assertEquals(415, status(send(y, twice)));
    assertEquals(List.of(), seen);
    for (String encoding : List.of("", "Content-Encoding: identity\r\n", "Content-Encoding: Identity\r\n")) {
      seen.clear();
      String raw = "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\n" + encoding
          + "Content-Length: 2\r\n\r\nab";
      assertEquals(200, status(send(y, raw)), encoding);
      assertNull(seen.get(0).headers().get("content-encoding"), encoding);
      assertEquals("ab", new String(seen.get(0).body(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void anExtraHeaderPassesOnlyWhenNamed() throws Exception {
    guard = new Guard(null, List.of("X-Captcha-Token"), 0, 0, null, null, null, 0, null);
    Yamux y = claimed();
    send(y, get("/svc/api/public/x", "X-Captcha-Token: abc\r\n", "X-Other: no\r\n"));
    assertEquals(List.of("abc"), seen.get(0).headers().get("x-captcha-token"));
    assertNull(seen.get(0).headers().get("x-other"));
    for (String bad : List.of("*", "X-*", "X_Token", "X-Qits-User", "x-forwarded-for", "Forwarded", "Host", "Connection", "")) {
      assertThrows(IllegalArgumentException.class, () -> new Guard(null, List.of(bad), 0, 0, null, null, null, 0, null), bad);
    }
  }

  @Test
  void noBoundCanBeTurnedOff() {
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, -1, 0, null, null, null, 0, null));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, -1, null, null, null, 0, null));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, Duration.ofSeconds(-1), null, null, 0, null));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, null, Duration.ofSeconds(-1), null, 0, null));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, null, null, Duration.ofSeconds(-1), 0, null));
    assertThrows(IllegalArgumentException.class, () -> new Guard(null, null, 0, 0, null, null, null, -1, null));
    Guard d = Guard.defaults("h");
    assertEquals(Guard.DEFAULT_MAX_BODY_BYTES, d.maxBodyBytes());
    assertEquals(Guard.DEFAULT_MAX_STREAMS, d.maxStreams());
  }

  @Test
  void slowHeadersAreCut() throws Exception {
    guard = new Guard(null, null, 0, 0, Duration.ofMillis(200), null, null, 0, null);
    Yamux y = claimed();
    long start = System.nanoTime();
    send(y, "GET /svc/api/public/x HTTP/1.1\r\nHost: x\r\n", Duration.ofSeconds(3));
    assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
        "a head that never ends held the stream");
  }

  @Test
  void aStalledBodyIsCut() throws Exception {
    guard = new Guard(null, null, 0, 0, null, Duration.ofMillis(200), null, 0, null);
    Yamux y = claimed();
    long start = System.nanoTime();
    send(y, "POST /svc/api/public/x HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nab", Duration.ofSeconds(3));
    assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
        "a body that never ends held the stream");
  }

  @Test
  void anIdleStreamIsCut() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, Duration.ofMillis(300), 0, null);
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
    guard = new Guard(null, null, 0, 0, null, null, null, 2, null);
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

  /**
   * Review note: the accept loop never waits. A stream over the cap gets a 503 at once, and a burst
   * over the cap delays no stream behind it (no head-of-line blocking).
   */
  @Test
  void aBurstOverTheCapDelaysNobody() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, null, 1, null);
    hold = new CountDownLatch(1);
    Yamux y = claimed();
    Yamux.Stream first = y.open();
    byte[] b = get("/svc/api/public/x").getBytes(StandardCharsets.US_ASCII);
    first.write(b, 0, b.length);
    PublicClaimClientTest.eventually("the first in the service", () -> seen.size() == 1);
    List<Thread> burst = new ArrayList<>();
    List<Integer> codes = new CopyOnWriteArrayList<>();
    long start = System.nanoTime();
    for (int i = 0; i < 20; i++) {
      burst.add(Thread.ofVirtual().start(() -> {
        try {
          codes.add(status(send(y, get("/svc/api/public/x"), Duration.ofSeconds(5))));
        } catch (IOException e) {
          codes.add(-1);
        }
      }));
    }
    for (Thread t : burst) {
      t.join();
    }
    long took = (System.nanoTime() - start) / 1_000_000;
    assertEquals(20, codes.size());
    for (int c : codes) {
      assertEquals(0, c, "a stream over the cap must be reset: " + codes);
    }
    assertTrue(took < 1000, "20 refusals took " + took + " ms");
    hold.countDown();
    Thread.sleep(50);
    long begin = System.nanoTime();
    assertEquals(200, status(send(y, get("/svc/api/public/x"), Duration.ofSeconds(3))));
    long after = (System.nanoTime() - begin) / 1_000_000;
    assertTrue(after < 300, "the stream after the burst waited " + after + " ms");
  }

  /**
   * Review note: a burst of anonymous requests far over the cap, through a correct qits-public that
   * reads each answer and closes each stream, never ends the session: only the surplus streams are
   * refused (503, or reset past the accept backlog).
   */
  @Test
  void aBurstThroughACorrectHostNeverEndsTheSession() throws Exception {
    guard = new Guard(null, null, 0, 0, null, null, null, 2, null);
    Yamux y = claimed();
    for (int n : new int[] {10 * 2, 400}) {
      List<Thread> burst = new ArrayList<>();
      java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
      java.util.concurrent.atomic.AtomicInteger other = new java.util.concurrent.atomic.AtomicInteger();
      for (int i = 0; i < n; i++) {
        burst.add(Thread.ofVirtual().start(() -> {
          try {
            int c = status(send(y, get("/svc/api/public/x"), Duration.ofSeconds(5)));
            if (c == 200) {
              ok.incrementAndGet();
            } else if (c != 503 && c != 0) {
              other.incrementAndGet();
            }
          } catch (IOException ignored) {
            // reset past the backlog: surplus
          }
        }));
      }
      for (Thread t : burst) {
        t.join();
      }
      assertFalse(y.isClosed(), "a burst of " + n + " ended the session: " + y.cause());
      assertEquals(0, other.get());
      assertTrue(ok.get() >= 2, "only " + ok.get() + " served of " + n);
      assertEquals(200, status(send(y, get("/svc/api/public/x"))));
    }
  }

  /**
   * Review note: many resets at once while the peer only pauses (less than the write timeout) must
   * not end the session: past the queue, resets are dropped (each stream stays until its own
   * timeout). Before, 1024 waiting control frames ended it.
   */
  @Test
  void manyResetsAtOnceForAPausedPeerKeepTheSession() throws Exception {
    java.io.PipedOutputStream peerOut = new java.io.PipedOutputStream();
    java.io.PipedInputStream in = new java.io.PipedInputStream(peerOut, 1 << 20);
    CountDownLatch resume = new CountDownLatch(1);
    java.io.OutputStream paused =
        new java.io.OutputStream() {
          @Override
          public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            try {
              resume.await();
            } catch (InterruptedException e) {
              throw new java.io.InterruptedIOException();
            }
          }
        };
    Yamux y = new Yamux(in, paused, () -> {}, true, x -> {});
    y.writeTimeout(Duration.ofSeconds(10));
    // Nobody accepts: past the backlog each new stream is reset.
    int streams = Yamux.ACCEPT_BACKLOG + 2 * Yamux.CONTROL_QUEUE;
    for (int i = 0; i < streams; i++) {
      frame(peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2 + 2 * i, 0);
    }
    peerOut.flush();
    PublicClaimClientTest.eventually("resets dropped past the queue", () -> y.controlDropped() > 0 || y.isClosed());
    Thread.sleep(200);
    assertFalse(y.isClosed(), "the session ended for a peer that paused: " + y.cause());
    resume.countDown();
    Thread.sleep(300);
    assertFalse(y.isClosed(), String.valueOf(y.cause()));
    y.close();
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
    guard = new Guard(null, null, 0, 1024, null, null, null, 0, null);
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
    guard = new Guard(null, null, 0, 0, null, null, null, 2, null);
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

  /**
   * Fifth review: whatever streams nobody serves send, every served stream and the control stream
   * still receive a full window, and nothing served is reset; the streams over the cap are reset
   * at once.
   */
  @Test
  void servedAndControlStreamsKeepTheirWindow() throws Exception {
    java.util.concurrent.atomic.AtomicInteger slots = new java.util.concurrent.atomic.AtomicInteger(4);
    PipedSession p = new PipedSession(() -> slots.getAndDecrement() > 0, () -> {}, 100);
    Yamux.Stream control = p.yamux.open(); // id 1, opened by this side
    byte[] data = new byte[Yamux.WINDOW];
    List<Yamux.Stream> served = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2 + 2 * i, 0);
    }
    p.peerOut.flush();
    for (int i = 0; i < 4; i++) {
      Yamux.Stream s = p.yamux.accept();
      served.add(s);
    }
    // 70 streams over the cap, each with a full window.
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
    for (int i = 0; i < 70; i++) {
      assertTrue(resetSent(p, 100 + 2 * i), "stream " + (100 + 2 * i) + " over the cap");
    }
  }

  /**
   * Bound 2: a stream that is not admitted is reset at once. It is never created, so it holds no
   * bytes, and its later frames are dropped without another reset.
   */
  @Test
  void aStreamNotAdmittedIsResetAndHoldsNothing() throws Exception {
    PipedSession p = new PipedSession(() -> false, () -> {}, 100);
    byte[] data = new byte[Yamux.WINDOW];
    frame(p.peerOut, Yamux.DATA, Yamux.SYN, 2, data.length);
    p.peerOut.write(data);
    for (int i = 0; i < 3; i++) {
      frame(p.peerOut, Yamux.DATA, 0, 2, data.length);
      p.peerOut.write(data);
    }
    frame(p.peerOut, Yamux.DATA, Yamux.FIN, 2, 10);
    p.peerOut.write(new byte[10]);
    p.peerOut.flush();
    PublicClaimClientTest.eventually("one reset", () -> resetSent(p, 2));
    Thread.sleep(100);
    assertEquals(1, framesFrom(p).stream().filter(f -> (f[1] & Yamux.RST) != 0).count());
    assertEquals(1, p.yamux.refused());
    assertEquals(0, streamsOf(p.yamux));
    assertFalse(p.yamux.isClosed(), String.valueOf(p.yamux.cause()));
  }

  /** Bound 4: a stream past maxOpen is reset like one the gate refuses; the session goes on. */
  @Test
  void aStreamPastMaxOpenIsReset() throws Exception {
    PipedSession p = new PipedSession(() -> true, () -> {}, 3);
    for (int id = 2; id <= 8; id += 2) {
      frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, id, 0);
    }
    p.peerOut.flush();
    PublicClaimClientTest.eventually("stream 8 reset", () -> resetSent(p, 8));
    assertFalse(p.yamux.isClosed(), String.valueOf(p.yamux.cause()));
    assertEquals(1, p.yamux.refused());
  }

  /**
   * Bound 4, review note: a correct qits-public at its own maximum (16 requests running, 32
   * streams with the rest half-closed) never ends the session; streams over the slots are reset.
   */
  @Test
  void aCorrectHostAtItsMaximumNeverEndsTheSession() throws Exception {
    for (int max : new int[] {1, 4, 64}) {
      StreamGate gate = new StreamGate(max);
      java.lang.reflect.Field f = StreamGate.class.getDeclaredField("slots");
      f.setAccessible(true);
      java.util.concurrent.Semaphore slots = (java.util.concurrent.Semaphore) f.get(gate);
      PipedSession p = new PipedSession(gate::admit, gate::done, gate.maxOpen());
      List<Yamux.Stream> taken = new CopyOnWriteArrayList<>();
      Thread acceptor = Thread.ofVirtual().start(() -> {
        try {
          for (Yamux.Stream st; (st = p.yamux.accept()) != null; ) {
            taken.add(st);
          }
        } catch (IOException ignored) {
          // ended
        }
      });
      int id = 2;
      for (int round = 0; round < 5; round++) {
        int first = id;
        for (int i = 0; i < 32; i++, id += 2) {
          frame(p.peerOut, Yamux.DATA, Yamux.SYN, id, 3);
          p.peerOut.write("GET".getBytes(StandardCharsets.US_ASCII));
          if (i >= 16) {
            frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.FIN, id, 0); // half-closed by the host
          }
        }
        p.peerOut.flush();
        int expect = Math.min(max, 32);
        int before = (round) * Math.min(max, 32);
        PublicClaimClientTest.eventually("accepted", () -> taken.size() >= before + expect);
        for (Yamux.Stream st : taken.subList(before, taken.size())) {
          st.finish(); // the request ends
          gate.done();
        }
        for (int sid = first; sid < id; sid += 2) {
          frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.RST, sid, 0);
        }
        p.peerOut.flush();
        Thread.sleep(50);
      }
      assertFalse(p.yamux.isClosed(), "max " + max + ": " + p.yamux.cause());
      assertEquals(max, slots.availablePermits(), "max " + max + ": slots still held");
      p.yamux.close();
      acceptor.join(java.time.Duration.ofSeconds(2));
    }
  }

  /** Bound 2: the slot of a stream admitted but never accepted comes back when the session ends. */
  @Test
  void slotsOfStreamsNeverAcceptedAreReleased() throws Exception {
    java.util.concurrent.atomic.AtomicInteger admitted = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger released = new java.util.concurrent.atomic.AtomicInteger();
    PipedSession p = new PipedSession(() -> admitted.incrementAndGet() > 0, released::incrementAndGet, 100);
    frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2, 0);
    frame(p.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 4, 0);
    p.peerOut.flush();
    assertEquals(2, p.yamux.accept().id());
    PublicClaimClientTest.eventually("both admitted", () -> admitted.get() == 2);
    p.yamux.close();
    assertEquals(1, released.get());
  }

  /**
   * Review note: a session that ends between admission and accept (the accept's window update
   * fails) gives the slot back. Repeated past the cap of the shared gate, an honest session
   * afterwards still gets every stream admitted.
   */
  @Test
  void aSessionEndingBeforeTheAcceptGivesTheSlotBack() throws Exception {
    StreamGate gate = new StreamGate(2);
    for (int i = 0; i < 5; i++) {
      java.io.PipedOutputStream peerOut = new java.io.PipedOutputStream();
      java.io.PipedInputStream in = new java.io.PipedInputStream(peerOut, 1 << 16);
      CountDownLatch admitted = new CountDownLatch(1);
      java.io.OutputStream broken =
          new java.io.OutputStream() {
            @Override
            public void write(int b) throws IOException {
              throw new IOException("the host is gone");
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
              throw new IOException("the host is gone");
            }
          };
      Yamux y = new Yamux(in, broken, () -> {}, true, x -> {},
          () -> {
            boolean ok = gate.admit();
            admitted.countDown();
            return ok;
          },
          gate::done, gate.maxOpen());
      frame(peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2, 0);
      peerOut.flush();
      assertTrue(admitted.await(2, java.util.concurrent.TimeUnit.SECONDS));
      assertThrows(IOException.class, y::accept);
      assertTrue(y.isClosed());
    }
    java.util.concurrent.atomic.AtomicInteger slots = new java.util.concurrent.atomic.AtomicInteger();
    PipedSession honest = new PipedSession(() -> {
      boolean ok = gate.admit();
      if (ok) {
        slots.incrementAndGet();
      }
      return ok;
    }, gate::done, gate.maxOpen());
    frame(honest.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 2, 0);
    frame(honest.peerOut, Yamux.WINDOW_UPDATE, Yamux.SYN, 4, 0);
    honest.peerOut.flush();
    assertEquals(2, honest.yamux.accept().id());
    assertEquals(4, honest.yamux.accept().id());
    assertEquals(2, slots.get(), "slots leaked by the ended sessions");
    assertEquals(0, honest.yamux.refused());
  }

  /**
   * Sixth review: an answer that keeps moving (an event stream) ends at the maximum request
   * duration, as on qits-public and in the Go client.
   */
  @Test
  void aStreamedAnswerRunsUntilTheMaxRequestDuration() throws Exception {
    service.createContext(
        "/svc/api/public/events",
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          try (java.io.OutputStream out = exchange.getResponseBody()) {
            while (true) {
              out.write("data: tick\n\n".getBytes(StandardCharsets.US_ASCII));
              out.flush();
              Thread.sleep(50);
            }
          } catch (IOException | InterruptedException ended) {
            // the client cut the answer
          }
        });
    // The idle timeout is longer than the window below, so an idle cut (a stalled writer on a busy
    // machine) can never pass for the request duration (seventh review).
    guard = new Guard(null, null, 0, 0, null, null, Duration.ofSeconds(3), 0, Duration.ofMillis(1500));
    Yamux y = claimed();
    Yamux.Stream s = y.open();
    byte[] b = get("/svc/api/public/events").getBytes(StandardCharsets.US_ASCII);
    s.write(b, 0, b.length);
    long start = System.nanoTime();
    java.io.InputStream in = s.input();
    byte[] buf = new byte[4096];
    Thread reader = Thread.ofVirtual().start(() -> {
      try {
        while (in.read(buf) >= 0) {
          // keep reading
        }
      } catch (IOException ended) {
        // reset at the end
      }
    });
    assertTrue(reader.join(Duration.ofSeconds(5)), "the answer outlived the maximum request duration");
    long took = (System.nanoTime() - start) / 1_000_000;
    assertTrue(took >= 1000 && took <= 2500, "the answer ended after " + took + " ms; want about 1.5 s");
    // The request duration ended it, not a lost session.
    assertFalse(y.isClosed(), "the session ended: " + y.cause());
    assertEquals(Duration.ofMillis(1500), client.options().guard().maxRequestDuration());
  }

  /**
   * Sixth review: an answer that keeps moving outlives the idle timeout. The answer ticks every 20
   * ms against an idle timeout of 1 s, and the test asks for ticks well past three idle timeouts,
   * so a stall of the loaded machine shorter than a second cannot fail it, while a client that cut
   * on the request's age instead of the answer's silence still would.
   */
  @Test
  void aMovingAnswerOutlivesTheIdleTimeout() throws Exception {
    Duration idle = Duration.ofSeconds(1);
    service.createContext(
        "/svc/api/public/events",
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          try (java.io.OutputStream out = exchange.getResponseBody()) {
            while (true) {
              out.write("data: tick\n\n".getBytes(StandardCharsets.US_ASCII));
              out.flush();
              Thread.sleep(20);
            }
          } catch (IOException | InterruptedException ended) {
            // the client cut the answer
          }
        });
    guard = new Guard(null, null, 0, 0, null, null, idle, 0, Duration.ofSeconds(30));
    Yamux y = claimed();
    Yamux.Stream s = y.open();
    byte[] b = get("/svc/api/public/events").getBytes(StandardCharsets.US_ASCII);
    s.write(b, 0, b.length);
    java.io.InputStream in = s.input();
    long start = System.nanoTime();
    java.util.concurrent.atomic.AtomicLong lastByte = new java.util.concurrent.atomic.AtomicLong();
    Thread reader = Thread.ofVirtual().start(() -> {
      byte[] buf = new byte[4096];
      try {
        while (in.read(buf) >= 0) {
          lastByte.set(System.nanoTime() - start);
        }
      } catch (IOException ended) {
        // reset
      }
    });
    Duration wanted = idle.multipliedBy(3).plusMillis(500);
    long deadline = System.nanoTime() + idle.multipliedBy(20).toNanos();
    while (lastByte.get() < wanted.toNanos() && reader.isAlive() && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(
        lastByte.get() >= wanted.toNanos(),
        "the answer stopped after " + Duration.ofNanos(lastByte.get()).toMillis()
            + " ms, before three idle timeouts; reader alive: " + reader.isAlive());
    s.close();
  }

  static int streamsOf(Yamux y) throws Exception {
    java.lang.reflect.Field f = Yamux.class.getDeclaredField("streams");
    f.setAccessible(true);
    return ((Map<?, ?>) f.get(y)).size();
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
    // One write: the session ending mid-flood cannot fail the test's write (qits-3597).
    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
    for (int i = 0; i < 200; i++) {
      frame(buf, Yamux.PING, Yamux.SYN, 0, i);
    }
    p.peerOut.write(buf.toByteArray());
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
      this(() -> true, () -> {}, Integer.MAX_VALUE);
    }

    PipedSession(java.util.function.BooleanSupplier admit, Runnable release, int maxOpen)
        throws IOException {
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
      yamux = new Yamux(in, out, () -> {}, true, y -> {}, admit, release, maxOpen);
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
