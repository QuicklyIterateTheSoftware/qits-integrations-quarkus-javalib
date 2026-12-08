package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The client against a Java test double of qits-public; the Go client's tests, in Java. */
class PublicClaimClientTest {

  final TestPki anchors = new TestPki("qits test anchors");
  final TestPki publicCa = new TestPki("qits test public CA");
  final List<AutoCloseable> closing = new ArrayList<>();
  HttpServer service;

  @BeforeEach
  void startService() throws IOException {
    service = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    service.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          if (path.endsWith("/slow")) {
            sleep(Duration.ofMillis(700));
          }
          byte[] body = ("hello " + path).getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    service.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    service.start();
  }

  @AfterEach
  void stopAll() throws Exception {
    for (AutoCloseable c : closing.reversed()) {
      c.close();
    }
    service.stop(0);
  }

  FakePublic fake(int port) throws Exception {
    FakePublic f = new FakePublic(publicCa, anchors, port);
    closing.add(f);
    return f;
  }

  Duration keepAlive = null;

  PublicClaimClient client(int port, String app, X509TrustManager trust, int target) {
    PublicClaimClient c =
        new PublicClaimClient(
            new PublicClaimClient.Options(
                List.of("/a"), "127.0.0.1", port, FakePublic.NAME, anchors.workload(app).keyManager(),
                trust, app, "2026.1208.1", app + "-host", null, () -> target,
                Duration.ofMillis(200), Duration.ofSeconds(3), Duration.ofSeconds(2),
                Duration.ofMillis(50), Duration.ofMillis(400), keepAlive));
    closing.add(c::stop);
    c.start();
    return c;
  }

  PublicClaimClient client(int port) {
    return client(port, "qits-onboarding-service", publicCa.trust(), service.getAddress().getPort());
  }

