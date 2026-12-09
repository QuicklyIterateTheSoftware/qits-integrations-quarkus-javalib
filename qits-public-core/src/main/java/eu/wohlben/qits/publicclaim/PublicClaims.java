package eu.wohlben.qits.publicclaim;

import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

/**
 * Claims the service's public paths at startup and releases them at shutdown (qits-3292). Off
 * unless the service ships its claim file at {@code qits/public.yml} (variant: {@code
 * qits/public.<variant>.yml}) on the classpath. A claim file the service cannot act on refuses the
 * start: a broken file, no address (no {@code QITS_DOMAIN}), or no workload certificate.
 */
@ApplicationScoped
public class PublicClaims {

  private static final Logger LOG = Logger.getLogger(PublicClaims.class);

  @Inject PublicClaimTls tls;

  private volatile PublicClaimClient client;
  private volatile Integer targetPort;

  void start(@Observes StartupEvent event) {
    Config config = ConfigProvider.getConfig();
    PublicClaimSettings s = PublicClaimSettings.from(config, PublicClaims::resource);
    if (s.refusal() != null) {
      throw new IllegalStateException("qits-public-core: " + s.refusal());
    }
    if (s.prefixes().isEmpty()) {
      LOG.debugf("No public path is claimed: %s", s.off());
      return;
    }
    String management = managementOverlap(config, s.prefixes());
    if (management != null) {
      throw new IllegalStateException("qits-public-core: " + management);
    }
    Optional<String> missing = tls.missing();
    if (missing.isPresent()) {
      throw new IllegalStateException("qits-public-core: " + s.file() + " claims paths, but " + missing.get());
    }
    client =
        new PublicClaimClient(
            new PublicClaimClient.Options(
                s.prefixes(), s.host(), s.port(), s.serverName(), tls.keyManager(), tls.trustManager(),
                s.service(), s.version(), instance(), s.targetHost(),
                () -> port(config, s), s.releaseGrace(), s.drainTimeout(), null, null, null, null,
                s.guard()));
    PublicRequestRoute.guard(s.guard() == null ? Guard.defaults(null) : s.guard());
    PublicRequestRoute.claimed(s.prefixes());
    client.start();
    LOG.infof("Claiming %s on %s:%d", s.prefixes(), s.host(), s.port());
  }

  /** At the start of Quarkus' shutdown delay, while the HTTP server still answers. */
  void release(@Observes ShutdownDelayInitiatedEvent event) {
    stop();
  }

  /** Without a shutdown delay: at shutdown. */
  void release(@Observes ShutdownEvent event) {
    stop();
  }

  private void stop() {
    PublicClaimClient c = client;
    if (c != null) {
      c.stop();
    }
  }

  /**
   * Why a claimed prefix would reach Quarkus' own endpoints (health, metrics, OpenAPI, the dev
   * UI), or null. They live under the non-application root path ({@code
   * quarkus.http.non-application-root-path}, default {@code q} under {@code quarkus.http.root-path});
   * a claimed prefix may neither lie under it nor hold it.
   */
  static String managementOverlap(Config config, java.util.List<String> prefixes) {
    String root = config.getOptionalValue("quarkus.http.root-path", String.class).orElse("/");
    String nonApp =
        config.getOptionalValue("quarkus.http.non-application-root-path", String.class).orElse("q");
    String path = nonApp.startsWith("/") ? nonApp : (root.endsWith("/") ? root : root + "/") + nonApp;
    while (path.length() > 1 && path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    for (String p : prefixes) {
      if (Guard.overlaps(p, path)) {
        return "the claimed prefix " + p + " overlaps Quarkus' own endpoints at " + path
            + " (quarkus.http.non-application-root-path)";
      }
    }
    return null;
  }

  /** The service's own HTTP port, read when the first request comes, once the server listens. */
  private int port(Config config, PublicClaimSettings s) {
    Integer p = targetPort;
    if (p == null) {
      p =
          s.targetPort()
              .orElseGet(
                  () ->
                      config
                          .getOptionalValue(
                              LaunchMode.current() == LaunchMode.TEST
                                  ? "quarkus.http.test-port"
                                  : "quarkus.http.port",
                              Integer.class)
                          .orElse(8080));
      targetPort = p;
    }
    return p;
  }

  private static String instance() {
    String host = System.getenv("HOSTNAME");
    if (host != null && !host.isBlank()) {
      return host;
    }
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (IOException e) {
      return "";
    }
  }

  static Optional<String> resource(String name) {
    ClassLoader loader = Thread.currentThread().getContextClassLoader();
    try (InputStream in = loader.getResourceAsStream(name)) {
      return in == null ? Optional.empty() : Optional.of(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new IllegalStateException("qits-public-core: " + name + " cannot be read", e);
    }
  }
}
