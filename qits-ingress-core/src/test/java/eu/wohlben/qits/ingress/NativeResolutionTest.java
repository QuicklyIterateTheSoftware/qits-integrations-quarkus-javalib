package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.smallrye.config.ConfigValue;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.SysPropConfigSource;
import java.util.HashMap;
import java.util.Map;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;

/**
 * Every key {@link DirectIngress} sets, resolved the way the JVM build and the native image resolve
 * it. No Quarkus application is built: the configuration is made from the same sources.
 *
 * <ul>
 *   <li>Defaults: Quarkus' own and the config mappings', at {@code Integer.MIN_VALUE} ({@code
 *       AbstractConfigBuilder.withDefaultValues}).
 *   <li>The service's {@code application.properties}: at 250 on the JVM; in the native image
 *       recorded at build time into "Runtime Values" at ordinal 0 ({@code
 *       AbstractConfigBuilder.withRuntimeValues}). Quarkus records only property files there, never
 *       defaults ({@code BuildTimeConfigurationReader.getConfigForRuntimeRecording}).
 *   <li>The environment at 300, system properties at 400.
 *   <li>{@link DirectIngress} as Quarkus loads it, as a factory.
 * </ul>
 */
class NativeResolutionTest {

  /** What the deployer sets for {@code tls: wildcard}. */
  private static final Map<String, String> DEPLOYER =
      Map.of(
          "QITS_TLS_CERT_FILE", "/run/secrets/qits-tls.crt",
          "QITS_TLS_KEY_FILE", "/run/secrets/qits-tls.key",
          "QITS_SERVED_HOSTS", "svc.qits.example.test");

  /** The defaults these keys have without the library. */
  private static final Map<String, String> DEFAULTS =
      Map.of(
          "quarkus.http.ssl-port", "8443",
          "qits.ingress.auth.enabled", "false",
          "qits.ingress.cors.enabled", "false");

