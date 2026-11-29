package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.client.Tokens;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** When a held token is renewed (qits-2815): before its exp, never in its exp second. */
class OidcBearerSourceTest {

  private static Tokens expiringAt(Long exp, Duration skew) {
    return new Tokens("tok", exp, skew, null, null, null, "qits-agents");
  }

  @Test
  void aTokenInItsExpSecondIsNotUsable() {
    // TokensHelper's `now > exp` still hands this one out; every resource server refuses it.
    assertFalse(OidcBearerSource.usable(expiringAt(1000L, null), 1000));
  }

  @Test
  void aTokenIsRenewedThirtySecondsBeforeItsExp() {
    assertTrue(OidcBearerSource.usable(expiringAt(1000L, null), 969));
    assertFalse(OidcBearerSource.usable(expiringAt(1000L, null), 970));
  }

  @Test
  void aLongerConfiguredSkewWinsAShorterOneDoesNot() {
    assertFalse(OidcBearerSource.usable(expiringAt(1000L, Duration.ofSeconds(60)), 945));
    assertTrue(OidcBearerSource.usable(expiringAt(1000L, Duration.ofSeconds(5)), 969));
  }

  @Test
  void nothingHeldOrNoExpiry() {
    assertFalse(OidcBearerSource.usable(null, 0));
    assertTrue(OidcBearerSource.usable(expiringAt(null, null), Long.MAX_VALUE));
  }
}
