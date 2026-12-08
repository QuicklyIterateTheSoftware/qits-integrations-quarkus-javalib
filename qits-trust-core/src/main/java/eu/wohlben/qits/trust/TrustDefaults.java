package eu.wohlben.qits.trust;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.PropertiesConfigSource;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * The defaults of the {@code qits.trust.*} and {@code qits.workload-certificate.*} keys.
 *
 * <p><b>Every value here is a default; anything the service sets wins.</b> The ordinal is {@value
 * #ORDINAL}: just above the defaults of Quarkus and of config mappings ({@code Integer.MIN_VALUE}),
 * below every other source, as qits-ingress-core's {@code DirectIngress}. That is the only place
 * that holds in both builds. {@code application.properties} is read at 250 on the JVM, but a native
 * image has no such source: Quarkus records the file at build time into "Runtime Values" at ordinal
 * 0. Up to 2026.1208.172458 these values shipped in {@code META-INF/microprofile-config.properties}
 * at ordinal 100, so on the JVM the service's file won and in the native image the library won
 * (qits-3457).
 *
 * <p>Registered in {@code META-INF/services/io.smallrye.config.ConfigSourceFactory}, the way
 * Quarkus loads a config source in both builds.
 *
 * <p>The two URLs expand {@code ${QITS_DOMAIN}}, which has no default anywhere on the estate (qits-1402):
 * {@link TrustSettings} and {@link WorkloadSettings} resolve them when they start, so a process with
 * no domain boots and stays empty.
 */
public class TrustDefaults implements ConfigSourceFactory {

  /** Just above the defaults ({@code Integer.MIN_VALUE}), below every other source. */
  static final int ORDINAL = Integer.MIN_VALUE + 1000;

  static final String NAME = "qits-trust-core defaults";

  /** Every default, in the order the README's table lists them. */
  static final Map<String, String> DEFAULTS = defaults();

  @Override
  public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
    return List.of(source());
  }

  /** The source itself, at {@value #ORDINAL}. */
  static ConfigSource source() {
    return new PropertiesConfigSource(new LinkedHashMap<>(DEFAULTS), NAME, ORDINAL);
  }

  private static Map<String, String> defaults() {
    Map<String, String> defaults = new LinkedHashMap<>();
    // TRUST ANCHORS (epic qits-2524). The switch: false means no fetch, no thread, no oidc client,
    // and TrustAnchors stays empty. A consumer's %test profile sets it.
    defaults.put(TrustSettings.ENABLED, "true");
    // qits-certificates' anchors door at its edge host, resolved when the poller starts.
    defaults.put(
        TrustSettings.ANCHORS_URL,
        "https://certificates.qits.${QITS_DOMAIN}/certificates/api/anchors");
    // How often the bundle is asked for again once one is held (with If-None-Match).
    defaults.put(TrustSettings.POLL, "10m");
    // Until the first bundle is held, the pause between fetches; afterwards a failure waits the poll.
    defaults.put(TrustSettings.INITIAL_RETRY, "30s");
    // The fetch's own timeout.
    defaults.put(TrustSettings.TIMEOUT, "10S");
    // The bearer: qits-certificates is exposure: private, so the edge answers 401 to a bare request.
    defaults.put(TrustSettings.BEARER_ENABLED, "true");
    defaults.put(TrustSettings.BEARER_CLIENT, "qits");
    // The longest one fetch waits for a token that is not cached yet.
    defaults.put(TrustSettings.BEARER_TIMEOUT, "5S");

    // WORKLOAD CERTIFICATE (epic qits-2626, qits-2758). OPT-IN: off unless the service turns it on.
    defaults.put(WorkloadSettings.ENABLED, "false");
    defaults.put(
        WorkloadSettings.URL,
        "https://certificates.qits.${QITS_DOMAIN}/certificates/api/workload-certificates");
    // One issuance's request timeout.
    defaults.put(WorkloadSettings.TIMEOUT, "10S");
    // After a failure: the first pause, doubling per failure in a row up to retry-max.
    defaults.put(WorkloadSettings.RETRY, "30S");
    defaults.put(WorkloadSettings.RETRY_MAX, "10M");
    return Collections.unmodifiableMap(defaults);
  }
}