  /** Each key the library sets, its value, and a value a service would set instead. */
  private static final Map<String, String[]> KEYS =
      Map.of(
          "quarkus.http.tls-configuration-name", new String[] {"qits-wildcard", "own-tls"},
          "quarkus.http.ssl-port", new String[] {"443", "8443"},
          "qits.ingress.auth.enabled", new String[] {"true", "false"},
          "qits.ingress.cors.enabled", new String[] {"true", "false"},
          "qits.ingress.shutdown.delay", new String[] {"5s", "10s"},
          "qits.ingress.hosts", new String[] {"svc.qits.example.test", "other.qits.example.test"});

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
      Build build, Map<String, String> file, Map<String, String> environment, ConfigSource... own) {
    return new SmallRyeConfigBuilder()
        .addDefaultInterceptors()
        .withDefaultValues(DEFAULTS)
        .withSources(new PropertiesConfigSource(file, build.name, build.ordinal))
        .withSources(new EnvConfigSource(environment, 300))
        .withSources(own)
        .withSources(new DirectIngress())
        .build();
  }

  @Test
  void withNothingSetTheLibraryBeatsTheDefaultsInBothBuilds() {
    for (Build build : Build.values()) {
      SmallRyeConfig config = resolve(build, Map.of(), DEPLOYER);
      KEYS.forEach(
          (key, values) -> {
            ConfigValue value = config.getConfigValue(key);
            assertEquals(values[0], value.getValue(), build + " " + key);
            assertEquals(true, value.getSourceName().contains(DirectIngress.NAME), build + " " + key);
          });
    }
  }

  @Test
  void aLineInApplicationPropertiesWinsInBothBuilds() {
    for (Build build : Build.values()) {
      Map<String, String> file = new HashMap<>();
      KEYS.forEach((key, values) -> file.put(key, values[1]));
      SmallRyeConfig config = resolve(build, file, DEPLOYER);
      KEYS.forEach(
          (key, values) -> assertEquals(values[1], config.getRawValue(key), build + " " + key));
    }
  }

  @Test
  void anEnvironmentVariableASystemPropertyAndAnOwnSourceWin() {
    Map<String, String> environment = new HashMap<>(DEPLOYER);
    environment.put("QITS_INGRESS_AUTH_ENABLED", "false");
    environment.put("QITS_INGRESS_SHUTDOWN_DELAY", "10s");
    for (Build build : Build.values()) {
      SmallRyeConfig config =
          resolve(
              build,
              Map.of(),
              environment,
              new PropertiesConfigSource(Map.of("qits.ingress.cors.enabled", "false"), "own", 50));
      assertEquals("false", config.getRawValue("qits.ingress.auth.enabled"), build.name());
      assertEquals("10s", config.getRawValue("qits.ingress.shutdown.delay"), build.name());
      assertEquals("false", config.getRawValue("qits.ingress.cors.enabled"), build.name());
    }
    String key = "quarkus.http.ssl-port";
    String before = System.getProperty(key);
    System.setProperty(key, "9443");
    try {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .withDefaultValues(DEFAULTS)
              .withSources(new SysPropConfigSource())
              .withSources(new EnvConfigSource(DEPLOYER, 300))
              .withSources(new DirectIngress())
              .build();
      assertEquals("9443", config.getRawValue(key));
    } finally {
      if (before == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, before);
      }
    }
  }

  @Test
  void theOffSwitchInApplicationPropertiesHoldsInBothBuilds() {
    for (Build build : Build.values()) {
      SmallRyeConfig config = resolve(build, Map.of("qits.ingress.tls.enabled", "false"), DEPLOYER);
      assertEquals("8443", config.getRawValue("quarkus.http.ssl-port"), build.name());
      assertEquals("false", config.getRawValue("qits.ingress.auth.enabled"), build.name());
    }
  }

  @Test
  void theSeparateListenerLeavesTheServersOwnTlsPortInBothBuilds() {
    // qits-certificates: its own key listener on 8443 with its own TLS configuration, and the
    // opt-in in application.properties. The library then sets neither server key; the rest stays.
    Map<String, String> file =
        Map.of(
            DirectIngress.SEPARATE_LISTENER, "true",
            "quarkus.http.ssl-port", "8443",
            "quarkus.http.tls-configuration-name", "own-tls");
    for (Build build : Build.values()) {
      SmallRyeConfig config = resolve(build, file, DEPLOYER);
      assertEquals("8443", config.getRawValue("quarkus.http.ssl-port"), build.name());
      assertEquals(
          "own-tls", config.getRawValue("quarkus.http.tls-configuration-name"), build.name());
      assertEquals(
          false,
          config.getConfigValue("quarkus.http.ssl-port").getSourceName().contains(DirectIngress.NAME),
          build.name());
      assertEquals("true", config.getRawValue(DirectIngress.SEPARATE_LISTENER), build.name());
      assertEquals("true", config.getRawValue("qits.ingress.auth.enabled"), build.name());
      assertEquals("svc.qits.example.test", config.getRawValue("qits.ingress.hosts"), build.name());

      // Opted in with no TLS port of its own: the library still sets none, so the HTTP server
      // keeps Quarkus' default and no TLS configuration, and 443 is the separate listener's alone.
      SmallRyeConfig bare = resolve(build, Map.of(DirectIngress.SEPARATE_LISTENER, "true"), DEPLOYER);
      assertEquals("8443", bare.getRawValue("quarkus.http.ssl-port"), build.name());
      assertEquals(null, bare.getRawValue("quarkus.http.tls-configuration-name"), build.name());
    }
  }

  @Test
  void theSeparateListenerIsOffUnlessTheServiceSaysTrue() {
    for (Build build : Build.values()) {
      for (String value : new String[] {"false", "", "yes"}) {
        SmallRyeConfig config =
            resolve(build, Map.of(DirectIngress.SEPARATE_LISTENER, value), DEPLOYER);
        assertEquals("443", config.getRawValue("quarkus.http.ssl-port"), build + " " + value);
      }
    }
  }

  @Test
  void theReleasedOrdinalLostToTheNativeFile() {
    // 2026.1207.130104 and before: the source at 150. On the JVM the file (250) won; in the native
    // image the source beat the file (0). This is what turned qits-idp's gate on.
    Map<String, String> file = Map.of("qits.ingress.auth.enabled", "false");
    for (Build build : Build.values()) {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .withDefaultValues(DEFAULTS)
              .withSources(new PropertiesConfigSource(file, build.name, build.ordinal))
              .withSources(
                  new PropertiesConfigSource(
                      DirectIngress.properties(DEPLOYER::get), "released", 150))
              .build();
      assertEquals(
          build == Build.JVM ? "false" : "true",
          config.getRawValue("qits.ingress.auth.enabled"),
          build.name());
    }
    assertEquals(true, DirectIngress.ORDINAL < Build.NATIVE.ordinal);
  }
}
