package eu.wohlben.qits.trust;

import eu.wohlben.qits.http.QitsHttpClients;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.net.KeyCertOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.http.HttpClient;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import org.jboss.logging.Logger;

/**
 * <b>This service's own workload certificate</b> (epic qits-2626, qits-2758): a short-lived client
 * certificate from qits-certificates for the application the service's {@code qits} oidc client
 * is, held in memory and renewed in the background. Opt-in with {@code
 * qits.workload-certificate.enabled=true}.
 *
 * <pre>{@code
 * @Inject WorkloadCertificate workload;
 *
 * HttpClient.newBuilder().sslContext(workload.sslContext())...            // JDK, mTLS
 * new HttpClientOptions().setSsl(true).setVerifyHost(true)
 *     .setKeyCertOptions(workload.keyCertOptions())
 *     .setTrustOptions(trust.trustOptions())                              // Vert.x
 * }</pre>
 *
 * <ul>
 *   <li><b>At boot, without blocking it</b>, a daemon thread makes an EC P-256 key, sends its CSR to
 *       {@code qits.workload-certificate.url} with the {@code qits} client's bearer, and holds the
 *       answer. The certificate names {@code application:<app>}, with the wire alias {@code
 *       <env>-<app>} as a DNS name, so a TLS listener can serve it too.
 *   <li><b>Renewal</b> at 2/3 of the life with 10% jitter, a new key every time; a failure retries
 *       after 30s, doubling to 10m, and keeps the certificate held until its {@code notAfter}.
 *   <li><b>The key never leaves the process</b>: it is never written, logged or answered. {@link
 *       #current()} carries the certificate and no key.
 *   <li>Until a certificate is held (off, a blank domain, the CA unreachable) {@link #keyManager()}
 *       presents nothing, so a client handshakes without one and falls back to its bearer.
 *   <li><b>Native-safe</b>: the key, the generator, its {@code SecureRandom}, the client and the
 *       thread are all made at run time; nothing is static.
 * </ul>
 */
@ApplicationScoped
public class WorkloadCertificate {

  private static final Logger LOG = Logger.getLogger(WorkloadCertificate.class);

  /** The certificate held, and what it says, without its key. */
  public record Current(
      X509Certificate certificate,
      List<X509Certificate> chain,
      String serial,
      String principal,
      Instant notAfter) {}

  /** The longest a TLS session of {@link #sslContext()} is resumed. */
  static final int SESSION_SECONDS = 3600;

  @Inject QitsHttpClients clients;
  @Inject OidcBearerSource oidc;
  @Inject PlatformTrust trust;

  private volatile WorkloadKeeper keeper;
  private ScheduledExecutorService scheduler;

  private final X509ExtendedKeyManager keyManager =
      new WorkloadKeeper.Rotating(
          () -> {
            WorkloadKeeper current = keeper;
            return current == null ? Optional.empty() : current.current();
          });

  /** The certificate held while it is valid, or empty. Never throws or blocks. */
  public Optional<Current> current() {
    WorkloadKeeper current = keeper;
    return current == null
        ? Optional.empty()
        : current
            .current()
            .map(
                held ->
                    new Current(
                        held.chain[0],
                        List.of(held.chain),
                        held.serial,
                        held.principal,
                        held.notAfter));
  }

  /** The key manager presenting the pair held now; one instance, rotating on renewal. */
  public X509ExtendedKeyManager keyManager() {
    return keyManager;
  }

  /** A TLS context of {@link #keyManager()} and {@link PlatformTrust#trustManager()}. */
  public SSLContext sslContext() {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(
          new KeyManager[] {keyManager}, new TrustManager[] {trust.trustManager()}, null);
      // A resumed session keeps the identity it was made with; an hour, far inside the renewal,
      // so a renewed certificate is the one presented soon after (JSSE's default is a day).
      context.getClientSessionContext().setSessionTimeout(SESSION_SECONDS);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("a TLS context cannot be built in this JVM", e);
    }
  }

  /** {@link #keyManager()} for a Vert.x client or server. */
  public KeyCertOptions keyCertOptions() {
    return KeyCertOptions.wrap(keyManager);
  }

  void start(@Observes StartupEvent event) {
    try {
      start(WorkloadSettings.read());
    } catch (RuntimeException e) {
      // Never fail a boot over the certificate: without one the service keeps its bearer.
      LOG.warnf("No workload certificate is kept: the keeper could not start: %s", e.toString());
    }
  }

  synchronized void start(WorkloadSettings settings) {
    if (!settings.enabled()) {
      LOG.debugf("Workload certificates are off (%s=false)", WorkloadSettings.ENABLED);
      return;
    }
    if (settings.url().isEmpty()) {
      LOG.infof("No workload certificate is kept: %s", settings.unresolved());
      return;
    }
    // Built here, at runtime init: no client, key, random or thread sits in a native image heap.
    HttpClient raw =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .sslContext(PlatformTrust.context(trust.trustManager()))
            .build();
    WorkloadKeeper current =
        new WorkloadKeeper(
            new WorkloadClient(clients.wrap(raw), settings.url().get(), oidc, settings.timeout()),
            Clock.systemUTC(),
            () -> ThreadLocalRandom.current().nextDouble(),
            settings.retry(),
            settings.retryMax(),
            settings.url().get().toString());
    keeper = current;
    ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "qits-workload-certificate");
              thread.setDaemon(true);
              return thread;
            });
    scheduler = executor;
    executor.schedule(() -> cycle(executor, current), 0, TimeUnit.MILLISECONDS);
  }

  /** One attempt, then the next one scheduled after it, so two never overlap. */
  private static void cycle(ScheduledExecutorService executor, WorkloadKeeper keeper) {
    Duration next = Duration.ofSeconds(30);
    try {
      next = keeper.attempt();
    } finally {
      if (!executor.isShutdown()) {
        try {
          executor.schedule(() -> cycle(executor, keeper), next.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
          // Shut down between the check and the schedule: nothing more to do.
        }
      }
    }
  }

  void stop(@Observes ShutdownEvent event) {
    ScheduledExecutorService current;
    synchronized (this) {
      current = scheduler;
      scheduler = null;
    }
    if (current != null) {
      current.shutdownNow();
    }
  }
}
