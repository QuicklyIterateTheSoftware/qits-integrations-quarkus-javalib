package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The bean in a booted application: the startup fetch happens on its own, carries the {@code qits}
 * oidc client's token minted against the stub idp, and the bundle becomes the env entry.
 */
@QuarkusTest
@WithTestResource(StubPlatform.class)
class TrustAnchorsTest {

  @Inject TrustAnchors anchors;

  @Test
  void theStartupFetchCarriesTheOidcBearerAndYieldsTheEnvEntry() {
    Optional<String> pem = await(Duration.ofSeconds(15));
    assertEquals(Optional.of(Fixtures.CA_ONE), pem);
    assertEquals(
        Optional.of(Map.entry("QITS_TRUST_ANCHORS", Fixtures.CA_ONE)), anchors.envEntry());
    FakeCertificates.Request first = StubPlatform.door.requests.getFirst();
    assertEquals("application/x-pem-file", first.accept());
    assertTrue(
        first.authorization() != null && first.authorization().startsWith("Bearer token-"),
        String.valueOf(first.authorization()));
    assertTrue(StubPlatform.door.minted.get() >= 1);
  }

  private Optional<String> await(Duration within) {
    long deadline = System.nanoTime() + within.toNanos();
    while (System.nanoTime() < deadline) {
      Optional<String> pem = anchors.pem();
      if (pem.isPresent()) {
        return pem;
      }
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    return anchors.pem();
  }
}