  static void eventually(String what, BooleanSupplier check) {
    long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!check.getAsBoolean()) {
      if (System.nanoTime() > until) {
        throw new AssertionError("never: " + what);
      }
      sleep(Duration.ofMillis(20));
    }
  }

  static void sleep(Duration d) {
    try {
      Thread.sleep(d);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Requests in a loop until stopped; every answer that is not the service's is a failure. */
  static final class Load implements AutoCloseable {
    final List<String> failures = new CopyOnWriteArrayList<>();
    final AtomicBoolean running = new AtomicBoolean(true);
    int served;
    final Thread thread;

    Load(IoSupplier send) {
      thread =
          Thread.ofVirtual()
              .start(
                  () -> {
                    while (running.get()) {
                      try {
                        String answer = send.get();
                        if (answer.startsWith("HTTP/1.1 200")) {
                          served++;
                        } else {
                          failures.add(answer);
                        }
                      } catch (IOException e) {
                        failures.add(e.toString());
                      }
                    }
                  });
    }

    @Override
    public void close() throws InterruptedException {
      running.set(false);
      thread.join();
    }
  }

  interface IoSupplier {
    String get() throws IOException;
  }

  @Test
  void aClaimIsMadeAndARequestIsServed() throws Exception {
    FakePublic fake = fake(0);
    client(fake.port());
    eventually("claimed", () -> fake.holder.get() != null);
    Message claim = fake.holder.get().claim();
    assertEquals(List.of("/a"), claim.prefixes());
    assertEquals("qits-onboarding-service", claim.service());
    assertEquals("2026.1208.1", claim.version());
    assertEquals("qits-onboarding-service-host", claim.instance());
    assertEquals("HTTP/1.1 200 OK hello /a/x", fake.request("/a/x"));
  }

  @Test
  void aHandOverBetweenTwoClientsFailsNoRequest() throws Exception {
    FakePublic fake = fake(0);
    PublicClaimClient first = client(fake.port());
    eventually("first claimed", () -> first.claimsGranted() == 1);
    try (Load load = new Load(() -> fake.request("/a/slow"))) {
      sleep(Duration.ofMillis(300));
      PublicClaimClient second = client(fake.port());
      eventually("second claimed", () -> second.claimsGranted() == 1);
      first.stop();
      sleep(Duration.ofMillis(800));
      load.close();
      assertEquals(List.of(), load.failures);
      assertTrue(load.served >= 2, "served " + load.served);
    }
  }

  @Test
  void aGoawayMovesTheClaimToTheNextTaskAndFailsNoRequest() throws Exception {
    FakePublic a = fake(0);
    Mesh mesh = new Mesh(a.port());
    closing.add(mesh);
    PublicClaimClient c = client(mesh.port());
    eventually("claimed at a", () -> a.holder.get() != null);
    FakePublic b = fake(0);
    try (Load load =
        new Load(() -> b.holder.get() != null ? b.request("/a/x") : a.request("/a/x"))) {
      sleep(Duration.ofMillis(200));
      mesh.target = b.port();
      a.goaway();
      eventually("claimed at b", () -> b.holder.get() != null);
      sleep(Duration.ofMillis(200));
      a.close(); // the old task exits
      sleep(Duration.ofMillis(200));
      load.close();
      assertEquals(List.of(), load.failures);
    }
    assertEquals(2, c.claimsGranted());
    assertEquals("HTTP/1.1 200 OK hello /a/x", b.request("/a/x"));
  }

  @Test
  void theClaimReturnsAfterQitsPublicRestarts() throws Exception {
    FakePublic before = fake(0);
    int port = before.port();
    PublicClaimClient c = client(port);
    eventually("claimed", () -> c.claimsGranted() == 1);
    before.close();
    FakePublic after = fake(port);
    eventually("claimed again", () -> after.holder.get() != null);
    assertEquals("HTTP/1.1 200 OK hello /a/y", after.request("/a/y"));
  }

  @Test
  void aLostSessionIsDialledAgain() throws Exception {
    FakePublic fake = fake(0);
    PublicClaimClient c = client(fake.port());
    eventually("claimed", () -> c.claimsGranted() == 1);
    fake.dropSessions();
    eventually("claimed again", () -> c.claimsGranted() == 2);
    assertEquals("HTTP/1.1 200 OK hello /a", fake.request("/a"));
  }

  /** A peer that stops answering (a silent network) is noticed by the ping, not by TCP. */
  @Test
  void aSessionWhosePeerStopsAnsweringIsDialledAgain() throws Exception {
    FakePublic fake = fake(0);
    keepAlive = Duration.ofMillis(200);
    PublicClaimClient c = client(fake.port());
    eventually("claimed", () -> c.claimsGranted() == 1);
    fake.mute.set(true); // its sessions read on but answer nothing
    sleep(Duration.ofMillis(300));
    fake.mute.set(false);
    eventually("claimed again", () -> c.claimsGranted() == 2);
  }

  @Test
  void aRefusedClaimIsTriedAgain() throws Exception {
    FakePublic fake = fake(0);
    fake.refuseNext.set(2);
    PublicClaimClient c = client(fake.port());
    eventually("claimed", () -> c.claimsGranted() == 1);
    assertEquals(3, fake.received.stream().filter(m -> m.op().equals("claim")).count());
  }

  @Test
  void aServerOutsideTheRootsGetsNoClaim() throws Exception {
    FakePublic fake = fake(0);
    client(fake.port(), "qits-onboarding-service", new TestPki("another CA").trust(),
        service.getAddress().getPort());
    sleep(Duration.ofSeconds(1));
    assertEquals(List.of(), fake.received);
    assertEquals(0, fake.handshakes.get());
  }

  @Test
  void aStopReleasesAndFinishesTheRequestInFlight() throws Exception {
    FakePublic fake = fake(0);
    PublicClaimClient c = client(fake.port());
    eventually("claimed", () -> c.claimsGranted() == 1);
    List<String> answers = new CopyOnWriteArrayList<>();
    Thread inFlight =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    answers.add(fake.request("/a/slow"));
                  } catch (IOException e) {
                    answers.add(e.toString());
                  }
                });
    sleep(Duration.ofMillis(100));
    c.stop();
    inFlight.join();
    assertEquals(List.of("HTTP/1.1 200 OK hello /a/slow"), answers);
    assertTrue(fake.received.stream().anyMatch(m -> m.op().equals("release")));
    assertEquals("503", fake.request("/a"));
  }

  /** WebSocket and other upgrades: after the 101 the bytes pass both ways unchanged. */
  @Test
  void anUpgradedConnectionPassesBytesBothWays() throws Exception {
    try (ServerSocket echo = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      Thread.ofVirtual()
          .start(
              () -> {
                try (Socket s = echo.accept()) {
                  InputStream in = s.getInputStream();
                  StringBuilder head = new StringBuilder();
                  while (!head.toString().endsWith("\r\n\r\n")) {
                    head.append((char) in.read());
                  }
                  OutputStream out = s.getOutputStream();
                  out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: test\r\nConnection: Upgrade\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
                  in.transferTo(out);
                } catch (IOException ignored) {
                  // the test ended
                }
              });
      FakePublic fake = fake(0);
      client(fake.port(), "qits-onboarding-service", publicCa.trust(), echo.getLocalPort());
      eventually("claimed", () -> fake.holder.get() != null);
      Yamux.Stream s = fake.holder.get().yamux().open();
      byte[] upgrade = ("GET /a/socket HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: test\r\n\r\n")
          .getBytes(StandardCharsets.US_ASCII);
      s.write(upgrade, 0, upgrade.length);
      String head = readHead(s.input());
      assertTrue(head.startsWith("HTTP/1.1 101"), head);
      for (String frame : List.of("one", "two", "a longer third frame")) {
        byte[] b = frame.getBytes(StandardCharsets.UTF_8);
        s.write(b, 0, b.length);
        assertEquals(frame, new String(s.input().readNBytes(b.length), StandardCharsets.UTF_8));
      }
      s.close();
    }
  }

  static String readHead(InputStream in) throws IOException {
    StringBuilder head = new StringBuilder();
    while (!head.toString().endsWith("\r\n\r\n")) {
      int c = in.read();
      if (c < 0) {
        break;
      }
      head.append((char) c);
    }
    return head.toString();
  }

  @Test
  void aServiceThatDoesNotListenAnswers502() throws Exception {
    int closed;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      closed = s.getLocalPort();
    }
    FakePublic fake = fake(0);
    client(fake.port(), "qits-onboarding-service", publicCa.trust(), closed);
    eventually("claimed", () -> fake.holder.get() != null);
    assertEquals("HTTP/1.1 502 Bad Gateway ", fake.request("/a"));
  }

  @Test
  void optionsAreChecked() {
    var km = anchors.workload("x").keyManager();
    assertThrows(IllegalArgumentException.class, () -> new PublicClaimClient.Options(
        List.of(), "public.qits.example.test", 443, null, km, null, null, null, null, null, () -> 1,
        null, null, null, null, null, null));
    assertThrows(IllegalArgumentException.class, () -> new PublicClaimClient.Options(
        List.of("/a"), " ", 443, null, km, null, null, null, null, null, () -> 1,
        null, null, null, null, null, null));
    assertThrows(IllegalArgumentException.class, () -> new PublicClaimClient.Options(
        List.of("/a"), "public.qits.example.test", 0, null, km, null, null, null, null, null, () -> 1,
        null, null, null, null, null, null));
    var o = new PublicClaimClient.Options(
        List.of("/a"), "public.qits.example.test", 443, null, km, null, null, null, null, null, () -> 1,
        null, null, null, null, null, null);
    assertEquals("public.qits.example.test", o.serverName());
    assertEquals("127.0.0.1", o.targetHost());
    assertEquals(Duration.ofSeconds(1), o.releaseGrace());
    assertEquals(Duration.ofSeconds(20), o.drainTimeout());
    assertEquals(Duration.ofSeconds(30), o.maxBackoff());
    assertEquals(Duration.ofSeconds(30), o.keepAlive());
  }

  /** qits-3523: the claim goes to the public name only; no internal address remains. */
  @Test
  void noInternalRegistrationAddressRemains() throws IOException {
    try (Stream<Path> files = Files.walk(Path.of("src/main"))) {
      for (Path f : files.filter(Files::isRegularFile).toList()) {
        String text = Files.readString(f);
        for (String banned : List.of("tasks.", "9443", "dev-qits-", "-qits-public")) {
          assertFalse(text.contains(banned), f + " names " + banned);
        }
      }
    }
  }
}
