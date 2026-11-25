package eu.wohlben.qits.trust;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.util.Map;

/**
 * {@link FakeCertificates} as a Quarkus test resource: the anchors door, serving {@link
 * Fixtures#CA_ONE} from the start, and the idp's token endpoint behind the named {@code qits} oidc
 * client. The door is static so a test can read what it was asked.
 */
public class StubPlatform implements QuarkusTestResourceLifecycleManager {

  static volatile FakeCertificates door;

  @Override
  public Map<String, String> start() {
    door = new FakeCertificates();
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    return Map.ofEntries(
        Map.entry("qits.trust.anchors-url", door.url().toString()),
        Map.entry("quarkus.oidc-client.qits.auth-server-url", door.base() + "/idp"),
        Map.entry("quarkus.oidc-client.qits.discovery-enabled", "false"),
        Map.entry("quarkus.oidc-client.qits.token-path", "token"),
        Map.entry("quarkus.oidc-client.qits.client-id", "test-trust"),
        Map.entry("quarkus.oidc-client.qits.credentials.secret", "secret"),
        Map.entry("quarkus.oidc-client.qits.grant.type", "client"),
        Map.entry("quarkus.oidc-client.qits.early-tokens-acquisition", "false"),
        Map.entry("quarkus.oidc-client.qits.client-enabled", "true"));
  }

  @Override
  public void stop() {
    if (door != null) {
      door.close();
    }
  }
}
