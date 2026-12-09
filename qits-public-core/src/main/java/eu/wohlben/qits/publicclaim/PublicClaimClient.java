package eu.wohlben.qits.publicclaim;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;
import org.jboss.logging.Logger;

/**
 * Claims public paths on qits-public and serves what comes back (qits-3292, qits-3523), the Java
 * twin of Go's {@code publicclaim}:
 *
 * <ul>
 *   <li>Dials {@code public.qits.<domain>:443} through the internet, like any outside client: TLS
 *       1.3, the server checked against the system's public CAs, ALPN {@code qits-public/1}, the
 *       workload certificate as the client certificate. No internal address.
 *   <li>One yamux session at a time. The first stream it opens is the control stream (JSON lines):
 *       {@code claim}, then {@code claimed} or {@code refused}; a line is at most 64 KiB. Every
 *       stream qits-public opens is one HTTP/1.1 request. qits-public is treated as hostile: {@link
 *       PublicExchange} parses and checks the request and sends one clean request to the service's
 *       own HTTP port; {@link StreamGate} caps the streams.
 *   <li>{@code goaway} (the qits-public task is stopping): a new session is dialled at once; the
 *       old one serves on until qits-public ends it, so no request fails.
 *   <li>A lost or refused session is dialled again after 0.5 s, doubling to 30 s.
 *   <li>{@link #stop()}: {@code release}, requests still taken for the release grace, in-flight
 *       ones finished up to the drain timeout, then the session closes.
 * </ul>
 */
public final class PublicClaimClient {

  /** The registration protocol on qits-public's public port. */
  public static final String ALPN = "qits-public/1";

  private static final Logger LOG = Logger.getLogger(PublicClaimClient.class);

  /** The longest control line qits-public may send, as Go's scanner allows. */
  static final int MAX_CONTROL_LINE = 64 * 1024;

  /**
   * What the client needs.
   *
   * @param prefixes the prefixes to claim, as the claim file declares them
   * @param host qits-public's public name, or an address with {@code serverName} set
   * @param port 443 in the platform
   * @param serverName the name qits-public's certificate must carry; null means {@code host}
   * @param keyManager the workload certificate
   * @param trustManager null for the system's public CAs (the platform); tests pass their own
   * @param service, version, instance named in the claim, for qits-public's log
   * @param targetHost, targetPort where the service's own HTTP server listens
   * @param guard what is let through from qits-public; null means every default, with the server
   *     name as the public host
   */
  public record Options(
      List<String> prefixes,
      String host,
      int port,
      String serverName,
      X509KeyManager keyManager,
      X509TrustManager trustManager,
      String service,
      String version,
      String instance,
      String targetHost,
      IntSupplier targetPort,
      Duration releaseGrace,
      Duration drainTimeout,
      Duration claimTimeout,
      Duration firstBackoff,
      Duration maxBackoff,
      Duration keepAlive,
      Guard guard) {

    public Options {
      if (prefixes == null || prefixes.isEmpty()) {
        throw new IllegalArgumentException("no prefixes to claim");
      }
      prefixes = List.copyOf(prefixes);
      if (host == null || host.isBlank()) {
        throw new IllegalArgumentException("no address of qits-public");
      }
      if (port <= 0 || port > 65535) {
        throw new IllegalArgumentException("port " + port + " is no port");
      }
      Objects.requireNonNull(keyManager, "keyManager");
      Objects.requireNonNull(targetPort, "targetPort");
      serverName = serverName == null || serverName.isBlank() ? host : serverName;
      targetHost = targetHost == null || targetHost.isBlank() ? "127.0.0.1" : targetHost;
      if (!PublicSockets.reachable(targetHost)) {
        throw new IllegalArgumentException(
            "target host '" + targetHost + "' is not an IPv4 loopback address: public requests are"
                + " sent from " + PublicSockets.SOURCE + " so the service can mark them");
      }
      releaseGrace = or(releaseGrace, Duration.ofSeconds(1));
      drainTimeout = or(drainTimeout, Duration.ofSeconds(20));
      claimTimeout = or(claimTimeout, Duration.ofSeconds(15));
      firstBackoff = or(firstBackoff, Duration.ofMillis(500));
      maxBackoff = or(maxBackoff, Duration.ofSeconds(30));
      keepAlive = or(keepAlive, Duration.ofSeconds(30));
      for (String p : prefixes) {
        if (p == null || !Guard.PREFIX.matcher(p).matches()) {
          throw new IllegalArgumentException("'" + p + "' is not a prefix: /seg(/seg)*");
        }
      }
      if (guard == null) {
        guard = Guard.defaults(serverName);
      } else if (guard.publicHost() == null || guard.publicHost().isBlank()) {
        guard =
            new Guard(serverName, guard.extraHeaders(), guard.maxHeaderBytes(), guard.maxBodyBytes(),
                guard.headerTimeout(), guard.bodyTimeout(), guard.idleTimeout(), guard.maxStreams());
      }
    }

    private static Duration or(Duration d, Duration def) {
      return d == null || d.isZero() || d.isNegative() ? def : d;
    }
  }

