package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonArray;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The normaliser's and the realm's rules without an application, ported from the edge's suite. */
class CredentialRulesTest {

  @Test
  void aBasicCredentialIsJudgedByThePlatformAudienceAlone() {
    assertNull(Credentials.refusalFor(new JsonArray(List.of("qits-platform")), "qits-platform"));
    assertNull(
        Credentials.refusalFor(
            new JsonArray(List.of("somebody-else", "qits-platform")), "qits-platform"));
    assertEquals(
        "the credential is not for qits-platform",
        Credentials.refusalFor(new JsonArray(List.of("dev-qits-artifacts")), "qits-platform"),
        "an application's wire alias is not an audience");
  }

  @Test
  void theRealmChallengePointsBackAtThisSameHostsTokenEndpoint() {
    assertEquals(
        "Bearer realm=\"https://registry.qits.example.com/token\",service=\"registry.qits.example.com\"",
        Credentials.bearerChallenge("https", "registry.qits.example.com", Credentials.NO_CREDENTIAL));
  }

  @Test
  void theBasicChallengeNamesTheSameAuthorityTheBearerOneServes() {
    assertEquals(
        "Basic realm=\"registry.qits.example.com\"",
        Credentials.basicChallenge("registry.qits.example.com"));
  }

  @Test
  void aRejectedTokenSaysSoSoTheClientRefetchesRatherThanGivingUp() {
    assertTrue(
        Credentials.bearerChallenge("https", "registry.qits.example.com", "the token expired")
            .endsWith(",error=\"invalid_token\""));
    assertFalse(
        Credentials.bearerChallenge("https", "registry.qits.example.com", Credentials.NO_CREDENTIAL)
            .contains("error="));
    assertEquals(
        "Bearer realm=\"ci.qits.example.com\"",
        Credentials.plainBearerChallenge("ci.qits.example.com", Credentials.NO_CREDENTIAL));
    assertEquals(
        "Bearer realm=\"ci.qits.example.com\",error=\"invalid_token\"",
        Credentials.plainBearerChallenge("ci.qits.example.com", "the token expired"));
  }

  @Test
  void aHostHeaderCannotWriteItsOwnRealm() {
    assertEquals(
        "evil.example.comrealmhttp:attacker",
        Credentials.safeAuthority("evil.example.com\",realm=\"http://attacker"));
    assertEquals("", Credentials.safeAuthority(null));
    assertEquals("registry.qits.example.com:443", Credentials.safeAuthority("registry.qits.example.com:443"));
  }

  @Test
  void aClientCredentialIsAnIdAndASecretAndNothingLess() {
    assertTrue(Credentials.isClientCredentials(encode("an-id:a-secret")));
    assertFalse(Credentials.isClientCredentials(encode(":")), "no id and no secret is neither");
    assertFalse(Credentials.isClientCredentials(encode("an-id:")), "a client id alone is not one");
    assertFalse(Credentials.isClientCredentials(encode(":a-secret")));
    assertFalse(Credentials.isClientCredentials("!!not-base64"));
    assertFalse(Credentials.isClientCredentials(null));
  }

  @Test
  void gitOauthBasicCarriesAnAccessTokenAsItsPassword() {
    assertEquals(
        "header.payload.signature",
        Credentials.oauth2Token(encode("oauth2:header.payload.signature")));
    assertNull(Credentials.oauth2Token(encode("client:secret")));
    assertNull(Credentials.oauth2Token(encode("oauth2:")));
    assertNull(Credentials.oauth2Token("not-base64"));
  }

  @Test
  void aCachedCredentialIsHeldAsAHashAndNeverAsItself() {
    String credential = encode("a-client:a-secret");
    String fingerprint = Credentials.fingerprint(credential);
    assertEquals(fingerprint, Credentials.fingerprint(credential));
    assertNotEquals(fingerprint, Credentials.fingerprint(encode("a-client:another-secret")));
    assertFalse(fingerprint.contains("a-secret"));
    assertFalse(fingerprint.contains(credential));
  }

