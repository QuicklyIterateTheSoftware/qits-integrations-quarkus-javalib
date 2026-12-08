package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * The settings, resolved the way the JVM build and the native image resolve them (as in
 * qits-ingress-core's NativeResolutionTest): the service's application.properties at 250 on the
 * JVM and recorded at ordinal 0 ("Runtime Values") in the native image, the environment at 300.
 * The module ships no defaults file: every default is in code, so there is nothing whose ordinal
 * could beat the service's own line in either build.
 */
class NativeResolutionTest {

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

  static final String FILE = "version: 1\nclaims:\n  - prefix: /onboarding/api/redeem\n";
  static final String VARIANT_FILE = "version: 1\nclaims:\n  - prefix: /canary/api\n";

  static final Function<String, Optional<String>> RESOURCES =
      name ->
          switch (name) {
            case "qits/public.yml" -> Optional.of(FILE);
            case "qits/public.canary.yml" -> Optional.of(VARIANT_FILE);
            default -> Optional.empty();
          };

  /** What the deployer sets in every service. */
  static final Map<String, String> DEPLOYER =
      Map.of("QITS_DOMAIN", "example.test", "QITS_APPLICATION", "qits-onboarding-service");

  private static PublicClaimSettings resolve(
      Build build, Map<String, String> file, Map<String, String> environment) {
    SmallRyeConfig config =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(new PropertiesConfigSource(file, build.name, build.ordinal))
            .withSources(new EnvConfigSource(environment, 300))
            .build();
    return PublicClaimSettings.from(config, RESOURCES);
  }

  @Test
  void theDefaultsComeFromTheDeployersVariablesInBothBuilds() {
    for (Build build : Build.values()) {
      PublicClaimSettings s =
          resolve(build, Map.of("quarkus.application.version", "2026.1208.1"), DEPLOYER);
      assertNull(s.refusal(), build.name());
      assertEquals(List.of("/onboarding/api/redeem"), s.prefixes(), build.name());
      assertEquals("public.qits.example.test", s.host(), build.name());
      assertEquals(443, s.port(), build.name());
      assertNull(s.serverName(), build.name());
      assertEquals("qits/public.yml", s.file(), build.name());
      assertEquals("qits-onboarding-service", s.service(), build.name());
      assertEquals("2026.1208.1", s.version(), build.name());
      assertEquals("127.0.0.1", s.targetHost(), build.name());
      assertTrue(s.targetPort().isEmpty(), build.name());
      assertEquals(Duration.ofSeconds(1), s.releaseGrace(), build.name());
      assertEquals(Duration.ofSeconds(20), s.drainTimeout(), build.name());
    }
  }

  @Test
  void aLineInApplicationPropertiesWinsInBothBuilds() {
    Map<String, String> file = new HashMap<>();
    file.put("qits.public.address", "public.qits.other.test:8443");
    file.put("qits.public.target-port", "9000");
    file.put("qits.public.drain-timeout", "5s");
    for (Build build : Build.values()) {
      PublicClaimSettings s = resolve(build, file, DEPLOYER);
      assertEquals("public.qits.other.test", s.host(), build.name());
      assertEquals(8443, s.port(), build.name());
      assertEquals(Optional.of(9000), s.targetPort(), build.name());
      assertEquals(Duration.ofSeconds(5), s.drainTimeout(), build.name());
    }
  }

  @Test
  void theEnvironmentWinsOverTheFileInBothBuilds() {
    Map<String, String> env = new HashMap<>(DEPLOYER);
    env.put("QITS_PUBLIC_ENABLED", "false");
    for (Build build : Build.values()) {
      PublicClaimSettings s = resolve(build, Map.of("qits.public.enabled", "true"), env);
      assertEquals(List.of(), s.prefixes(), build.name());
      assertEquals("qits.public.enabled is false", s.off(), build.name());
    }
  }

  @Test
  void aVariantClaimsWhatItsOwnFileDeclares() {
    Map<String, String> env = new HashMap<>(DEPLOYER);
    env.put("QITS_VARIANT", "canary");
    for (Build build : Build.values()) {
      PublicClaimSettings s = resolve(build, Map.of(), env);
      assertEquals(List.of("/canary/api"), s.prefixes(), build.name());
      assertEquals("qits/public.canary.yml", s.file(), build.name());
    }
    env.put("QITS_VARIANT", "blue");
    assertEquals("the service ships no qits/public.blue.yml", resolve(Build.NATIVE, Map.of(), env).off());
  }

  @Test
  void missingConfigurationRefusesTheStart() {
    for (Build build : Build.values()) {
      PublicClaimSettings s = resolve(build, Map.of(), Map.of());
      assertEquals(
          "qits/public.yml claims paths, but neither qits.public.address nor QITS_DOMAIN is set",
          s.refusal(), build.name());
      PublicClaimSettings blank = resolve(build, Map.of(), Map.of("QITS_DOMAIN", ""));
      assertTrue(blank.refusal() != null, build.name());
      PublicClaimSettings broken =
          PublicClaimSettings.from(
              new SmallRyeConfigBuilder().withSources(new EnvConfigSource(DEPLOYER, 300)).build(),
              name -> Optional.of("version: 1\nclaims:\n  - prefix: /q\n"));
      assertTrue(broken.refusal().contains("reserved"), broken.refusal());
    }
  }

  @Test
  void durationsReadAsQuarkusSpellsThemInBothBuilds() {
    for (Build build : Build.values()) {
      for (var c : Map.of("500ms", Duration.ofMillis(500), "5s", Duration.ofSeconds(5), "2m",
          Duration.ofMinutes(2), "PT3S", Duration.ofSeconds(3), "7", Duration.ofSeconds(7)).entrySet()) {
        PublicClaimSettings s = resolve(build, Map.of("qits.public.release-grace", c.getKey()), DEPLOYER);
        assertEquals(c.getValue(), s.releaseGrace(), build + " " + c.getKey());
      }
      PublicClaimSettings bad = resolve(build, Map.of("qits.public.drain-timeout", "soon"), DEPLOYER);
      assertEquals("qits.public.drain-timeout 'soon' is not a positive duration such as 5s", bad.refusal());
    }
  }

  @Test
  void withoutAClaimFileNothingIsClaimedAndNothingIsRequired() {
    PublicClaimSettings s =
        PublicClaimSettings.from(
            new SmallRyeConfigBuilder().build(), name -> Optional.empty());
    assertNull(s.refusal());
    assertEquals(List.of(), s.prefixes());
  }
}
