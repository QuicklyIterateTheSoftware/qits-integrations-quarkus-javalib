package eu.wohlben.qits.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/** The jar added and nothing set: the service behaves exactly as before. */
@QuarkusTest
class OffByDefaultTest {

  @Test
  void anAnonymousRequestPassesWithItsHeadersUntouched() {
    given()
        .header("X-Qits-User", "root")
        .header("Authorization", "Bearer junk")
        .get("/api/echo")
        .then()
        .statusCode(200)
        .header("Vary", nullValue())
        .body("x-qits-user", equalTo("root"))
        .body("authorization", equalTo("Bearer junk"));
  }

  @Test
  void thereIsNoRealmAndNoCors() {
    given().get("/token").then().statusCode(404);
    given()
        .header("Origin", "https://landing.qits.example.test")
        .header("Access-Control-Request-Method", "GET")
        .options("/api/echo")
        .then()
        .header("Access-Control-Allow-Origin", nullValue());
  }
}
