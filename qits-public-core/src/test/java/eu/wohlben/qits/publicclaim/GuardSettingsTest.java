package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The qits.public.* bounds and the guard against Quarkus' own endpoints (qits-3523). */
class GuardSettingsTest {

  static SmallRyeConfig config(Map<String, String> values) {
    Map<String, String> all = new HashMap<>(Map.of("QITS_DOMAIN", "example.test"));
    all.putAll(values);
    return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(all, "test", 300)).build();
  }

  static PublicClaimSettings settings(Map<String, String> values) {
    return PublicClaimSettings.from(
        config(values),
        name -> name.equals("qits/public.yml")
            ? Optional.of("version: 1\nclaims:\n  - prefix: /onboarding/api\n")
            : Optional.empty());
  }

  @Test
  void theBoundsHaveSafeDefaults() {
    Guard g = settings(Map.of()).guard();
    assertEquals("public.qits.example.test", g.publicHost());
    assertEquals(Guard.DEFAULT_MAX_BODY_BYTES, g.maxBodyBytes());
    assertEquals(Guard.DEFAULT_MAX_STREAMS, g.maxStreams());
    assertEquals(Guard.DEFAULT_IDLE_TIMEOUT, g.idleTimeout());
    assertEquals(Guard.DEFAULT_MAX_REQUEST_DURATION, g.maxRequestDuration());
  }

  @Test
  void theBoundsAreRead() {
    Guard g =
        settings(
                Map.of(
                    "qits.public.max-body-bytes", "2048",
                    "qits.public.max-streams", "8",
                    "qits.public.body-timeout", "5s",
                    "qits.public.extra-headers", "X-Captcha-Token"))
            .guard();
    assertEquals(2048, g.maxBodyBytes());
    assertEquals(8, g.maxStreams());
    assertEquals(Duration.ofSeconds(5), g.bodyTimeout());
    assertEquals(List.of("x-captcha-token"), g.extraHeaders());
  }

  @Test
  void noBoundCanBeTurnedOffAndABadValueRefusesTheStart() {
    for (var bad :
        List.of(
            Map.of("qits.public.max-body-bytes", "0"),
            Map.of("qits.public.max-body-bytes", "-1"),
            Map.of("qits.public.max-streams", "0"),
            Map.of("qits.public.max-header-bytes", "lots"),
            Map.of("qits.public.idle-timeout", "0s"),
            Map.of("qits.public.max-request-duration", "0s"),
            Map.of("qits.public.extra-headers", "X-Qits-User"),
            Map.of("qits.public.extra-headers", "*"),
            Map.of("qits.public.target-host", "10.0.0.5"),
            Map.of("qits.public.target-host", "localhost"))) {
      PublicClaimSettings s = settings(bad);
      assertNotNull(s.refusal(), bad.toString());
    }
  }

  @Test
  void aClaimOverQuarkusOwnEndpointsRefusesTheStart() {
    assertNull(PublicClaims.managementOverlap(config(Map.of()), List.of("/onboarding/api")));
    assertNotNull(PublicClaims.managementOverlap(config(Map.of()), List.of("/q/metrics")));
    assertNotNull(PublicClaims.managementOverlap(
        config(Map.of("quarkus.http.non-application-root-path", "/onboarding/q")), List.of("/onboarding")));
    assertNotNull(PublicClaims.managementOverlap(
        config(Map.of("quarkus.http.root-path", "/app", "quarkus.http.non-application-root-path", "q")),
        List.of("/app/q/health")));
    String why = PublicClaims.managementOverlap(
        config(Map.of("quarkus.http.non-application-root-path", "/")), List.of("/onboarding/api"));
    assertTrue(why != null && why.contains("non-application-root-path"), why);
  }
}
