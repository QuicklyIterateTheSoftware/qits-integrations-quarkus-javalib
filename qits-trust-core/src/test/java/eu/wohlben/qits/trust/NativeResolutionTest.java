package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;

/**
 * Every key {@link TrustDefaults} sets, resolved the way the JVM build and the native image resolve
 * it (qits-3457). No Quarkus application is built: the configuration is made from the same sources,
 * as qits-ingress-core's {@code NativeResolutionTest} does for {@code DirectIngress}.
 *
 * <ul>
 *   <li>The service's {@code application.properties}: at 250 on the JVM; in the native image
 *       recorded at build time into "Runtime Values" at ordinal 0 ({@code
 *       AbstractConfigBuilder.withRuntimeValues}).
 *   <li>The environment at 300.
 *   <li>{@link TrustDefaults} as Quarkus loads it, as a factory.
 * </ul>
 */
class NativeResolutionTest {

  /** Each key the library sets, its default, and a value a service would set instead. */
  private static final Map<String, String[]> KEYS =
      Map.ofEntries(
          Map.entry("qits.trust.enabled", new String[] {"true", "false"}),
          Map.entry(
              "qits.trust.anchors-url",
              new String[] {
                "https://certificates.qits.example.test/certificates/api/anchors",
                "http://certificates.internal:8080/certificates/api/anchors"
              }),
          Map.entry("qits.trust.poll", new String[] {"10m", "1m"}),
          Map.entry("qits.trust.initial-retry", new String[] {"30s", "5s"}),
          Map.entry("qits.trust.timeout", new String[] {"10S", "3S"}),
          Map.entry("qits.trust.bearer.enabled", new String[] {"true", "false"}),
          Map.entry("qits.trust.bearer.client", new String[] {"qits", "peers"}),
          Map.entry("qits.trust.bearer.timeout", new String[] {"5S", "1S"}),
          Map.entry("qits.workload-certificate.enabled", new String[] {"false", "true"}),
          Map.entry(
              "qits.workload-certificate.url",
              new String[] {
                "https://certificates.qits.example.test/certificates/api/workload-certificates",
                "http://certificates.internal:8080/certificates/api/workload-certificates"
              }),
          Map.entry("qits.workload-certificate.timeout", new String[] {"10S", "2S"}),
          Map.entry("qits.workload-certificate.retry", new String[] {"30S", "1S"}),
          Map.entry("qits.workload-certificate.retry-max", new String[] {"10M", "1M"}));

  private static final Map<String, String> ENVIRONMENT = Map.of("QITS_DOMAIN", "example.test");

  private enum Build {
    JVM(250, "PropertiesConfigSource[source=application.properties]"),
    NATIVE(0, "Runtime Values");

    final int ordinal;
    final String name;

    Build(int ordinal, String name) {
      this.ordinal = ordinal;
      this.name = name;
    }
  }

  private static SmallRyeConfig resolve(
      Build build, Map<String, String> file, Map<String, String> environment) {
    return new SmallRyeConfigBuilder()
        .addDefaultInterceptors()
        .addDiscoveredConverters()
        .withSources(new PropertiesConfigSource(file, build.name, build.ordinal))
        .withSources(new EnvConfigSource(environment, 300))
        .withSources(new TrustDefaults())
        .build();
  }

  @Test
  void everyKeyTheLibraryDefaultsIsCovered() {
    assertEquals(TrustDefaults.DEFAULTS.keySet(), KEYS.keySet());
  }

  @Test
  void withNothingSetTheLibraryDefaultAppliesInBothBuilds() {
    for (Build build : Build.values()) {
      SmallRyeConfig config = resolve(build, Map.of(), ENVIRONMENT);
      KEYS.forEach(
          (key, values) -> {
            ConfigValue value = config.getConfigValue(key);
            assertEquals(values[0], value.getValue(), build + " " + key);
            assertTrue(value.getSourceName().contains(TrustDefaults.NAME), build + " " + key);
          });
      TrustSettings trust = TrustSettings.from(config);
      assertTrue(trust.enabled(), build.name());
      assertEquals(Duration.ofMinutes(10), trust.poll(), build.name());
      WorkloadSettings workload = WorkloadSettings.from(config);
      assertEquals(false, workload.enabled(), build.name());
      assertEquals(
          URI.create("https://certificates.qits.example.test/certificates/api/workload-certificates"),
          workload.url().orElseThrow(),
          build.name());
    }
  }

  @Test
  void aLineInApplicationPropertiesWinsInBothBuilds() {
    for (Build build : Build.values()) {
      Map<String, String> file = new HashMap<>();
      KEYS.forEach((key, values) -> file.put(key, values[1]));
      SmallRyeConfig config = resolve(build, file, ENVIRONMENT);
      KEYS.forEach(
          (key, values) -> {
            ConfigValue value = config.getConfigValue(key);
            assertEquals(values[1], value.getValue(), build + " " + key);
            assertTrue(value.getSourceName().contains(build.name), build + " " + key);
          });
      WorkloadSettings workload = WorkloadSettings.from(config);
      assertTrue(workload.enabled(), build.name());
      assertEquals(Duration.ofMinutes(1), workload.retryMax(), build.name());
      assertEquals("peers", TrustSettings.from(config).client(), build.name());
    }
  }

  @Test
  void anEnvironmentVariableWinsInBothBuilds() {
    Map<String, String> environment = new HashMap<>(ENVIRONMENT);
    environment.put("QITS_WORKLOAD_CERTIFICATE_ENABLED", "true");
    environment.put("QITS_TRUST_POLL", "2m");
    for (Build build : Build.values()) {
      SmallRyeConfig config = resolve(build, Map.of("qits.trust.poll", "1m"), environment);
      assertEquals("true", config.getRawValue("qits.workload-certificate.enabled"), build.name());
      assertEquals("2m", config.getRawValue("qits.trust.poll"), build.name());
    }
  }

  @Test
  void quarkusFindsTheSourceAsAFactory() {
    assertTrue(
        StreamSupport.stream(
                ServiceLoader.load(ConfigSourceFactory.class).spliterator(),
                false)
            .anyMatch(TrustDefaults.class::isInstance));
  }

  @Test
  void theReleasedOrdinalLostToTheNativeFile() {
    // 2026.1208.172458 and before: META-INF/microprofile-config.properties at 100. On the JVM the
    // file (250) won; in the native image the library beat the file (0).
    Map<String, String> file = Map.of("qits.workload-certificate.enabled", "true");
    for (Build build : Build.values()) {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .withSources(new PropertiesConfigSource(file, build.name, build.ordinal))
              .withSources(new PropertiesConfigSource(TrustDefaults.DEFAULTS, "released", 100))
              .build();
      assertEquals(
          build == Build.JVM ? "true" : "false",
          config.getRawValue("qits.workload-certificate.enabled"),
          build.name());
    }
    assertTrue(TrustDefaults.ORDINAL < Build.NATIVE.ordinal);
  }
}