  private final Options options;
  private final SSLContext tls;
  private final Set<Live> sessions = ConcurrentHashMap.newKeySet();

  /**
   * The stream caps, one for the whole client: a host that sends goaway and makes the client dial
   * again does not get a fresh cap per session.
   */
  private final StreamGate gate;
  /** Warnings about what qits-public wrote: at most one a second. */
  private final HostWarnings hostWarnings = new HostWarnings();

  /** Live sessions at most: the current one and one that serves on after its goaway. */
  static final int MAX_SESSIONS = 2;
  private final AtomicBoolean stopping = new AtomicBoolean();
  private final AtomicInteger claims = new AtomicInteger();
  private final Object pause = new Object();
  private Thread loop;

  public PublicClaimClient(Options options) {
    this.options = options;
    this.gate = new StreamGate(options.guard().maxStreams());
    try {
      TrustManager trust = options.trustManager();
      if (trust == null) {
        TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        f.init((KeyStore) null);
        trust = f.getTrustManagers()[0];
      }
      tls = SSLContext.getInstance("TLSv1.3");
      tls.init(new KeyManager[] {options.keyManager()}, new TrustManager[] {trust}, null);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("no TLS 1.3 context in this JVM", e);
    }
  }

  /** Starts claiming in the background. */
  public synchronized void start() {
    if (loop == null) {
      loop = Thread.ofVirtual().name("qits-public-claim").start(this::run);
    }
  }

  /** How many times a claim was granted; for tests and logs. */
  public int claimsGranted() {
    return claims.get();
  }

