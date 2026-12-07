package eu.wohlben.qits.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/**
 * A service that keeps its own TLS port, as qits-certificates keeps its key listener: its own TLS
 * configuration {@value #OWN_TLS} on the HTTP server's TLS port, and the opt-in for a separate
 * wildcard listener. These are the lines such a service writes in its {@code
 * application.properties}; the deployer's variables come from {@link SeparateListenerResource} at
 * run time.
 */
public class SeparateListenerProfile implements QuarkusTestProfile {

  static final String OWN_TLS = "own-tls";

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.ingress.tls.separate-listener", "true",
        "quarkus.http.tls-configuration-name", OWN_TLS,
        "qits.ingress.anonymous-paths", "/public/*",
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.idp.retry-window", "1s",
        // Limits the separate listener must share with the HTTP server's own ports.
        "quarkus.http.idle-timeout", "2S",
        "quarkus.http.limits.max-header-size", "4K",
        "quarkus.http.limits.max-body-size", "1K");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(
        new TestResourceEntry(SeparateListenerResource.class),
        new TestResourceEntry(MockIdpResource.class));
  }
}
