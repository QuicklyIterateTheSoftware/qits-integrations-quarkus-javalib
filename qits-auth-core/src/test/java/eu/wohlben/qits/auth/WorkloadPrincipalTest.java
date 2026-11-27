package eu.wohlben.qits.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;

/**
 * The workload principal grammar (qits-2755). The claim cases are qits-egress's {@code
 * PrincipalTest}, moved here with the mapping; the certificate fixtures under {@code
 * /workload/} were made with openssl and are self-signed, since chain checks are the TLS layer's.
 */
class WorkloadPrincipalTest {

  private static Map<String, Object> claims(String sub, String... groups) {
    Map<String, Object> claims = new HashMap<>();
    if (sub != null) {
      claims.put("sub", sub);
    }
    claims.put("groups", List.of((Object[]) groups));
    return claims;
  }

  private static Map<String, Object> with(Map<String, Object> claims, String name, Object value) {
    claims.put(name, value);
    return claims;
  }

  private static WorkloadPrincipal of(Map<String, Object> claims) {
    return WorkloadPrincipal.fromClaims(claims, "dev");
  }

  // --- claims: the egress cases, unchanged ------------------------------------------------------

  @Test
  void aServiceClientIsItsApplication() {
    WorkloadPrincipal principal = of(claims("dev-qits-edge", "clients/dev-qits-edge", "qits:system"));
    assertEquals("application:qits-edge", principal.toString());
    assertEquals("qits-edge", principal.application());
  }

  @Test
  void eachHalfOfTheClientRuleIsNeeded() {
    assertEquals("subject:dev-qits-edge", of(claims("dev-qits-edge", "qits:system")).toString());
    assertEquals(
        "subject:dev-qits-edge", of(claims("dev-qits-edge", "clients/dev-qits-edge")).toString());
    assertEquals(
        "subject:prod-qits-edge",
        of(claims("prod-qits-edge", "clients/prod-qits-edge", "qits:system")).toString());
    assertEquals("subject:dev-", of(claims("dev-", "clients/dev-", "qits:system")).toString());
  }

  @Test
  void aSingleGroupStringCounts() {
    Map<String, Object> claims = claims("dev-qits-edge");
    claims.put("groups", "qits:system");
    assertEquals("subject:dev-qits-edge", of(claims).toString());
  }

  @Test
  void otherwiseAgentThenProjectThenSubject() {
    Map<String, Object> agent =
        with(with(claims("tok-x", "qits:agent"), "agent", "developer"), "project", "qits");
    assertEquals("agent:developer", of(agent).toString());
    assertNull(of(agent).application());
    assertEquals("project:qits", of(with(claims("tok-y"), "project", "qits")).toString());
    assertEquals("subject:person", of(claims("person")).toString());
    assertEquals("subject:-", of(new HashMap<>()).toString());
  }

  @Test
  void anAgentKeepsItsProject() {
    Map<String, Object> agent =
        with(with(claims("tok-x", "qits:agent"), "agent", "developer"), "project", "qits");
    WorkloadPrincipal principal = of(agent);
    assertEquals("agent:developer", principal.toString(), "the audit line still names the agent");
    assertEquals("qits", principal.project());
    assertNull(of(with(claims("tok-x"), "agent", "developer")).project());
    assertEquals("qits", of(with(claims("tok-y"), "project", "qits")).project());
    assertEquals("qits", new WorkloadPrincipal("project", "qits").project());
  }

  @Test
  void anApplicationAndASubjectHaveNoProject() {
    assertNull(
        of(with(claims("dev-qits-edge", "clients/dev-qits-edge", "qits:system"), "project", "qits"))
            .project());
    assertNull(of(claims("person")).project());
  }

  @Test
  void aValidatedTokenMapsLikeItsClaims() {
    Map<String, Object> claims = claims("dev-qits-edge", "clients/dev-qits-edge", "qits:system");
    JsonWebToken token = new FakeJwt(claims);
    assertEquals("application:qits-edge", WorkloadPrincipal.fromToken(token, "dev").toString());
    assertNull(WorkloadPrincipal.issuanceRefusal(token, "dev"));
  }

  // --- who may have a certificate ---------------------------------------------------------------

  @Test
  void workloadsMayHaveACertificate() {
    assertNull(
        WorkloadPrincipal.issuanceRefusal(
            claims("dev-qits-edge", "clients/dev-qits-edge", "qits:system"), "dev"));
    assertNull(
        WorkloadPrincipal.issuanceRefusal(
            with(with(claims("tok-x"), "agent", "a1"), "project", "p1"), "dev"));
    assertNull(WorkloadPrincipal.issuanceRefusal(with(claims("tok-y"), "project", "p1"), "dev"));
  }

  @Test
  void anExchangedTokenIsRefused() {
    Map<String, Object> exchanged =
        with(
            claims("dev-qits-edge", "clients/dev-qits-edge", "qits:system"),
            "act",
            Map.of("sub", "dev-qits-egress"));
    assertEquals("an exchanged token", WorkloadPrincipal.issuanceRefusal(exchanged, "dev"));
  }

  @Test
  void aPersonsTokenIsRefused() {
    Map<String, Object> person =
        with(with(claims("6b0c…", "qits:admin"), "credential_type", "cli"), "project", "p1");
    assertEquals("a person's token", WorkloadPrincipal.issuanceRefusal(person, "dev"));
  }

