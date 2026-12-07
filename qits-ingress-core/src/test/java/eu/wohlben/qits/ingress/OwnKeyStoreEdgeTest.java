package eu.wohlben.qits.ingress;

import static io.restassured.RestAssured.given;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

/**
 * The same service behind the edge (no certificate handed over, its own provider off): it starts
 * and answers as before. This is where qits-mirror-service 2026.1207.72920 failed with two
 * providers for {@code qits-wildcard}.
 */
@QuarkusTest
@TestProfile(OwnKeyStoreEdgeTest.OwnBehindTheEdge.class)
class OwnKeyStoreEdgeTest {

  public static class OwnBehindTheEdge implements QuarkusTestProfile {
    @Override
    public String getConfigProfile() {
      return OwnKeyStore.PROFILE;
    }
  }

  @Test
  void theServiceStartsAndAnswersAsBefore() {
    given().get("/api/echo").then().statusCode(200);
  }
}
