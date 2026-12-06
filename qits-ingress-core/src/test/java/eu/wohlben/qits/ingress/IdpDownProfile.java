package eu.wohlben.qits.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.Map;

/** The gate with idp at an address nothing listens on. */
public class IdpDownProfile implements QuarkusTestProfile {

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.ingress.domain", "example.test",
        "qits.ingress.auth.enabled", "true",
        "qits.ingress.idp.url", "http://127.0.0.1:1/idp",
        "qits.ingress.idp.client-id", "dev-qits-sample",
        "qits.ingress.idp.client-secret", "sample-secret",
        "qits.ingress.idp.retry-window", "1s",
        "qits.ingress.idp.call-timeout", "500ms");
  }
}
