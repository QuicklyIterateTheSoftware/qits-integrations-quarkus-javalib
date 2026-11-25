package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The keys as a consumer's SmallRye config resolves them, the module's shipped defaults included —
 * in particular what a blank or missing {@code QITS_DOMAIN} does to the default URL.
 */
class TrustSettingsTest {

  @Test
  void theDefaultsWithADomain() {
    TrustSettings settings = TrustSettings.from(config(Map.of("QITS_DOMAIN", "example.test")));
    assertTrue(settings.enabled());
    assertEquals(
        URI.create("https://certificates.qits.example.test/certificates/api/anchors"),
        settings.url().orElseThrow());
    assertEquals(Duration.ofMinutes(10), settings.poll());
    assertEquals(Duration.ofSeconds(30), settings.initialRetry());
    assertEquals(Duration.ofSeconds(10), settings.timeout());
    assertTrue(settings.bearer());
    assertEquals("qits", settings.client());
    assertEquals(Duration.ofSeconds(5), settings.tokenTimeout());
  }

  @Test
  void aBlankDomainLeavesNoUrlAndSaysWhy() {
    TrustSettings settings = TrustSettings.from(config(Map.of("QITS_DOMAIN", "")));
    assertTrue(settings.url().isEmpty());
    assertTrue(settings.unresolved().contains("QITS_DOMAIN"), settings.unresolved());
  }

  @Test
  void aMissingDomainLeavesNoUrl() {
    assertTrue(TrustSettings.from(config(Map.of())).url().isEmpty());
  }

  @Test
  void anExplicitUrlNeedsNoDomain() {
    TrustSettings settings =
        TrustSettings.from(
            config(Map.of("qits.trust.anchors-url", "http://localhost:8080/certificates/api/anchors")));
    assertEquals(
        URI.create("http://localhost:8080/certificates/api/anchors"), settings.url().orElseThrow());
  }

  @Test
  void theSwitchesAndTheClientName() {
    TrustSettings settings =
        TrustSettings.from(
            config(
                Map.of(
                    "qits.trust.enabled", "false",
                    "qits.trust.bearer.enabled", "false",
                    "qits.trust.bearer.client", "peers",
                    "qits.trust.poll", "30s",
                    "qits.trust.initial-retry", "2s")));
    assertFalse(settings.enabled());
    assertFalse(settings.bearer());
    assertEquals("peers", settings.client());
    assertEquals(Duration.ofSeconds(30), settings.poll());
    assertEquals(Duration.ofSeconds(2), settings.initialRetry());
  }

  private static PropertiesConfigSource defaults() {
    try {
      return new PropertiesConfigSource(
          TrustSettingsTest.class.getResource("/META-INF/microprofile-config.properties"), 100);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The application's values (ordinal 250) over the module's shipped defaults (100). */
  private static SmallRyeConfig config(Map<String, String> application) {
    Map<String, String> values = new HashMap<>(application);
    return new SmallRyeConfigBuilder()
        .addDefaultInterceptors()
        .addDiscoveredConverters()
        .withSources(defaults())
        .withSources(new PropertiesConfigSource(values, "test", 250))
        .build();
  }
}
