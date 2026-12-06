package eu.wohlben.qits.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An idp that cannot be reached is a 503 with {@code Retry-After}, never a 401 (git's credential
 * helper erases a credential on a 401) and never a pass.
 */
@QuarkusTest
@TestProfile(IdpDownProfile.class)
class IdpDownTest {

  @Test
  void everyCredentialIdpMustVouchForIsAnsweredUnavailable() {
    String jwt =
        TestTokens.withRoles("https://idp.qits.example.test", List.of("qits-platform"), List.of());
    for (String authorization :
        List.of(
            "Basic " + CredentialRulesTest.encode("maven-client:secret"),
            "Bearer qits_tok_some-token",
            "Bearer " + jwt)) {
      given()
          .header("Authorization", authorization)
          .get("/api/echo")
          .then()
          .statusCode(503)
          .header("Retry-After", "1")
          .header("WWW-Authenticate", nullValue())
          .body("errors[0].code", equalTo("UNAVAILABLE"));
    }
  }

  @Test
  void withoutTheRealmTheTokenPathIsGatedLikeAnyOther() {
    given()
        .header("Authorization", "Basic " + CredentialRulesTest.encode("docker-client:secret"))
        .get("/token")
        .then()
        .statusCode(503);
  }

  @Test
  void noCredentialNeedsNoIdpToBeRefused() {
    given().get("/api/echo").then().statusCode(401);
  }

  @Test
  void withNothingDeclaredOnlyTheHealthEndpointsAreAnonymous() {
    given().get("/public/ping").then().statusCode(401);
    given().get("/q/health").then().statusCode(404);
    given().get("/q/health/live").then().statusCode(404);
    given().get("/q/healthx").then().statusCode(401);
    given().get("/api/q/health").then().statusCode(401);
  }
}
