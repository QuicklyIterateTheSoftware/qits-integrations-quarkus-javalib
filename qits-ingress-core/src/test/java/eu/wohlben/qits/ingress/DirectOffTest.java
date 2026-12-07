package eu.wohlben.qits.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * The certificate is handed over, and the setting {@code QITS_INGRESS_TLS_ENABLED=false} keeps all
 * of direct ingress off: plain HTTP only, no gate, no CORS. The docker realm and the session paths
 * are declared, as a service declares them once in its own file, and the service still starts: they
 * act only while the gate is on.
 */
@QuarkusTest
@TestProfile(DirectOffTest.Off.class)
class DirectOffTest {

  public static class Off implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "QITS_INGRESS_TLS_ENABLED", "false",
          "qits.ingress.docker-realm", "true",
          "qits.ingress.session-paths", "/pages/*");
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(new TestResourceEntry(TlsResource.class));
    }
  }

  @Test
  void theServiceBehavesAsWithoutTheLibrary() {
    var config = ConfigProvider.getConfig();
    assertTrue(config.getOptionalValue("quarkus.http.tls-configuration-name", String.class).isEmpty());
    given()
        .header("X-Qits-User", "root")
        .get("/api/echo")
        .then()
        .statusCode(200)
        .body("x-qits-user", equalTo("root"));
    given().get("/token").then().statusCode(404);
    given()
        .header("Origin", "https://landing.qits.example.test")
        .header("Access-Control-Request-Method", "GET")
        .options("/api/echo")
        .then()
        .header("Access-Control-Allow-Origin", nullValue());
  }
}
