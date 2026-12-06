package eu.wohlben.qits.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/** TLS on, the service's one name declared, and a fast reload. */
public class TlsProfile implements QuarkusTestProfile {

  static final String HOST = "mirror.qits.example.test";

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.ingress.tls.enabled", "true",
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.hosts", HOST);
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(TlsResource.class));
  }
}
