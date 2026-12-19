package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ingress.tls.WildcardTls;
import java.lang.annotation.Annotation;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What {@link DirectIngress} adds for each combination of deployer variables and settings. */
class DirectIngressTest {

  private static Map<String, String> handedOver() {
    Map<String, String> values = new HashMap<>();
    values.put("QITS_TLS_CERT_FILE", "/run/secrets/qits-tls.crt");
    values.put("QITS_TLS_KEY_FILE", "/run/secrets/qits-tls.key");
    values.put("QITS_SERVED_HOSTS", "registry.qits.example.test");
    return values;
  }

  private static Map<String, String> added(Map<String, String> values) {
    return DirectIngress.properties(values::get);
  }

  @Test
  void withoutBothVariablesNothingIsAdded() {
    assertTrue(added(Map.of()).isEmpty());
    assertTrue(added(Map.of("QITS_TLS_CERT_FILE", "/a.crt")).isEmpty(), "the key is missing");
    assertTrue(added(Map.of("QITS_TLS_KEY_FILE", "/a.key")).isEmpty(), "the chain is missing");
    assertTrue(added(Map.of("QITS_TLS_CERT_FILE", " ", "QITS_TLS_KEY_FILE", " ")).isEmpty());
    // Other names for the files do not count: the two variables are the only switch.
    assertTrue(
        added(Map.of("qits.ingress.tls.cert-file", "/a.crt", "qits.ingress.tls.key-file", "/a.key"))
            .isEmpty());
  }

  @Test
  void theHandedOverCertificateTurnsOnTlsTheGateCorsAndTheDelay() {
    Map<String, String> added = added(handedOver());
    assertEquals("qits-wildcard", added.get("quarkus.http.tls-configuration-name"));
    assertEquals("443", added.get("quarkus.http.ssl-port"));
    assertEquals("true", added.get("qits.ingress.auth.enabled"));
    assertEquals("true", added.get("qits.ingress.cors.enabled"));
    assertEquals("5s", added.get("qits.ingress.shutdown.delay"));
    assertEquals("registry.qits.example.test", added.get("qits.ingress.hosts"));
    assertFalse(added.containsKey("qits.ingress.docker-realm"), "the realm stays opt-in");
    assertFalse(added.containsKey("qits.ingress.session-paths"), "the session gate stays opt-in");
  }

  @Test
  void theMountFallbackWorksTheSame() {
    Map<String, String> values = new HashMap<>();
    values.put("QITS_TLS_CERT_FILE", "/run/qits/tls/lets-encrypt.crt");
    values.put("QITS_TLS_KEY_FILE", "/run/qits/tls/lets-encrypt.key");
    assertEquals("443", added(values).get("quarkus.http.ssl-port"));
    assertFalse(added(values).containsKey("qits.ingress.hosts"), "no served hosts: no 421 check");
  }

  @Test
  void theSettingKeepsEverythingOff() {
    Map<String, String> values = handedOver();
    values.put("QITS_INGRESS_TLS_ENABLED", "false");
    assertTrue(added(values).isEmpty());
    values.remove("QITS_INGRESS_TLS_ENABLED");
    values.put("qits.ingress.tls.enabled", " FALSE ");
    assertTrue(added(values).isEmpty());
    values.put("qits.ingress.tls.enabled", "true");
    assertFalse(added(values).isEmpty());
  }

  /**
   * One build serves both modes only while no bean of this jar is switched at build time. Such a
   * bean would also be kept by a test profile that is seen at build time, and could then clash with
   * a service's own bean of the same name.
   */
  @Test
  void theKeyStoreBeanHasNoBuildTimeCondition() {
    for (Annotation annotation : WildcardTls.class.getAnnotations()) {
      String name = annotation.annotationType().getName();
      assertFalse(
          name.startsWith("io.quarkus.arc.properties.") || name.startsWith("io.quarkus.arc.profile."),
          name);
    }
  }
}
