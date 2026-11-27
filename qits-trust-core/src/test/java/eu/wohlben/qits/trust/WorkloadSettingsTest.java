package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The shipped {@code qits.workload-certificate.*} defaults, under a real SmallRye config. */
class WorkloadSettingsTest {

  private static WorkloadSettings with(Map<String, String> values) throws Exception {
    SmallRyeConfig config =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .addDiscoveredConverters()
            .withSources(
                new PropertiesConfigSource(
                    WorkloadSettingsTest.class
                        .getClassLoader()
                        .getResource("META-INF/microprofile-config.properties"),
                    100))
            .withSources(new PropertiesConfigSource(new HashMap<>(values), "test", 300))
            .build();
    return WorkloadSettings.from(config);
  }

  @Test
  void itIsOffByDefaultAndPointsAtTheDoor() throws Exception {
    WorkloadSettings settings = with(Map.of("QITS_DOMAIN", "example.org"));
    assertFalse(settings.enabled(), "opt-in");
    assertEquals(
        Optional.of(
            URI.create(
                "https://certificates.qits.example.org/certificates/api/workload-certificates")),
        settings.url());
    assertEquals(Duration.ofSeconds(10), settings.timeout());
    assertEquals(Duration.ofSeconds(30), settings.retry());
    assertEquals(Duration.ofMinutes(10), settings.retryMax());
  }

  @Test
  void aBlankDomainLeavesNoUrlAndSaysWhy() throws Exception {
    WorkloadSettings settings = with(Map.of("qits.workload-certificate.enabled", "true"));
    assertTrue(settings.enabled());
    assertEquals(Optional.empty(), settings.url());
    assertTrue(
        settings.unresolved().startsWith("qits.workload-certificate.url"), settings.unresolved());
  }
}
