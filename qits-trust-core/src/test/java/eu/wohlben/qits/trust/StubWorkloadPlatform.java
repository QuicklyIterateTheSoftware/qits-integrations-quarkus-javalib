package eu.wohlben.qits.trust;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.util.Map;

/**
 * {@link FakeWorkloadDoor} as a Quarkus test resource: the workload certificate door and the idp's
 * token endpoint behind the named {@code qits} oidc client, the keeper switched on. The anchors
 * poller is off: the door is plain HTTP and nothing here needs it.
 */
public class StubWorkloadPlatform implements QuarkusTestResourceLifecycleManager {

  static volatile FakeWorkloadDoor door;

  @Override
  public Map<String, String> start() {
    try {
      door = new FakeWorkloadDoor();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return Map.ofEntries(
        Map.entry("qits.trust.enabled", "false"),
        Map.entry("qits.workload-certificate.enabled", "true"),
        Map.entry("qits.workload-certificate.url", door.url().toString()),
        Map.entry("quarkus.oidc-client.qits.auth-server-url", door.base() + "/idp"),
        Map.entry("quarkus.oidc-client.qits.discovery-enabled", "false"),
        Map.entry("quarkus.oidc-client.qits.token-path", "token"),
        Map.entry("quarkus.oidc-client.qits.client-id", "dev-qits-edge"),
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
