package eu.wohlben.qits.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.servicemock.MockService;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.RedirectConfig;
import io.restassured.config.RestAssuredConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The gate, the normaliser, the realm, the session gate and CORS in a running service, against the
 * mock idp. There is no bypass: every accepted request carries a credential idp vouched for.
 */
@QuarkusTest
@TestProfile(GateProfile.class)
class GateTest {

  private static final String HOST = GateProfile.HOST;

  private static final String LANDING = "https://landing.qits." + GateProfile.DOMAIN;

  /** The owning handle, injected by {@link MockIdpResource}. */
  MockIdp idp;

  @BeforeEach
  void forgetIdpTraffic() {
    idp.reset();
  }

  private String platformJwt(String... groups) {
    return idp.token().audience("qits-platform").groups(groups).mint();
  }

  private long calls(String path) {
    return idp.recordedRequests().stream().filter(r -> r.path().equals(path)).count();
  }

  private MockService.RecordedRequest lastCall(String path) {
    List<MockService.RecordedRequest> matching =
        idp.recordedRequests().stream().filter(r -> r.path().equals(path)).toList();
    return matching.get(matching.size() - 1);
  }

  /** RestAssured's header matcher reads the last value; the Bearer challenge is the first. */
  private static void assertFirstChallenge(
      io.restassured.response.ValidatableResponse response, String part) {
    String first = response.extract().headers().getValues("WWW-Authenticate").get(0);
    org.junit.jupiter.api.Assertions.assertTrue(first.contains(part), first);
  }

  private static RestAssuredConfig noRedirects() {
    return RestAssuredConfig.config().redirect(RedirectConfig.redirectConfig().followRedirects(false));
  }

  // --- default deny and the challenges -----------------------------------------------------------

  @Test
  void anAnonymousRequestMeetsTheRealmChallengesTheEdgeSent() {
    List<String> challenges =
        given()
            .header("Host", HOST)
            .get("/api/echo")
            .then()
            .statusCode(401)
            .header("Content-Type", containsString("application/json"))
            .body("errors[0].code", equalTo("UNAUTHORIZED"))
            .extract()
            .headers()
            .getValues("WWW-Authenticate");
    assertEquals(
        List.of(
            "Bearer realm=\"https://" + HOST + "/token\",service=\"" + HOST + "\"",
            "Basic realm=\"" + HOST + "\""),
        challenges,
        "Bearer first for docker, then Basic for maven");
  }

  /** qits-3523, qits-5005: a request that names a public host is never told to log in there. */
  @Test
  void theChallengeNeverNamesThePublicHost() {
    for (String host : List.of("public.qits.", "public.", "acme.public.")) {
      List<String> challenges =
          given()
              .header("Host", host + GateProfile.DOMAIN)
              .get("/api/echo")
              .then()
              .statusCode(401)
              .extract()
              .headers()
              .getValues("WWW-Authenticate");
      assertEquals(List.of("Bearer realm=\"qits\"", "Basic realm=\"qits\""), challenges, host);
    }
  }

  @Test
  void anAnonymousPathAndHealthNeedNoCredential() {
    given().get("/public/ping").then().statusCode(200).body(equalTo("pong"));
    // No health extension in the suite: 404 means the gate let it through.
    given().get("/q/health/ready").then().statusCode(404);
    given().get("/q/metrics").then().statusCode(401);
  }

  @Test
  void junkInAuthorizationIsNeverAWayPastTheGate() {
    assertFirstChallenge(given()
        .header("Host", HOST)
        .header("Authorization", "Bearer junk")
        .get("/public/ping")
        .then()
        .statusCode(401), "error=\"invalid_token\"");
  }

  // --- every credential form ----------------------------------------------------------------------

  @Test
  void aBearerJwtPassesUnchanged() {
    String jwt = platformJwt("qits:agent");
    given()
        .header("Authorization", "Bearer " + jwt)
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("authorization", equalTo("Bearer " + jwt));
  }

  @Test
  void aBearerJwtThatFailsAnyCheckIsRefused() {
    for (String jwt :
        List.of(
            idp.token().audience("dev-qits-ci").mint(),
            idp.token().audience("qits-platform").signedByUnknownKey().mint(),
            idp.token().audience("qits-platform").kid("no-such-kid").mint(),
            idp.token().audience("qits-platform").ttl(Duration.ofMinutes(-5)).mint())) {
      assertFirstChallenge(given()
          .header("Host", HOST)
          .header("Authorization", "Bearer " + jwt)
          .get("/api/echo")
          .then()
          .statusCode(401), "error=\"invalid_token\"");
    }
  }