  @Test
  void aBeliefOutlivesNeitherTheCeilingNorTheTokenItHolds() {
    long now = 1_000_000L;
    assertEquals(
        now + 60_000,
        Credentials.believeUntil(now, 60_000, Instant.ofEpochMilli(now + 300_000), 60_000),
        "the ceiling binds while the token has life to spare");
    assertEquals(
        now + 240_000,
        Credentials.believeUntil(now, 300_000, Instant.ofEpochMilli(now + 300_000), 60_000),
        "the token's own life, less the margin, binds otherwise");
    assertEquals(
        now,
        Credentials.believeUntil(now, 300_000, Instant.ofEpochMilli(now + 30_000), 60_000),
        "a token inside the margin is spent again rather than handed on dying");
    assertEquals(now, Credentials.believeUntil(now, 300_000, Instant.ofEpochMilli(now - 1), 60_000));
    assertEquals(now, Credentials.believeUntil(now, 300_000, null, 60_000));
  }

  @Test
  void aTokensAnswerOutlivesNeitherTheCeilingNorTheJwtItHolds() {
    long now = 1_000_000L;
    assertEquals(now + 15_000, Credentials.tokenBelieveUntil(now, 15_000, 300, 60_000));
    assertEquals(now + 40_000, Credentials.tokenBelieveUntil(now, 300_000, 100, 60_000));
    assertEquals(now, Credentials.tokenBelieveUntil(now, 15_000, 30, 60_000));
    assertEquals(now, Credentials.tokenBelieveUntil(now, 15_000, -5, 60_000));
  }

  @Test
  void theRemintMarginIsSixtySeconds() {
    assertEquals(60_000, Credentials.TOKEN_MARGIN_MS);
  }

  @Test
  void aTokenIsTheFixedPrefixAndNothingAJwtCouldEverBe() {
    assertTrue(TokenValue.isToken("qits_tok_abc"));
    assertFalse(TokenValue.isToken("qits_tok_"), "the prefix alone is no token");
    assertFalse(TokenValue.isToken(null));
    assertFalse(TokenValue.isToken("eyJhbGciOiJSUzI1NiJ9.e30.c2ln"), "a JWT always begins eyJ");
    assertFalse(TokenValue.isToken("QITS_TOK_abc"), "the prefix is exact");
  }

  @Test
  void aBasicPairCarriesATokenAsItsPasswordWhateverTheUser() {
    assertEquals("qits_tok_abc", TokenValue.fromBasic(encode("oauth2:qits_tok_abc")));
    assertEquals("qits_tok_abc", TokenValue.fromBasic(encode("token:qits_tok_abc")));
    assertEquals("qits_tok_abc", TokenValue.fromBasic(encode(":qits_tok_abc")));
    assertEquals("qits_tok_a:b", TokenValue.fromBasic(encode("u:qits_tok_a:b")));
    assertNull(TokenValue.fromBasic(encode("a-client:a-secret")));
    assertNull(TokenValue.fromBasic(encode("oauth2:header.payload.signature")));
    assertNull(TokenValue.fromBasic(encode("qits_tok_abc")), "no colon, no password");
    assertNull(TokenValue.fromBasic(encode("qits_tok_abc:secret")), "the USER is not looked at");
    assertNull(TokenValue.fromBasic("!!not-base64"));
    assertNull(TokenValue.fromBasic(""));
    assertNull(TokenValue.fromBasic(null));
  }

  @Test
  void onlyAPresentedSystemJwtIsAServiceBearer() {
    String system =
        TestTokens.withRoles("https://idp.qits.example.com", List.of("qits-platform"), List.of("qits:system"));
    String agent =
        TestTokens.withRoles("https://idp.qits.example.com", List.of("qits-platform"), List.of("qits:agent"));
    assertTrue(Credentials.isServiceBearer("Bearer " + system));
    assertTrue(Credentials.isServiceBearer("bearer " + system), "the scheme is case-insensitive");
    assertFalse(Credentials.isServiceBearer("Bearer " + agent));
    assertFalse(Credentials.isServiceBearer("Bearer qits_tok_abc"), "a token never is");
    assertFalse(Credentials.isServiceBearer("Basic " + encode("oauth2:" + system)), "Basic never is");
    assertFalse(Credentials.isServiceBearer("Bearer junk"));
    assertFalse(Credentials.isServiceBearer(null));
  }

  @Test
  void theDockerErrorEnvelopeIsTheDistributionSpecs() {
    assertEquals(
        "{\"errors\":[{\"code\":\"UNAUTHORIZED\",\"message\":\"authentication required\",\"detail\":null}]}",
        Credentials.dockerErrors("UNAUTHORIZED", "authentication required").encode());
  }

  static String encode(String plain) {
    return Base64.getEncoder().encodeToString(plain.getBytes(StandardCharsets.UTF_8));
  }
}
