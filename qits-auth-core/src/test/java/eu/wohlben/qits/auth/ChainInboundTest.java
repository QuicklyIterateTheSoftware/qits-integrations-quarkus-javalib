package eu.wohlben.qits.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import eu.wohlben.qits.http.ChainContext;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

/**
 * The inbound rule through real requests, on both paths — a JAX-RS resource method ({@link
 * ChainServerFilter}) and a plain Vert.x route ({@link ChainRouteRecorder}).
 */
@QuarkusTest
class ChainInboundTest {

  private static final String ORIGIN = ChainRuleTest.ORIGIN;

  @Test
  void aServiceClientsChainIsHonoured() {
    assertEquals(ORIGIN + "|user-uuid", resource(as("service").headers(chainHeaders())));
    assertEquals(
        ORIGIN + "|user-uuid&" + ORIGIN + "|user-uuid", route(as("service").headers(chainHeaders())));
  }

  @Test
  void aPersonsChainHeadersAreIgnored() {
    String[] seen = resource(as("person").headers(chainHeaders())).split("\\|");
    assertNotEquals(ORIGIN, seen[0]);
    assertEquals(seen[0], ChainContext.parseOrigin(seen[0]));
    assertEquals("alice-uuid", seen[1]);

    String[] scoped = route(as("person").headers(chainHeaders())).split("&")[0].split("\\|");
    assertNotEquals(ORIGIN, scoped[0]);
    assertEquals("alice-uuid", scoped[1]);
  }

  @Test
  void anAgentsChainHeadersAreIgnored() {
    String[] seen = resource(as("agent").headers(chainHeaders())).split("\\|");
    assertNotEquals(ORIGIN, seen[0]);
    assertEquals("tok-project-agent-x", seen[1]);
  }

  @Test
  void withoutTheOriginHeaderTheRequestStartsTheChain() {
    String[] seen = resource(as("service")).split("\\|");
    assertEquals(seen[0], ChainContext.parseOrigin(seen[0]));
    assertEquals("null", seen[1]);
  }

  @Test
  void malformedHeadersAreIgnored() {
    String[] seen =
        resource(
                as("service")
                    .header(ChainContext.ORIGIN_HEADER, ORIGIN.toUpperCase())
                    .header(ChainContext.ON_BEHALF_OF_HEADER, "x".repeat(300)))
            .split("\\|");
    assertNotEquals(ORIGIN.toUpperCase(), seen[0]);
    assertEquals(seen[0], ChainContext.parseOrigin(seen[0]));
    assertEquals("null", seen[1]);
  }

  @Test
  void anAnonymousRequestSpeaksForNobody() {
    String[] seen = resource(given().headers(chainHeaders())).split("\\|");
    assertNotEquals(ORIGIN, seen[0]);
    assertEquals("null", seen[1]);
  }

  private static java.util.Map<String, String> chainHeaders() {
    return java.util.Map.of(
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
