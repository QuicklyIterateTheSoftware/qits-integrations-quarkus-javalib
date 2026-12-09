package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import org.junit.jupiter.api.Test;

/**
 * Fifth review (qits-3523): the first session's host stops reading while answers are written;
 * later sessions are honest. They must be served in full, the stuck threads must end, and stop()
 * must return. The reviewer's reproduction, with assertions.
 */
class StalledHostTest {

  /** Threads serving a public request, virtual ones included. */
  static int requestThreads() {
    try {
      java.nio.file.Path f = java.nio.file.Files.createTempFile("threads", ".json");
      java.nio.file.Files.delete(f);
      java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class)
          .dumpThreads(f.toString(), com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
      String dump = java.nio.file.Files.readString(f);
      java.nio.file.Files.delete(f);
      int n = 0;
      for (int i = dump.indexOf("\"qits-public-request\""); i >= 0; i = dump.indexOf("\"qits-public-request\"", i + 1)) {
        n++;
      }
      return n;
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  final TestPki anchors = new TestPki("qits test anchors");
  final TestPki publicCa = new TestPki("qits test public CA");

  /** An input that blocks for good once paused. */
  static final class Pausable extends InputStream {
    final InputStream in;
    final CountDownLatch never = new CountDownLatch(1);
    volatile boolean paused;

    Pausable(InputStream in) {
      this.in = in;
    }

    void hold() throws IOException {
      if (paused) {
        try {
          never.await();
        } catch (InterruptedException e) {
          throw new java.io.InterruptedIOException();
        }
      }
    }

    @Override
    public int read() throws IOException {
      hold();
      return in.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      hold();
      return in.read(b, off, len);
    }
  }

  static void send(Yamux.Stream control, Message m) throws IOException {
    byte[] b = m.line().getBytes(StandardCharsets.UTF_8);
    control.write(b, 0, b.length);
  }

  @Test
  void aHostThatStopsReadingOnceCannotStarveLaterHonestSessions() throws Exception {
    byte[] big = new byte[4 << 20];
    HttpServer service = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    service.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      byte[] a = ex.getRequestURI().getPath().endsWith("/big") ? big : "ok".getBytes();
      ex.sendResponseHeaders(200, a.length);
      ex.getResponseBody().write(a);
      ex.close();
    });
    service.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    service.start();

    TestPki.Pair cert = publicCa.server(FakePublic.NAME);
    SSLContext stls = SSLContext.getInstance("TLSv1.3");
    stls.init(new KeyManager[] {cert.keyManager()}, new TrustManager[] {anchors.trust()}, null);
    SSLServerSocket server = (SSLServerSocket) stls.getServerSocketFactory().createServerSocket();
    server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    SSLParameters sp = server.getSSLParameters();
    sp.setProtocols(new String[] {"TLSv1.3"});
    sp.setApplicationProtocols(new String[] {PublicClaimClient.ALPN});
    sp.setNeedClientAuth(true);
    server.setSSLParameters(sp);
    AtomicInteger conns = new AtomicInteger();
    AtomicReference<Yamux> honest = new AtomicReference<>();
    List<Object> keep = new CopyOnWriteArrayList<>();
    Thread.ofVirtual().start(() -> {
      while (true) {
        SSLSocket s;
        try {
          s = (SSLSocket) server.accept();
        } catch (IOException e) {
          return;
        }
        int n = conns.incrementAndGet();
        Thread.ofVirtual().start(() -> {
          try {
            s.startHandshake();
            keep.add(s);
            Pausable in = new Pausable(s.getInputStream());
            Yamux y = new Yamux(in, s.getOutputStream(), () -> {}, false, x -> {});
            Yamux.Stream control = y.accept();
            BufferedReader lines = new BufferedReader(new InputStreamReader(control.input(), StandardCharsets.UTF_8));
            lines.readLine();
            send(control, new Message("claimed", List.of("/svc/api/public"), null, null, "t" + n, null, null, null));
            if (n == 1) {
              for (int i = 0; i < 64; i++) {
                Yamux.Stream st = y.open();
                byte[] req = ("GET /svc/api/public/big HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                st.write(req, 0, req.length);
                y.frame(Yamux.WINDOW_UPDATE, 0, st.id(), 64 << 20, null, 0); // a hostile host may grant any window
              }
              Thread.sleep(300);
              in.paused = true; // stops reading; the TCP connection stays open
            } else {
              honest.set(y);
              while (lines.readLine() != null) {}
            }
          } catch (Exception ignored) {
            // ended
          }
        });
      }
    });

    Guard guard = null; // every default: 64 streams
    PublicClaimClient c = new PublicClaimClient(new PublicClaimClient.Options(
        List.of("/svc/api/public"), "127.0.0.1", server.getLocalPort(), FakePublic.NAME,
        anchors.workload("svc").keyManager(), publicCa.trust(), "svc", "1", "svc-host", null,
        () -> service.getAddress().getPort(), Duration.ofMillis(50), Duration.ofSeconds(2),
        Duration.ofSeconds(5), Duration.ofMillis(200), Duration.ofMillis(400), null, guard));
    c.start();
    long t0 = System.nanoTime();
    while (honest.get() == null && System.nanoTime() - t0 < 45_000_000_000L) {
      Thread.sleep(100);
    }
    assertTrue(honest.get() != null, "no honest session within 45 s");
    int ok = 0;
    for (int i = 0; i < 10; i++) {
      String r = HostileHostTest.send(honest.get(), "GET /svc/api/public/small HTTP/1.1\r\nHost: x\r\n\r\n", Duration.ofSeconds(2));
      if (r.startsWith("HTTP/1.1 200")) {
        ok++;
      }
    }
    assertEquals(10, ok, "honest answers");
    PublicClaimClientTest.eventually("the stuck request threads ended", () -> requestThreads() == 0);
    Thread stopper = Thread.ofVirtual().start(c::stop);
    assertTrue(stopper.join(Duration.ofSeconds(15)), "stop() returned");
    server.close();
    service.stop(0);
  }
}
