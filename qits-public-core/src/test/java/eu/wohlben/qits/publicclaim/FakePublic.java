package eu.wohlben.qits.publicclaim;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;

/**
 * A Java test double of one qits-public task, speaking the real protocol: TLS 1.3 with ALPN
 * qits-public/1 and a required client certificate under the test anchors, yamux as the server, the
 * control stream, and one stream per request. The latest claimer holds the prefix (a hand-over).
 */
final class FakePublic implements AutoCloseable {

  static final String NAME = "public.qits.example.test";

  /** One session that claimed. */
  record Holder(Yamux yamux, Message claim) {}

  private final SSLServerSocket server;
  private final Set<Yamux> sessions = ConcurrentHashMap.newKeySet();
  private final Set<Yamux.Stream> controls = ConcurrentHashMap.newKeySet();
  final AtomicReference<Holder> holder = new AtomicReference<>();
  final List<Message> received = new CopyOnWriteArrayList<>();
  final AtomicInteger refuseNext = new AtomicInteger();
  final AtomicInteger handshakes = new AtomicInteger();
  volatile boolean draining;
  /** Every session that was granted a claim, in order. */
  final List<Yamux> claimed = new CopyOnWriteArrayList<>();
  /** While set, every granted claim is followed at once by goaway: a host that makes clients redial. */
  volatile boolean goawayOnClaim;
  /** One raw control line sent after the next "claimed", then cleared. */
  final java.util.concurrent.atomic.AtomicReference<String> rawAfterClaim =
      new java.util.concurrent.atomic.AtomicReference<>();
  /** While set, the sessions write nothing: a peer gone silent. */
  final java.util.concurrent.atomic.AtomicBoolean mute = new java.util.concurrent.atomic.AtomicBoolean();

  FakePublic(TestPki publicCa, TestPki anchors, int port) throws Exception {
    TestPki.Pair cert = publicCa.server(NAME);
    SSLContext tls = SSLContext.getInstance("TLSv1.3");
    tls.init(new KeyManager[] {cert.keyManager()}, new TrustManager[] {anchors.trust()}, null);
    server = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket();
    server.setReuseAddress(true);
    server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    SSLParameters p = server.getSSLParameters();
    p.setProtocols(new String[] {"TLSv1.3"});
    p.setApplicationProtocols(new String[] {PublicClaimClient.ALPN});
    p.setNeedClientAuth(true);
    server.setSSLParameters(p);
    Thread.ofVirtual().start(this::acceptLoop);
  }

  int port() {
    return server.getLocalPort();
  }

  private void acceptLoop() {
    while (!server.isClosed()) {
      try {
        SSLSocket s = (SSLSocket) server.accept();
        Thread.ofVirtual().start(() -> serve(s));
      } catch (IOException e) {
        return;
      }
    }
  }

  private void serve(SSLSocket s) {
    try {
      s.startHandshake();
      handshakes.incrementAndGet();
      java.io.OutputStream raw = s.getOutputStream();
      java.io.OutputStream out =
          new java.io.OutputStream() {
            @Override
            public void write(int b) throws IOException {
              if (!mute.get()) {
                raw.write(b);
              }
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
              if (!mute.get()) {
                raw.write(b, off, len);
              }
            }

            @Override
            public void flush() throws IOException {
              raw.flush();
            }
          };
      Yamux y = new Yamux(s.getInputStream(), out, s, false, sessions::remove);
      sessions.add(y);
      Yamux.Stream control = y.accept();
      if (control == null) {
        return;
      }
      controls.add(control);
      BufferedReader lines =
          new BufferedReader(new InputStreamReader(control.input(), StandardCharsets.UTF_8));
      String line;
      while ((line = lines.readLine()) != null) {
        Message m = Message.parse(line);
        received.add(m);
        if (Message.CLAIM.equals(m.op())) {
          if (m.instance() == null || m.instance().isEmpty()) {
            throw new IOException("a claim without an instance");
          }
          if (draining) {
            send(control, new Message("refused", null, null, null, null, null, "draining", null));
            y.close();
          } else if (refuseNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            send(control, new Message("refused", null, null, null, null, null, "held-by-other", m.prefixes().get(0)));
            y.close();
          } else {
            holder.set(new Holder(y, m));
            claimed.add(y);
            send(control, new Message("claimed", m.prefixes(), null, null, "fake-" + port(), null, null, null));
            if (goawayOnClaim) {
              send(control, Message.of(Message.GOAWAY));
            }
            String rawLine = rawAfterClaim.getAndSet(null);
            if (rawLine != null) {
              byte[] b = (rawLine + "\n").getBytes(StandardCharsets.UTF_8);
              control.write(b, 0, b.length);
            }
          }
        } else if (Message.RELEASE.equals(m.op())) {
          holder.compareAndSet(holderOf(y), null);
        }
      }
    } catch (IOException e) {
      try {
        s.close();
      } catch (IOException ignored) {
        // closing anyway
      }
    }
  }

  private Holder holderOf(Yamux y) {
    Holder h = holder.get();
    return h != null && h.yamux() == y ? h : null;
  }

  private static void send(Yamux.Stream control, Message m) throws IOException {
    byte[] b = m.line().getBytes(StandardCharsets.UTF_8);
    control.write(b, 0, b.length);
  }

  /** The prefix's holder serves one request: its status line and body, or 503 with none. */
  String request(String path) throws IOException {
    Holder h = holder.get();
    if (h == null || h.yamux().isClosed()) {
      return "503";
    }
    return request(h.yamux(), path);
  }

  static String request(Yamux y, String path) throws IOException {
    return request(y, path, "");
  }

  /** A GET with extra header lines, each ending in CRLF. */
  String request(String path, String headers) throws IOException {
    return request(holder.get().yamux(), path, headers);
  }

  static String request(Yamux y, String path, String headers) throws IOException {
    Yamux.Stream s = y.open();
    byte[] req =
        ("GET " + path + " HTTP/1.1\r\nHost: " + NAME + "\r\n" + headers + "Connection: close\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII);
    s.write(req, 0, req.length);
    String all = new String(s.input().readAllBytes(), StandardCharsets.UTF_8);
    try {
      s.close();
    } catch (IOException ignored) {
      // the answer is whole; a session that ended after it has nobody left to tell
    }
    int body = all.indexOf("\r\n\r\n");
    return all.substring(0, all.indexOf("\r\n")) + (body >= 0 ? " " + all.substring(body + 4) : "");
  }

  /** The task is stopping: goaway on every control stream, new claims refused. */
  void goaway() throws IOException {
    draining = true;
    for (Yamux.Stream c : controls) {
      try {
        send(c, Message.of(Message.GOAWAY));
      } catch (IOException ignored) {
        // that session is gone
      }
    }
  }

  /** goaway on every control stream, but new claims are still granted. */
  void goawayAndKeepGranting() throws IOException {
    for (Yamux.Stream c : controls) {
      try {
        send(c, Message.of(Message.GOAWAY));
      } catch (IOException ignored) {
        // that session is gone
      }
    }
  }

  /** Ends every session; the server keeps listening. */
  void dropSessions() {
    sessions.forEach(Yamux::close);
    holder.set(null);
  }

  @Override
  public void close() throws IOException {
    server.close();
    dropSessions();
  }
}