  @Test
  void aClientIdAndSecretIsSpentAtIdpOnceAndArrivesAsTheMintedJwt() {
    String minted = platformJwt("qits:system");
    idp.service().stub("POST", "/idp/token", Map.of("access_token", minted, "expires_in", 300));
    String basic = "Basic " + CredentialRulesTest.encode("maven-client:secret-one");

    given().header("Authorization", basic).get("/api/echo").then().statusCode(200)
        .body("authorization", equalTo("Bearer " + minted));
    given().header("Authorization", basic).get("/api/echo").then().statusCode(200)
        .body("authorization", equalTo("Bearer " + minted));

    assertEquals(1, calls("/idp/token"), "the second request is answered from the cache");
    assertEquals(basic, lastCall("/idp/token").headers().get("Authorization"), "relayed verbatim");
  }

  @Test
  void aRefusedClientSecretIsAskedAboutAgainEveryTime() {
    idp.service().stub("POST", "/idp/token", 401, Map.of("error", "invalid_client"));
    String basic = "Basic " + CredentialRulesTest.encode("maven-client:rotated-secret");
    given().header("Authorization", basic).get("/api/echo").then().statusCode(401);
    given().header("Authorization", basic).get("/api/echo").then().statusCode(401);
    assertEquals(2, calls("/idp/token"), "a refusal is never cached");
  }

