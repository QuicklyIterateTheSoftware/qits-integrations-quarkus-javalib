package eu.wohlben.qits.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import eu.wohlben.qits.http.ChainContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The inbound rule under lazy authentication ({@code quarkus.http.auth.proactive=false}), where
 * {@link ChainRouteRecorder} sees a deferred identity. A stray non-JWT bearer must reach the
 * service's own routes instead of ending in Quarkus' 401 (qits-2748), while a JWT-shaped bearer
 * with chain headers is still resolved and its chain honoured.
 */
@QuarkusTest
@TestProfile(ChainInboundLazyTest.Lazy.class)
class ChainInboundLazyTest {

  /** Lazy authentication, as the consuming services run it. */
  public static class Lazy implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("quarkus.http.auth.proactive", "false");
    }
  }

  private static final String ORIGIN = ChainRuleTest.ORIGIN;

  /**
   * JWT-shaped, so {@link ChainRouteRecorder} resolves the deferred identity — on {@code /chain}
   * too, where nothing else would, the resource being unannotated. The test mechanism ignores it.
   */
  private static final String JWT_SHAPED = "Bearer a.b.c";

  @Test
  void aNonJwtBearerReachesThePlainRouteAndSpeaksForNobody() {
    String[] scoped =
        route(given().header("Authorization", "Bearer qits-ci").headers(chainHeaders()))
            .split("&")[0]
            .split("\\|");
    assertNotEquals(ORIGIN, scoped[0]);
    assertEquals("null", scoped[1]);
  }

  @Test
  void aServiceClientsChainIsHonoured() {
    assertEquals(
        ORIGIN + "|user-uuid",
        resource(as("service").header("Authorization", JWT_SHAPED).headers(chainHeaders())));
    assertEquals(
        ORIGIN + "|user-uuid&" + ORIGIN + "|user-uuid",
        route(as("service").header("Authorization", JWT_SHAPED).headers(chainHeaders())));
  }

  @Test
  void aPersonsChainHeadersAreIgnored() {
    String[] seen =
        resource(as("person").header("Authorization", JWT_SHAPED).headers(chainHeaders()))
            .split("\\|");
    assertNotEquals(ORIGIN, seen[0]);
    assertEquals("alice-uuid", seen[1]);

    String[] scoped =
        route(as("person").header("Authorization", JWT_SHAPED).headers(chainHeaders()))
            .split("&")[0]
            .split("\\|");
    assertNotEquals(ORIGIN, scoped[0]);
    assertEquals("alice-uuid", scoped[1]);
  }

  @Test
  void withoutAJwtShapedBearerThePlainRouteStaysAnonymous() {
    String[] scoped = route(as("service").headers(chainHeaders())).split("&")[0].split("\\|");
    assertNotEquals(ORIGIN, scoped[0]);
    assertEquals("null", scoped[1]);
  }

  private static Map<String, String> chainHeaders() {
    return Map.of(
        ChainContext.ORIGIN_HEADER, ORIGIN, ChainContext.ON_BEHALF_OF_HEADER, "user-uuid");
  }

  private static RequestSpecification as(String who) {
    return given().header(TestIdentityMechanism.HEADER, who);
  }

  private static String resource(RequestSpecification request) {
    return request.when().get("/chain").then().statusCode(200).extract().asString();
  }

  private static String route(RequestSpecification request) {
    return request.when().get("/chain-route").then().statusCode(200).extract().asString();
  }
}
