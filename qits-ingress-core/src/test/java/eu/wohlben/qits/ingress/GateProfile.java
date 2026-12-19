package eu.wohlben.qits.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/** A service with every request-side feature on, against the mock idp. */
public class GateProfile implements QuarkusTestProfile {

  static final String DOMAIN = "example.test";

  static final String HOST = "registry.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.ofEntries(
        Map.entry("qits.ingress.domain", DOMAIN),
        Map.entry("qits.ingress.auth.enabled", "true"),
        Map.entry("qits.ingress.docker-realm", "true"),
        Map.entry("qits.ingress.anonymous-paths", "/public/*"),
        Map.entry("qits.ingress.session-paths", "/pages/*"),
        Map.entry("qits.ingress.cors.enabled", "true"),
        Map.entry("qits.ingress.idp.client-id", "dev-qits-sample"),
        Map.entry("qits.ingress.idp.client-secret", "sample-secret"),
        Map.entry("qits.ingress.idp.retry-window", "1s"));
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(MockIdpResource.class));
  }
}
