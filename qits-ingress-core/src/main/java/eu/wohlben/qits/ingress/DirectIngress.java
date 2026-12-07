package eu.wohlben.qits.ingress;

import eu.wohlben.qits.ingress.tls.WildcardListener;
import eu.wohlben.qits.ingress.tls.WildcardTls;
import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Turns on direct ingress at run time, when the deployer hands the service the platform
 * certificate.
 *
 * <p>{@code tls: wildcard} in {@code .config/qits/deployments.yml} makes the deployer set {@value
 * #CERT_FILE} and {@value #KEY_FILE}. With both set, this source switches on what the edge did for
 * the service:
 *
 * <ul>
 *   <li>TLS on 443 from the {@value WildcardTls#NAME} configuration, which {@link WildcardTls}
 *       fills from the certificate source. With {@value #SEPARATE_LISTENER}{@code =true} this
 *       source sets no HTTP server key, and {@link WildcardListener} serves 443 instead;
 *   <li>the gate on every port, health left open;
 *   <li>CORS for pages under the platform domain;
 *   <li>421 for a TLS request to a name not in {@value #SERVED_HOSTS};
 *   <li>a 5 s shutdown delay.
 * </ul>
 *
 * <p>Without the two variables it adds nothing, and the service runs exactly as without this jar.
 * The docker realm and the session gate stay opt-in: a service turns them on in its own {@code
 * application.properties}, and they act only while the gate is on.
 *
 * <p><b>Every value here is a default; anything the service sets wins.</b> The ordinal is {@value
 * #ORDINAL}: just above the defaults of Quarkus and of config mappings ({@code
 * Integer.MIN_VALUE}), below every other source. That is the only place that holds in both builds.
 * {@code application.properties} is read at 250 on the JVM, but a native image has no such source:
 * Quarkus records the file at build time into "Runtime Values" at ordinal 0. Up to
 * 2026.1207.130104 this source had ordinal 150, so on the JVM the service's file won and in the
 * native image this source won (qits-idp's gate went on in production, against its own {@code
 * qits.ingress.auth.enabled=false}).
 *
 * <p>So a service overrides a part with a line in its {@code application.properties}, an
 * environment variable, a system property or a config source of its own, in either build.
 * {@code QITS_INGRESS_TLS_ENABLED=false} keeps all of it off.
 *
 * <p>The decision is made from run-time values only, and no bean depends on it at build time. So
 * one build, the native image included, serves both modes.
 */
public class DirectIngress implements ConfigSourceFactory {

  /**
   * Just above the defaults ({@code Integer.MIN_VALUE}): the values here must beat Quarkus' own
   * defaults ({@code quarkus.http.ssl-port=8443}) and the mapping defaults ({@code
   * qits.ingress.auth.enabled=false}), and nothing else.
   */
  static final int ORDINAL = Integer.MIN_VALUE + 1000;

  static final String NAME = "qits-ingress-core direct ingress";

  /** The deployer's variables for {@code tls: wildcard}: the chain and the key, PEM. */
  public static final String CERT_FILE = "QITS_TLS_CERT_FILE";

  public static final String KEY_FILE = "QITS_TLS_KEY_FILE";

  /** The full host names the service serves, comma-separated (qits-deployments-service). */
  public static final String SERVED_HOSTS = "QITS_SERVED_HOSTS";

  /** The off switch for all of direct ingress, as a key and as the setting. */
  static final String TLS_SWITCH = "qits.ingress.tls.enabled";

  static final String TLS_SWITCH_ENV = "QITS_INGRESS_TLS_ENABLED";

  static final String SHUTDOWN_DELAY = "5s";

  /** The opt-in for a separate wildcard listener; see {@link IngressConfig.Tls#separateListener}. */
  public static final String SEPARATE_LISTENER = "qits.ingress.tls.separate-listener";

  @Override
  public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
    Map<String, String> properties = properties(name -> value(context, name));
    if (properties.isEmpty()) {
      return List.of();
    }
    return List.of(new PropertiesConfigSource(properties, NAME, ORDINAL));
  }

  /**
   * Whether direct ingress is on: both certificate variables name a file, and the off switch is
   * not {@code false}.
   */
  public static boolean active(Function<String, String> lookup) {
    if (blank(lookup.apply(CERT_FILE)) || blank(lookup.apply(KEY_FILE))) {
      return false;
    }
    String off = lookup.apply(TLS_SWITCH_ENV);
    if (off == null) {
      off = lookup.apply(TLS_SWITCH);
    }
    return off == null || !off.strip().toLowerCase(Locale.ROOT).equals("false");
  }

  /** What this source adds, given a lookup of the values already known. Empty when off. */
  static Map<String, String> properties(Function<String, String> lookup) {
    if (!active(lookup)) {
      return Map.of();
    }
    Map<String, String> properties = new LinkedHashMap<>();
    if (!separateListener(lookup)) {
      properties.put("quarkus.http.tls-configuration-name", WildcardTls.NAME);
      properties.put("quarkus.http.ssl-port", "443");
    }
    properties.put("qits.ingress.auth.enabled", "true");
    properties.put("qits.ingress.cors.enabled", "true");
    properties.put("qits.ingress.shutdown.delay", SHUTDOWN_DELAY);
    String hosts = lookup.apply(SERVED_HOSTS);
    if (!blank(hosts)) {
      properties.put("qits.ingress.hosts", hosts.strip());
    }
    return properties;
  }

  /**
   * Whether the service serves the wildcard certificate on a listener of this module's own ({@value
   * #SEPARATE_LISTENER}), leaving its HTTP server's TLS port to itself.
   */
  public static boolean separateListener(Function<String, String> lookup) {
    String value = lookup.apply(SEPARATE_LISTENER);
    return value != null && value.strip().toLowerCase(Locale.ROOT).equals("true");
  }

  private static String value(ConfigSourceContext context, String name) {
    ConfigValue value = context.getValue(name);
    return value == null ? null : value.getValue();
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
