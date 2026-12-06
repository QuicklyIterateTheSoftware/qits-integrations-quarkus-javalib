package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.MultiMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/** CORS rules without an application, ported from the edge. */
class CorsTest {

  @Test
  void aLoopbackOriginIsExactlyLocalhostOrTheLoopbackAddressOverHttp() {
    for (String admitted :
        List.of(
            "http://localhost:4200", "http://localhost", "http://127.0.0.1:4200", "http://localhost:65535")) {
      assertTrue(Cors.isLoopback(admitted), admitted);
    }
    for (String refused :
        List.of(
            "https://localhost:4200",
            "http://localhost.evil.example",
            "http://localhost:4200.evil.example",
            "http://localhost:4200/",
            "http://localhost:",
            "http://localhost:65536",
            "http://localhost:0x10",
            "http://127.0.0.1.evil.example",
            "http://127.0.0.10:4200",
            "http://evil.localhost:4200",
            "http://user@localhost:4200",
            "null")) {
      assertFalse(Cors.isLoopback(refused), refused);
    }
    assertFalse(Cors.isLoopback(null));
  }

  @Test
  void anAdmittedOriginIsEchoedWithCredentialsAndTheServicesOwnHeadersGo() {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    headers.set("Access-Control-Allow-Origin", "*");
    headers.set("Vary", "Accept-Encoding");
    Cors.apply(headers, "https://landing.qits.example.com", true, null);
    assertEquals("https://landing.qits.example.com", headers.get(Cors.ALLOW_ORIGIN));
    assertEquals("true", headers.get(Cors.ALLOW_CREDENTIALS));
    assertEquals(Cors.EXPOSED, headers.get(Cors.EXPOSE_HEADERS));
    assertEquals(List.of("Accept-Encoding", "Origin"), headers.getAll("Vary"));
  }

  @Test
  void aLoopbackOriginGetsNoCredentials() {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    Cors.apply(headers, "http://localhost:4200", false, null);
    assertEquals("http://localhost:4200", headers.get(Cors.ALLOW_ORIGIN));
    assertNull(headers.get(Cors.ALLOW_CREDENTIALS));
  }

  @Test
  void aForeignOriginGetsVaryAndNothingElse() {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    headers.set("Access-Control-Allow-Origin", "https://evil.example");
    Cors.apply(headers, null, false, null);
    assertNull(headers.get(Cors.ALLOW_ORIGIN));
    assertEquals("Origin", headers.get("Vary"));
  }

  @Test
  void aPreflightIsAnsweredWithWhatItAskedFor() {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    Cors.apply(
        headers,
        "https://landing.qits.example.com",
        true,
        new Cors.Preflight("PUT", "authorization, content-type"));
    assertEquals("PUT", headers.get(Cors.ALLOW_METHODS));
    assertEquals("authorization, content-type", headers.get(Cors.ALLOW_HEADERS));
    assertEquals("600", headers.get(Cors.MAX_AGE));
    assertNull(headers.get(Cors.EXPOSE_HEADERS));
    assertEquals(
        List.of("Origin", Cors.REQUEST_METHOD, Cors.REQUEST_HEADERS), headers.getAll("Vary"));
  }

  @Test
  void aStarVaryAddsNothing() {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    headers.set("Vary", "*");
    Cors.apply(headers, null, false, null);
    assertEquals(List.of("*"), headers.getAll("Vary"));
  }
}
