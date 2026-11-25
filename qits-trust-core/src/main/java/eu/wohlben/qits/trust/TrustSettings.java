package eu.wohlben.qits.trust;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The {@code qits.trust.*} keys, read once when {@link TrustAnchors} starts.
 *
 * <p><b>Read from {@link ConfigProvider}, never injected</b>, for qits-telemetry-core's reason: the
 * URL's default expands {@code ${QITS_DOMAIN}}, which carries no default anywhere on the estate, and
 * an injected {@code @ConfigProperty} would refuse to boot a consumer whose domain is blank. Read
 * here, an unresolvable URL is {@link Optional#empty()} and the client simply stays empty.
 *
 * @param enabled {@code qits.trust.enabled}: false switches everything off
 * @param url the anchors door, or empty when it cannot be resolved (blank {@code QITS_DOMAIN})
 * @param unresolved why {@code url} is empty, or null when it is present
 * @param poll the pause between fetches once a bundle is held
 * @param initialRetry the pause between fetches while no bundle is held yet
 * @param timeout one fetch's request timeout
 * @param bearer whether the fetch carries the named oidc client's token
 * @param client the {@code quarkus.oidc-client.<name>} that mints it
 * @param tokenTimeout how long one fetch may wait for a token that is not cached
 */
public record TrustSettings(
    boolean enabled,
    Optional<URI> url,
    String unresolved,
    Duration poll,
    Duration initialRetry,
    Duration timeout,
    boolean bearer,
    String client,
    Duration tokenTimeout) {

  public static final String PREFIX = "qits.trust.";
  public static final String ENABLED = PREFIX + "enabled";
  public static final String ANCHORS_URL = PREFIX + "anchors-url";
  public static final String POLL = PREFIX + "poll";
  public static final String INITIAL_RETRY = PREFIX + "initial-retry";
  public static final String TIMEOUT = PREFIX + "timeout";
  public static final String BEARER_ENABLED = PREFIX + "bearer.enabled";
  public static final String BEARER_CLIENT = PREFIX + "bearer.client";
  public static final String BEARER_TIMEOUT = PREFIX + "bearer.timeout";

  /** The current values, from the running application's config. */
  public static TrustSettings read() {
    return from(ConfigProvider.getConfig());
  }

  static TrustSettings from(Config config) {
    Optional<URI> url = Optional.empty();
    String unresolved = null;
    try {
      Optional<String> raw = config.getOptionalValue(ANCHORS_URL, String.class);
      if (raw.isEmpty() || raw.get().isBlank()) {
        unresolved = ANCHORS_URL + " is not set";
      } else {
        URI parsed = URI.create(raw.get().strip());
        if (parsed.getHost() == null || parsed.getHost().isBlank() || parsed.getHost().contains("..")
            || parsed.getHost().endsWith(".")) {
          unresolved = ANCHORS_URL + " '" + raw.get() + "' names no usable host (is QITS_DOMAIN blank?)";
        } else {
          url = Optional.of(parsed);
        }
      }
    } catch (RuntimeException e) {
      // An unexpandable ${QITS_DOMAIN} (missing or blank) lands here, as does a malformed URL.
      unresolved = ANCHORS_URL + " cannot be resolved (is QITS_DOMAIN blank?): " + e.getMessage();
    }
    return new TrustSettings(
        config.getOptionalValue(ENABLED, Boolean.class).orElse(true),
        url,
        unresolved,
        config.getOptionalValue(POLL, Duration.class).orElse(Duration.ofMinutes(10)),
        config.getOptionalValue(INITIAL_RETRY, Duration.class).orElse(Duration.ofSeconds(30)),
        config.getOptionalValue(TIMEOUT, Duration.class).orElse(Duration.ofSeconds(10)),
        config.getOptionalValue(BEARER_ENABLED, Boolean.class).orElse(true),
        config.getOptionalValue(BEARER_CLIENT, String.class).orElse("qits"),
        config.getOptionalValue(BEARER_TIMEOUT, Duration.class).orElse(Duration.ofSeconds(5)));
  }
}