  @Test
  void aMintedTokenForAnotherAudienceOpensNothing() {
    idp.service()
        .stub("POST", "/idp/token", Map.of("access_token", idp.token().audience("dev-qits-ci").mint()));
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("ci-client:secret"))
        .get("/api/echo")
        .then()
        .statusCode(401);
  }

  @Test
  void anOpaqueTokenAsBearerOrAsBasicPasswordArrivesAsItsJwt() {
    String jwt = platformJwt("qits:agent");
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));

    given().header("Authorization", "Bearer qits_tok_bearer-form").get("/api/echo").then()
        .statusCode(200).body("authorization", equalTo("Bearer " + jwt));
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("token:qits_tok_basic-form"))
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("authorization", equalTo("Bearer " + jwt));

    assertEquals(
        "Basic " + CredentialRulesTest.encode("dev-qits-sample:sample-secret"),
        lastCall("/idp/api/tokens/introspect").headers().get("Authorization"),
        "introspection is asked with the service's own client");
  }

  @Test
  void idpsNoAboutATokenIsBelievedForTheCacheWindow() {
    idp.service().stub("POST", "/idp/api/tokens/introspect", 404, Map.of("error", "not_found"));
    given().header("Authorization", "Bearer qits_tok_revoked").get("/api/echo").then().statusCode(401);
    given().header("Authorization", "Bearer qits_tok_revoked").get("/api/echo").then().statusCode(401);
    assertEquals(1, calls("/idp/api/tokens/introspect"));
  }

  @Test
  void gitsOauth2PairIsCheckedOfflineAndArrivesAsBearer() {
    String jwt = platformJwt("qits:agent");
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("oauth2:" + jwt))
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("authorization", equalTo("Bearer " + jwt));
    assertEquals(0, calls("/idp/token"), "never spent as a client secret");
  }

  @Test
  void aWriteWaitingOnIdpKeepsItsBody() {
    idp.service().stub("POST", "/idp/token", Map.of("access_token", platformJwt()));
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("npm-client:body-secret"))
        .contentType("text/plain")
        .body("the whole body")
        .post("/api/echo")
        .then()
        .statusCode(200)
        .body("body", equalTo("the whole body"));
  }

  // --- the reserved namespace ---------------------------------------------------------------------

  @Test
  void anOrdinaryCallerLosesEveryReservedHeader() {
    given()
        .header("Authorization", "Bearer " + platformJwt("qits:agent"))
        .header("X-Qits-User", "root")
        .header("X-Qits-Causation-Id", "forged")
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("x-qits-user", equalTo("-"))
        .body("x-qits-causation-id", equalTo("-"));
  }

  @Test
  void aServiceBearerKeepsItsOwnAttribution() {
    given()
        .header("Authorization", "Bearer " + platformJwt("qits:system"))
        .header("X-Qits-User", "root")
        .header("X-Qits-Causation-Id", "c-7")
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("x-qits-user", equalTo("-"))
        .body("x-qits-causation-id", equalTo("c-7"));
  }

  @Test
  void aSystemJwtBehindAClientSecretIsNotAServiceStatement() {
    idp.service().stub("POST", "/idp/token", Map.of("access_token", platformJwt("qits:system")));
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("agent-client:agent-secret"))
        .header("X-Qits-Causation-Id", "c-8")
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("x-qits-causation-id", equalTo("-"));
  }

  @Test
  void aPageIsNamedAsTheCallerAndProxyHeadersAreNotBelieved() {
    given()
        .header("Authorization", "Bearer " + platformJwt())
        .header("Origin", LANDING)
        .header("X-Forwarded-Host", "evil.example")
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("x-qits-caller", equalTo(LANDING));
    assertFirstChallenge(given()
        .header("Host", HOST)
        .header("X-Forwarded-Host", "evil.example")
        .header("X-Forwarded-Proto", "http")
        .get("/api/echo")
        .then()
        .statusCode(401), "realm=\"https://" + HOST + "/token\"");
  }

  // --- CORS ---------------------------------------------------------------------------------------

  @Test
  void aPreflightFromAPageUnderTheDomainIsAnsweredBeforeTheGate() {
    given()
        .header("Origin", LANDING)
        .header("Access-Control-Request-Method", "PUT")
        .header("Access-Control-Request-Headers", "authorization, content-type")
        .options("/api/echo")
        .then()
        .statusCode(204)
        .header("Access-Control-Allow-Origin", LANDING)
        .header("Access-Control-Allow-Credentials", "true")
        .header("Access-Control-Allow-Methods", "PUT")
        .header("Access-Control-Allow-Headers", "authorization, content-type")
        .header("Access-Control-Max-Age", "600");
    assertEquals(0, idp.recordedRequests().size(), "no credential, no idp");
  }

  @Test
  void aLoopbackPreflightIsAnsweredWithoutCredentials() {
    given()
        .header("Origin", "http://localhost:4200")
        .header("Access-Control-Request-Method", "GET")
        .options("/api/echo")
        .then()
        .statusCode(204)
        .header("Access-Control-Allow-Origin", "http://localhost:4200")
        .header("Access-Control-Allow-Credentials", nullValue());
  }

  @Test
  void aForeignOriginGetsNoCorsAndMeetsTheGate() {
    given()
        .header("Origin", "https://evil.example")
        .header("Access-Control-Request-Method", "GET")
        .options("/api/echo")
        .then()
        .statusCode(401)
        .header("Access-Control-Allow-Origin", nullValue())
        .header("Vary", containsString("Origin"));
  }

  /** qits-3523: qits-public's pages and a null origin are foreign, with or without credentials. */
  @Test
  void thePublicHostAndANullOriginGetNoCors() {
    for (String origin : List.of(
            "https://public.qits." + GateProfile.DOMAIN,
            "https://public." + GateProfile.DOMAIN,
            "https://acme.public." + GateProfile.DOMAIN,
            "null")) {
      given()
          .header("Origin", origin)
          .header("Authorization", "Bearer " + platformJwt())
          .get("/api/echo")
          .then()
          .statusCode(200)
          .header("Access-Control-Allow-Origin", nullValue())
          .header("Access-Control-Allow-Credentials", nullValue());
    }
  }

  @Test
  void anAdmittedCallGetsTheExposedHeaders() {
    given()
        .header("Origin", LANDING)
        .header("Authorization", "Bearer " + platformJwt())
        .get("/api/echo")
        .then()
        .statusCode(200)
        .header("Access-Control-Allow-Origin", LANDING)
        .header("Access-Control-Expose-Headers", Cors.EXPOSED)
        .header("Vary", containsString("Origin"));
  }

  // --- the docker realm ---------------------------------------------------------------------------

  @Test
  void theRealmAsksForBasicAlone() {
    given()
        .header("Host", HOST)
        .get("/token")
        .then()
        .statusCode(401)
        .header("WWW-Authenticate", equalTo("Basic realm=\"" + HOST + "\""))
        .body("errors[0].code", equalTo("UNAUTHORIZED"));
  }

  @Test
  void theRealmBrokersAClientCredentialsGrantDockerShaped() {
    String minted = platformJwt("qits:agent");
    idp.service().stub("POST", "/idp/token", Map.of("access_token", minted, "expires_in", 300));
    for (String method : List.of("GET", "POST")) {
      given()
          .header("Authorization", "Basic " + CredentialRulesTest.encode("docker-client:secret"))
          .queryParam("service", HOST)
          .queryParam("scope", "repository:library/alpine:pull")
          .request(method, "/token")
          .then()
          .statusCode(200)
          .header("Cache-Control", "no-store")
          .body("token", equalTo(minted))
          .body("access_token", equalTo(minted))
          .body("expires_in", equalTo(300))
          .body("issued_at", notNullValue());
    }
  }

  @Test
  void theRealmRelaysARefusalWithoutAChallenge() {
    idp.service().stub("POST", "/idp/token", 401, Map.of("error", "invalid_client"));
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("docker-client:wrong"))
        .get("/token")
        .then()
        .statusCode(401)
        .header("WWW-Authenticate", nullValue())
        .body("errors[0].code", equalTo("UNAUTHORIZED"));
  }

  @Test
  void theRealmHandsAnOpaqueTokenTheJwtItStandsFor() {
    String jwt = platformJwt("qits:agent");
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("token:qits_tok_realm"))
        .get("/token")
        .then()
        .statusCode(200)
        .body("token", equalTo(jwt));
    assertEquals(0, calls("/idp/token"));
  }

  @Test
  void theRealmHandsAnOauth2JwtBackOnlyWhenItHolds() {
    String jwt = platformJwt("qits:agent");
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("oauth2:" + jwt))
        .get("/token")
        .then()
        .statusCode(200)
        .body("token", equalTo(jwt));
    given()
        .header(
            "Authorization",
            "Basic " + CredentialRulesTest.encode("oauth2:" + idp.token().audience("dev-qits-ci").mint()))
        .get("/token")
        .then()
        .statusCode(401)
        .body("errors[0].message", equalTo(Credentials.JWT_REFUSED));
  }

  // --- the session gate ---------------------------------------------------------------------------

  @Test
  void aNavigationWithoutASessionIsSentToTheLoginPage() {
    given()
        .config(noRedirects())
        .header("Host", "docs.qits." + GateProfile.DOMAIN)
        .header("Sec-Fetch-Mode", "navigate")
        .header("Accept", "text/html")
        .get("/pages/home?tab=1")
        .then()
        .statusCode(302)
        .header("Cache-Control", "no-store")
        .header(
            "Location",
            "https://idp.qits.example.test/idp/login?return_host=docs.qits.example.test&return_path=%2Fpages%2Fhome%3Ftab%3D1");
  }

  @Test
  void aBrowserFetchWithoutASessionGets401NamingTheLoginPageAndNoChallenge() {
    given()
        .header("Sec-Fetch-Mode", "cors")
        .get("/api/echo")
        .then()
        .statusCode(401)
        .header("WWW-Authenticate", nullValue())
        .body("login", containsString("/idp/login?return_host="));
  }

  @Test
  void aMachineClientWithoutACredentialStillGetsTheChallenge() {
    assertFirstChallenge(given().header("Host", HOST).get("/pages/home").then().statusCode(401), "Bearer realm=");
  }

  @Test
  void aLiveSessionOpensAPageAndIsAskedAboutOnce() {
    idp.service()
        .stub(
            "POST",
            "/idp/api/sessions/introspect",
            Map.of("userId", "u-1", "username", "operator", "expiresAt", Instant.now().plusSeconds(3600).toString()));
    for (int i = 0; i < 2; i++) {
      given()
          .header("Cookie", "theme=dark; qits-session=live-cookie")
          .header("X-Qits-User", "root")
          .get("/pages/home")
          .then()
          .statusCode(200)
          .body(containsString("home"));
    }
    assertEquals(1, calls("/idp/api/sessions/introspect"));
    assertEquals(
        "Basic " + CredentialRulesTest.encode("dev-qits-sample:sample-secret"),
        lastCall("/idp/api/sessions/introspect").headers().get("Authorization"));
  }

  /** qits-5005, as in the Go library: a public host may forward a cookie it saw. */
  @Test
  void aSessionThatCameByAPublicHostOpensNothing() {
    for (Map<String, String> way :
        List.of(
            Map.of("Host", "acme.public." + GateProfile.DOMAIN + ":8443"),
            Map.of("Host", "public.qits." + GateProfile.DOMAIN),
            Map.of("X-Forwarded-Host", HOST + ", Public." + GateProfile.DOMAIN))) {
      given()
          .headers(way)
          .header("Cookie", "qits-session=forwarded-cookie")
          .get("/pages/home")
          .then()
          .statusCode(401);
    }
    assertEquals(0, calls("/idp/api/sessions/introspect"));
  }

  @Test
  void aSessionWritesNoIdentityAndOpensNoApi() {
    idp.service()
        .stub("POST", "/idp/api/sessions/introspect", Map.of("userId", "u-1", "username", "operator"));
    given()
        .header("Cookie", "qits-session=api-cookie")
        .get("/api/echo")
        .then()
        .statusCode(401);
  }

  @Test
  void aDeadCookieIsRefusedAndNotRemembered() {
    idp.service().stub("POST", "/idp/api/sessions/introspect", 404, Map.of("error", "not_found"));
    for (int i = 0; i < 2; i++) {
      given()
          .config(noRedirects())
          .header("Cookie", "qits-session=dead-cookie")
          .header("Sec-Fetch-Mode", "navigate")
          .get("/pages/home")
          .then()
          .statusCode(302);
    }
    assertEquals(2, calls("/idp/api/sessions/introspect"));
  }

  @Test
  void aCredentialIsJudgedByItselfEvenWhereACookieWouldDo() {
    given()
        .header("Cookie", "qits-session=live-cookie")
        .header("Authorization", "Bearer junk")
        .get("/pages/home")
        .then()
        .statusCode(401)
        .body(not(containsString("home")));
  }

  @Test
  void theChallengeListIsWhatTheMirrorPilotNeeds() {
    // report-gateway.md: "Bearer realm=…/token,service=…, then Basic, with a JSON UNAUTHORIZED body".
    given()
        .header("Host", HOST)
        .get("/v2/")
        .then()
        .statusCode(401)
        .body("errors.code", contains("UNAUTHORIZED"));
  }

  // --- the path and cookie rules (review of the Go twin) ------------------------------------------

  @Test
  void aDotSegmentOrAnEscapedSlashIsRefusedWith400() {
    for (String path : List.of("/public/%2e%2e/api/echo", "/public%2Fping", "/q/health/%2E%2E/metrics")) {
      given().urlEncodingEnabled(false).get(path).then().statusCode(400);
    }
  }

  @Test
  void anAuthenticatedNpmScopedNameWithAnEscapedSlashReachesTheResource() {
    given()
        .urlEncodingEnabled(false)
        .header("Authorization", "Bearer " + platformJwt("qits:agent"))
        .get("/api/packument/@scope%2fname")
        .then()
        .statusCode(200)
        .body(containsString("packument:"))
        .body(containsString("scope"));
  }

  @Test
  void anAnonymousNpmScopedNameUnderAnAnonymousPrefixStillNeedsACredential() {
    given().urlEncodingEnabled(false).get("/public/@a%2fb").then().statusCode(401);
  }

  @Test
  void aCookieWriteFromAPageUnderTheDomainPasses() {
    idp.service()
        .stub("POST", "/idp/api/sessions/introspect", Map.of("userId", "u-1", "username", "operator"));
    given()
        .header("Cookie", "qits-session=write-cookie")
        .header("Origin", LANDING)
        .contentType("text/plain")
        .body("x")
        .post("/pages/home")
        .then()
        .statusCode(405);
  }

  @Test
  void aCookieWriteFromAnotherPageIsRefusedWith403WithoutAskingIdp() {
    for (Map<String, String> page :
        List.of(
            Map.<String, String>of(),
            Map.of("Origin", "https://evil.example"),
            Map.of("Origin", "http://localhost:4200"),
            Map.of("Referer", "https://evil.example/form"),
            Map.of("Origin", "https://public.qits." + GateProfile.DOMAIN),
            Map.of("Origin", "https://acme.public." + GateProfile.DOMAIN),
            Map.of("Referer", "https://acme.public." + GateProfile.DOMAIN + "/form"),
            Map.of("Origin", "null"),
            Map.of("Referer", "https://public.qits." + GateProfile.DOMAIN + "/form"))) {
      given()
          .headers(page)
          .header("Cookie", "qits-session=write-cookie")
          .contentType("text/plain")
          .body("x")
          .post("/pages/home")
          .then()
          .statusCode(403);
    }
    assertEquals(0, calls("/idp/api/sessions/introspect"));
  }

  @Test
  void aCookieWriteNamedByTheReferersOriginPasses() {
    idp.service()
        .stub("POST", "/idp/api/sessions/introspect", Map.of("userId", "u-1", "username", "operator"));
    given()
        .header("Cookie", "qits-session=referer-cookie")
        .header("Referer", LANDING + "/some/page")
        .contentType("text/plain")
        .body("x")
        .post("/pages/home")
        .then()
        .statusCode(405);
  }

  @Test
  void aWriteWithItsOwnCredentialNeedsNoOrigin() {
    given()
        .header("Authorization", "Bearer " + platformJwt())
        .header("Cookie", "qits-session=ignored")
        .contentType("text/plain")
        .body("own credential")
        .post("/api/echo")
        .then()
        .statusCode(200);
  }
}
