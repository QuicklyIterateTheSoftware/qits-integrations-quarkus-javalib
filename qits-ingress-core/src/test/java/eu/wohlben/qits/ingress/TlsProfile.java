package eu.wohlben.qits.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/**
 * A service with {@code tls: wildcard}: the deployer's variables come from {@link TlsResource},
 * which Quarkus applies at run time only. The overrides here are what a service writes in its own
 * {@code application.properties}; none of them turns direct ingress on. So the build behind this
 * profile is the same as a build behind the edge.
 */
public class TlsProfile implements QuarkusTestProfile {

  static final String DOMAIN = "example.test";

  static final String HOST = "registry.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.ingress.docker-realm", "true",
        "qits.ingress.anonymous-paths", "/public/*",
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.idp.retry-window", "1s");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(
        new TestResourceEntry(TlsResource.class), new TestResourceEntry(MockIdpResource.class));
  }
}