  /** Releases the claim, finishes in-flight requests and closes every session. */
  public void stop() {
    if (!stopping.compareAndSet(false, true)) {
      return;
    }
    synchronized (pause) {
      pause.notifyAll();
    }
    List<Live> live = List.copyOf(sessions);
    // A session whose host stopped reading cannot hold stop(): the releases are sent on their own
    // threads, waited for at most the release grace.
    List<Thread> releases = new java.util.ArrayList<>();
    for (Live l : live) {
      releases.add(Thread.ofVirtual().start(l::release));
    }
    long releasedBy = System.nanoTime() + options.releaseGrace().toNanos();
    for (Thread r : releases) {
      try {
        r.join(Duration.ofNanos(Math.max(1, releasedBy - System.nanoTime())));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    sleep(options.releaseGrace());
    long until = System.nanoTime() + options.drainTimeout().toNanos();
    for (Live l : live) {
      l.accepting = false;
    }
    for (Live l : live) {
      l.drain(until);
      l.yamux.close();
    }
    Thread t;
    synchronized (this) {
      t = loop;
    }
    if (t != null) {
      try {
        t.join(Duration.ofSeconds(5));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Every new dial waits the backoff, also after a goaway: firstBackoff is the floor, so a host
   * that answers each claim with goaway cannot make the client spin. The backoff doubles up to
   * maxBackoff, and starts again from the floor only after a session that lasted maxBackoff.
   */
  private void run() {
    Duration backoff = options.firstBackoff();
    while (!stopping.get()) {
      long started = System.nanoTime();
      Outcome outcome;
      try {
        outcome = session();
      } catch (RuntimeException e) {
        // Whatever qits-public sent, the client dials again.
        LOG.warnf("the session with qits-public failed: %s", HostWarnings.clean(e.toString()));
        outcome = Outcome.FAILED;
      }
      if (stopping.get()) {
        return;
      }
      boolean lasted = System.nanoTime() - started >= options.maxBackoff().toNanos();
      if (outcome != Outcome.FAILED && lasted) {
        backoff = options.firstBackoff();
      }
      synchronized (pause) {
        if (!stopping.get()) {
          try {
            pause.wait(Math.max(1, backoff.toMillis()));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
          }
        }
      }
      backoff = backoff.multipliedBy(2);
      if (backoff.compareTo(options.maxBackoff()) > 0) {
        backoff = options.maxBackoff();
      }
    }
  }

  private enum Outcome {
    GOAWAY,
    CLAIMED_THEN_LOST,
    FAILED
  }

  /** One session: dial, claim, serve; returns at goaway or when the session ends. */
  private Outcome session() {
    SSLSocket socket;
    try {
      socket = dial();
    } catch (IOException e) {
      LOG.debugf("qits-public at %s:%d cannot be reached: %s", options.host(), options.port(), e.toString());
      return Outcome.FAILED;
    }
    Live live = new Live();
    try {
      live.yamux =
          new Yamux(
              socket.getInputStream(), socket.getOutputStream(), socket, true, y -> live.ended(),
              gate::admit, gate::done, gate.maxOpen());
      live.control = live.yamux.open();
      sessions.add(live);
      capSessions(live);
      if (stopping.get()) {
        close(live, socket);
        return Outcome.FAILED;
      }
      Thread.ofVirtual().name("qits-public-accept").start(() -> accept(live));
      Thread.ofVirtual().name("qits-public-keepalive").start(() -> keepAlive(live));
      live.send(
          Message.claim(options.prefixes(), options.service(), options.version(), options.instance()));
    } catch (IOException e) {
      LOG.debugf("the claim could not be sent: %s", e.toString());
      close(live, socket);
      return Outcome.FAILED;
    }
    Thread timer =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    Thread.sleep(options.claimTimeout());
                    if (!live.claimed) {
                      LOG.warnf("qits-public sent no answer to the claim within %s", options.claimTimeout());
                      live.yamux.close();
                    }
                  } catch (InterruptedException ignored) {
                    // answered
                  }
                });
    Lines lines = new Lines(live.control.input());
    try {
      String line;
      while ((line = lines.readLine()) != null) {
        Message m;
        try {
          m = Message.parse(line);
        } catch (IllegalArgumentException e) {
          hostWarnings.warn("qits-public sent an unreadable control line: %s", e.getMessage());
          continue;
        }
        switch (String.valueOf(m.op())) {
          case Message.CLAIMED -> {
            if (live.claimed) {
              continue; // one grant per session; qits-public repeating it changes nothing
            }
            live.claimed = true;
            timer.interrupt();
            claims.incrementAndGet();
            LOG.infof(
                "qits-public granted %s (task %s)",
                HostWarnings.clean(String.valueOf(m.prefixes())), HostWarnings.clean(m.task()));
          }
          case Message.REFUSED -> {
            timer.interrupt();
            hostWarnings.warn(
                "qits-public refused the claim: %s",
                m.reason() + (m.prefix() == null ? "" : " (" + m.prefix() + ")"));
            live.yamux.close();
            return Outcome.FAILED;
          }
          case Message.GOAWAY -> {
            LOG.infof("qits-public's task is stopping: a new session is dialled; this one serves on");
            Thread.ofVirtual().start(() -> drainControl(live, lines));
            return Outcome.GOAWAY;
          }
          case Message.REVOKED -> hostWarnings.warn("qits-public revoked %s", m.prefix());
          default -> LOG.debugf("qits-public sent an unknown control op %s", HostWarnings.clean(m.op()));
        }
      }
    } catch (IOException e) {
      LOG.debugf("the control stream ended: %s", e.toString());
    } finally {
      timer.interrupt();
    }
    live.yamux.close();
    if (live.claimed && !stopping.get()) {
      LOG.warnf(
          "the session with qits-public was lost (%s); dialling again",
          HostWarnings.clean(String.valueOf(live.yamux.cause())));
    }
    return live.claimed ? Outcome.CLAIMED_THEN_LOST : Outcome.FAILED;
  }

  /**
   * A ping every keepAlive, as Go's yamux does (30 s): a session whose peer stops answering within
   * 10 s is closed and dialled again, rather than waiting for TCP to notice.
   */
  private void keepAlive(Live live) {
    while (!live.yamux.isClosed()) {
      try {
        Thread.sleep(options.keepAlive());
        if (!live.yamux.isClosed() && !live.yamux.ping(10_000)) {
          LOG.warnf("qits-public stopped answering pings; the session is closed");
          live.yamux.close();
        }
      } catch (InterruptedException e) {
        return;
      } catch (IOException e) {
        return;
      }
    }
  }

  private void drainControl(Live live, Lines lines) {
    try {
      String line;
      while ((line = lines.readLine()) != null) {
        LOG.debugf("a control line after goaway: %s", HostWarnings.clean(line));
      }
    } catch (IOException ignored) {
      // the session ended
    }
  }

  private SSLSocket dial() throws IOException {
    Socket plain = new Socket();
    try {
      plain.connect(new InetSocketAddress(options.host(), options.port()), 10_000);
      SSLSocket s =
          (SSLSocket) tls.getSocketFactory().createSocket(plain, options.serverName(), options.port(), true);
      SSLParameters p = s.getSSLParameters();
      p.setProtocols(new String[] {"TLSv1.3"});
      p.setApplicationProtocols(new String[] {ALPN});
      p.setServerNames(List.of(new SNIHostName(options.serverName())));
      p.setEndpointIdentificationAlgorithm("HTTPS");
      s.setSSLParameters(p);
      s.setSoTimeout(10_000);
      s.startHandshake();
      if (!ALPN.equals(s.getApplicationProtocol())) {
        s.close();
        throw new IOException("the server does not speak " + ALPN);
      }
      s.setSoTimeout(0);
      return s;
    } catch (IOException | RuntimeException e) {
      plain.close();
      throw e instanceof IOException io ? io : new IOException(e);
    }
  }

  /** Closes the oldest sessions beyond {@link #MAX_SESSIONS}; the newest is kept. */
  private void capSessions(Live newest) {
    while (sessions.size() > MAX_SESSIONS) {
      Live oldest = null;
      for (Live l : sessions) {
        if (l != newest && (oldest == null || l.seq < oldest.seq)) {
          oldest = l;
        }
      }
      if (oldest == null) {
        return;
      }
      LOG.warnf(
          "more than %d sessions with qits-public; the oldest is closed", MAX_SESSIONS);
      sessions.remove(oldest);
      oldest.yamux.close();
    }
  }

  private void accept(Live live) {
    Guard guard = options.guard();
    try {
      Yamux.Stream s;
      while ((s = live.yamux.accept()) != null) {
        // Each stream arrives with its gate slot: the session admitted it.
        if (!live.accepting) {
          s.resetQueued();
          s.releaseSlot();
          continue;
        }
        Yamux.Stream stream = s;
        live.inflight.incrementAndGet();
        Thread.ofVirtual()
            .name("qits-public-request")
            .start(
                () -> {
                  try {
                    new PublicExchange(
                            stream, guard, options.prefixes(), options.targetHost(),
                            options.targetPort().getAsInt(), PublicSockets.INSTANCE)
                        .run();
                  } finally {
                    stream.releaseSlot();
                    live.done();
                  }
                });
      }
    } catch (IOException ignored) {
      // the session ended
    }
  }

  /** The control stream's lines, each at most {@link #MAX_CONTROL_LINE} bytes. */
  static final class Lines {
    private final InputStream in;

    Lines(InputStream in) {
      this.in = in;
    }

    /** The next line, null at the end; a longer line ends the stream with an IOException. */
    String readLine() throws IOException {
      ByteArrayOutputStream line = new ByteArrayOutputStream(256);
      int b;
      while ((b = in.read()) >= 0) {
        if (b == '\n') {
          return line.toString(StandardCharsets.UTF_8);
        }
        if (line.size() >= MAX_CONTROL_LINE) {
          throw new IOException("qits-public sent a control line over " + MAX_CONTROL_LINE + " bytes");
        }
        line.write(b);
      }
      return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
    }
  }

  private void close(Live live, Socket socket) {
    sessions.remove(live);
    if (live.yamux != null) {
      live.yamux.close();
    }
    try {
      socket.close();
    } catch (IOException ignored) {
      // closing anyway
    }
  }

  private static void sleep(Duration d) {
    try {
      Thread.sleep(d);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** One session's state. */
  private final AtomicInteger nextSeq = new AtomicInteger();

  private final class Live {
    final int seq = nextSeq.incrementAndGet();
    volatile Yamux yamux;
    volatile Yamux.Stream control;
    volatile boolean claimed;
    volatile boolean accepting = true;
    final AtomicInteger inflight = new AtomicInteger();

    void send(Message m) throws IOException {
      byte[] b = m.line().getBytes(StandardCharsets.UTF_8);
      synchronized (this) {
        control.write(b, 0, b.length);
      }
    }

    void release() {
      try {
        send(Message.of(Message.RELEASE));
        LOG.infof("released %s", options.prefixes());
      } catch (IOException e) {
        LOG.debugf("the release could not be sent: %s", e.toString());
      }
    }

    synchronized void done() {
      inflight.decrementAndGet();
      notifyAll();
    }

    synchronized void drain(long untilNanos) {
      while (inflight.get() > 0) {
        long left = untilNanos - System.nanoTime();
        if (left <= 0) {
          LOG.warnf("%d requests were cut at the drain timeout", inflight.get());
          return;
        }
        try {
          wait(Math.max(1, left / 1_000_000));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }

    void ended() {
      sessions.remove(this);
    }
  }
}
