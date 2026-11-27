package eu.wohlben.qits.trust;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The {@code qits.workload-certificate.*} keys, read once when {@link WorkloadCertificate} starts
 * (qits-2758). Read from {@link ConfigProvider}, never injected, for {@link TrustSettings}' reason:
 * the URL's default expands {@code ${QITS_DOMAIN}}, and a blank domain must not refuse a boot.
 *
 * @param enabled {@code qits.workload-certificate.enabled}: opt-in, false by default
 * @param url the workload certificate door, or empty when it cannot be resolved
 * @param unresolved why {@code url} is empty, or null when it is present
 * @param timeout one issuance's request timeout
 * @param retry the first pause after a failure; it doubles per failure in a row
 * @param retryMax the longest pause after a failure
 */
public record WorkloadSettings(
    boolean enabled,
    Optional<URI> url,
    String unresolved,
    Duration timeout,
    Duration retry,
    Duration retryMax) {

  public static final String PREFIX = "qits.workload-certificate.";
  public static final String ENABLED = PREFIX + "enabled";
  public static final String URL = PREFIX + "url";
  public static final String TIMEOUT = PREFIX + "timeout";
  public static final String RETRY = PREFIX + "retry";
  public static final String RETRY_MAX = PREFIX + "retry-max";

  /** The current values, from the running application's config. */
  public static WorkloadSettings read() {
    return from(ConfigProvider.getConfig());
  }

  static WorkloadSettings from(Config config) {
    Optional<URI> url = Optional.empty();
    String unresolved = null;
    try {
      Optional<String> raw = config.getOptionalValue(URL, String.class);
      if (raw.isEmpty() || raw.get().isBlank()) {
        unresolved = URL + " is not set";
      } else {
        URI parsed = URI.create(raw.get().strip());
        String host = parsed.getHost();
        if (host == null || host.isBlank() || host.contains("..") || host.endsWith(".")) {
          unresolved = URL + " '" + raw.get() + "' names no usable host (is QITS_DOMAIN blank?)";
        } else {
          url = Optional.of(parsed);
        }
      }
    } catch (RuntimeException e) {
      unresolved = URL + " cannot be resolved (is QITS_DOMAIN blank?): " + e.getMessage();
    }
    return new WorkloadSettings(
        config.getOptionalValue(ENABLED, Boolean.class).orElse(false),
        url,
        unresolved,
        config.getOptionalValue(TIMEOUT, Duration.class).orElse(Duration.ofSeconds(10)),
        config.getOptionalValue(RETRY, Duration.class).orElse(Duration.ofSeconds(30)),
        config.getOptionalValue(RETRY_MAX, Duration.class).orElse(Duration.ofMinutes(10)));
  }
}
