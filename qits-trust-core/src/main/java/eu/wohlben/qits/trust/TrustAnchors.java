package eu.wohlben.qits.trust;

import eu.wohlben.qits.http.QitsHttpClients;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/**
 * The platform's trust anchors: the PEM bundle of qits-certificates' CA certificates, for a creator
 * to hand to the containers it makes as {@code QITS_TRUST_ANCHORS}.
 *
 * <pre>{@code
 * @Inject TrustAnchors anchors;
 *
 * anchors.envEntry().ifPresent(e -> env.put(e.getKey(), e.getValue()));
 * }</pre>
 *
 * <p>At startup this bean schedules the first fetch on a thread of its own and returns, so boot
 * never waits on qits-certificates; it fetches again every {@code qits.trust.poll}. Until a fetch
 * has succeeded both accessors are empty, and a creator leaves the variable out — a container then
 * starts with the public trust it always had. Neither accessor ever throws or blocks.
 *
 * <p>Off entirely with {@code qits.trust.enabled=false} (no thread, no request, no oidc client), and
 * empty with one INFO when the anchors URL cannot be resolved because {@code QITS_DOMAIN} is blank.
 */
@ApplicationScoped
public class TrustAnchors {

  private static final Logger LOG = Logger.getLogger(TrustAnchors.class);

  /** The variable a container receives the bundle in. */
  public static final String ENV = "QITS_TRUST_ANCHORS";

  @Inject QitsHttpClients clients;
  @Inject OidcBearerSource oidc;

  private volatile AnchorPoller poller;
  private ScheduledExecutorService scheduler;

  /** The PEM bundle last fetched, or empty before the first success. Never throws. */
  public Optional<String> pem() {
    AnchorPoller current = poller;
    return current == null ? Optional.empty() : current.pem();
  }

  /** The env entry to add to a container: {@code QITS_TRUST_ANCHORS=<pem>}, or empty. */
  public Optional<Map.Entry<String, String>> envEntry() {
    return pem().map(pem -> Map.entry(ENV, pem));
  }

  void start(@Observes StartupEvent event) {
    try {
      start(TrustSettings.read());
    } catch (RuntimeException e) {
      // Never fail a boot over trust anchors: the creators degrade to "no variable" without them.
      LOG.warnf("Trust anchors are not fetched: the client could not start: %s", e.toString());
    }
  }

  synchronized void start(TrustSettings settings) {
    if (!settings.enabled()) {
      LOG.debugf("Trust anchors are off (%s=false)", TrustSettings.ENABLED);
      return;
    }
    if (settings.url().isEmpty()) {
      LOG.infof(
          "Trust anchors are not fetched, so containers are created without %s: %s",
          ENV, settings.unresolved());
      return;
    }
    // Built here, at runtime init: no client, executor or thread ever sits in a native image heap.
    HttpClient raw =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    poller =
        new AnchorPoller(
            clients.wrap(raw),
            settings.url().get(),
            settings.bearer() ? oidc : BearerSource.NONE,
            settings.timeout());
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "qits-trust-anchors");
              thread.setDaemon(true);
              return thread;
            });
    AnchorPoller current = poller;
    // Fixed DELAY, so a slow fetch is never overlapped by the next one.
    scheduler.scheduleWithFixedDelay(
        current::poll, 0, Math.max(1, settings.poll().toMillis()), TimeUnit.MILLISECONDS);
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