  @Test
  void aSubjectIsRefused() {
    assertEquals(
        "no workload principal", WorkloadPrincipal.issuanceRefusal(claims("someone"), "dev"));
  }

  @Test
  void aNameThatCouldReadTwoWaysIsRefused() {
    // A foreign environment's service client carries project=*.
    Map<String, Object> foreign =
        with(claims("prod-qits-edge", "clients/prod-qits-edge", "qits:system"), "project", "*");
    assertEquals("project:*", of(foreign).toString());
    assertEquals(
        "a name unfit for a certificate", WorkloadPrincipal.issuanceRefusal(foreign, "dev"));
    assertEquals(
        "a name unfit for a certificate",
        WorkloadPrincipal.issuanceRefusal(
            with(with(claims("tok-x"), "agent", "a:b"), "project", "p1"), "dev"));
    assertEquals(
        "a name unfit for a certificate",
        WorkloadPrincipal.issuanceRefusal(
            with(with(claims("tok-x"), "agent", "a1"), "project", "p 1"), "dev"));
  }

  @Test
  void theUrisNameThePrincipalAndAnAgentsProject() {
    assertEquals(
        List.of("urn:qits:principal:application:qits-edge"),
        new WorkloadPrincipal("application", "qits-edge").uris());
    assertEquals(
        List.of("urn:qits:principal:agent:a1", "urn:qits:project:p1"),
        new WorkloadPrincipal("agent", "a1", "p1").uris());
    assertEquals(
        List.of("urn:qits:principal:project:p1"), new WorkloadPrincipal("project", "p1").uris());
  }

  // --- from a certificate -----------------------------------------------------------------------

  @Test
  void anAgentCertificateNamesTheAgentAndItsProject() {
    WorkloadPrincipal principal = WorkloadPrincipal.fromCertificate(certificate("agent"));
    assertEquals(
        new WorkloadPrincipal(
            "agent", "6fe232fc-0000-4000-8000-000000000001", "8273c743-e0bb-4d93-90d4-391aa10d9151"),
        principal);
  }

  @Test
  void anApplicationCertificateMayAlsoServeTls() {
    assertEquals(
        new WorkloadPrincipal("application", "qits-edge"),
        WorkloadPrincipal.fromCertificate(certificate("application")));
  }

  @Test
  void aProjectCertificateIsItsProject() {
    WorkloadPrincipal principal = WorkloadPrincipal.fromCertificate(certificate("project"));
    assertEquals("project:8273c743-e0bb-4d93-90d4-391aa10d9151", principal.toString());
    assertEquals("8273c743-e0bb-4d93-90d4-391aa10d9151", principal.project());
  }

  @Test
  void aCertificateWithoutClientAuthYieldsNoPrincipal() {
    assertNull(WorkloadPrincipal.fromCertificate(certificate("interception-leaf")));
    assertNull(WorkloadPrincipal.fromCertificate(certificate("server-auth-with-principal")));
    assertNull(WorkloadPrincipal.fromCertificate(certificate("no-eku")));
  }

  @Test
  void twoPrincipalUrisYieldNoPrincipal() {
    assertNull(WorkloadPrincipal.fromCertificate(certificate("two-principals")));
    assertNull(WorkloadPrincipal.fromCertificate(certificate("two-projects")));
  }

  @Test
  void theCnNeverDecides() {
    assertNull(WorkloadPrincipal.fromCertificate(certificate("cn-only")));
  }

  @Test
  void anUnknownKindOrAnUnfitNameYieldsNoPrincipal() {
    assertNull(WorkloadPrincipal.fromCertificate(certificate("subject-kind")));
    assertNull(WorkloadPrincipal.fromCertificate(certificate("unfit-name")));
    assertNull(WorkloadPrincipal.fromCertificate(null));
  }

  @Test
  void aPrincipalSurvivesTheRoundTripThroughItsUris() {
    // What the issuer writes is what the acceptor reads: the fixtures carry exactly uris().
    for (String fixture : List.of("agent", "application", "project")) {
      WorkloadPrincipal read = WorkloadPrincipal.fromCertificate(certificate(fixture));
      List<String> written = uriSans(certificate(fixture));
      assertEquals(written, read.uris(), fixture);
    }
  }

  private static List<String> uriSans(X509Certificate certificate) {
    try {
      return certificate.getSubjectAlternativeNames().stream()
          .filter(san -> Integer.valueOf(6).equals(san.get(0)))
          .map(san -> (String) san.get(1))
          .toList();
    } catch (CertificateException e) {
      throw new IllegalStateException(e);
    }
  }

  private static X509Certificate certificate(String name) {
    try (InputStream in =
        WorkloadPrincipalTest.class.getResourceAsStream("/workload/" + name + ".pem")) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + name);
      }
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (CertificateException e) {
      throw new IllegalStateException(e);
    }
  }

  private record FakeJwt(Map<String, Object> claims) implements JsonWebToken {

    @Override
    public String getName() {
      return (String) claims.get("sub");
    }

    @Override
    public Set<String> getClaimNames() {
      return claims.keySet();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getClaim(String claimName) {
      return (T) claims.get(claimName);
    }
  }
}
