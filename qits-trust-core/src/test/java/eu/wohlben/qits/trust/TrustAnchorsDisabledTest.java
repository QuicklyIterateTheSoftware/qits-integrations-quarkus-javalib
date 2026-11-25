package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@code qits.trust.enabled=false}, the shape a consumer's test profile takes: the door is up and
 * serving, and still nothing asks it, and the oidc client is never asked for a token.
 */
@QuarkusTest
@TestProfile(TrustAnchorsDisabledTest.Off.class)
@WithTestResource(StubPlatform.class)
class TrustAnchorsDisabledTest {

  public static class Off implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("qits.trust.enabled", "false");
    }
  }

  @Inject TrustAnchors anchors;

  @Test
  void nothingIsFetchedAndNothingIsHeld() throws InterruptedException {
    Thread.sleep(500);
    assertEquals(Optional.empty(), anchors.pem());
    assertEquals(Optional.empty(), anchors.envEntry());
    assertEquals(0, StubPlatform.door.requests.size());
    assertEquals(0, StubPlatform.door.minted.get());
  }
}
