package eu.wohlben.qits.ingress.tls;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Turns {@code qits.ingress.tls.enabled=true} into the HTTP server settings: TLS from {@value
 * WildcardTls#NAME} on port 443. The plain port stays as it is.
 *
 * <p>Ordinal 150: below a service's own {@code application.properties} (250), so a service can
 * still state another port, and above this jar's defaults (100).
 */
public class TlsSwitch implements ConfigSourceFactory {

  static final int ORDINAL = 150;

  @Override
  public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
    ConfigValue enabled = context.getValue("qits.ingress.tls.enabled");
    if (enabled == null || enabled.getValue() == null || !Boolean.parseBoolean(enabled.getValue().strip())) {
      return List.of();
    }
    return List.of(
        new PropertiesConfigSource(
            Map.of(
                "quarkus.http.tls-configuration-name", WildcardTls.NAME,
                "quarkus.http.ssl-port", "443"),
            "qits-ingress-core TLS switch",
            ORDINAL));
  }
}
