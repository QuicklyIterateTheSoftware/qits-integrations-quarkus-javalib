package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * TLS on, and the gate and CORS each turned off by a setting ({@code QITS_INGRESS_AUTH_ENABLED},
 * {@code QITS_INGRESS_CORS_ENABLED}; written here in their dotted form, which is what the
 * environment variables map to). qits-idp keeps its gate off this way in its own file.
 */
@QuarkusTest
@TestProfile(PartsOffTest.PartsOff.class)
class PartsOffTest {

  public static class PartsOff implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("qits.ingress.auth.enabled", "false", "qits.ingress.cors.enabled", "false");
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(new TestResourceEntry(TlsResource.class));
    }
  }

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  record Answer(int status, String allowOrigin) {}

  private Answer onTls(HttpMethod method, String path) throws Exception {
    var client = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false));
    try {
      return client
          .request(
              new RequestOptions()
                  .setMethod(method)
                  .setServer(SocketAddress.inetSocketAddress(tls.getPort(), tls.getHost()))
                  .setHost(TlsProfile.HOST)
                  .setPort(tls.getPort())
                  .setURI(path)
                  .putHeader("Origin", "https://landing.qits.example.test")
                  .putHeader("Access-Control-Request-Method", "GET"))
          .compose(request -> request.send())
          .map(response -> new Answer(response.statusCode(), response.getHeader("Access-Control-Allow-Origin")))
          .toCompletionStage()
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  @Test
  void tlsAnswersWithNoGateAndNoCors() throws Exception {
    Answer read = onTls(HttpMethod.GET, "/api/echo");
    assertEquals(200, read.status());
    assertNull(read.allowOrigin());
  }

  @Test
  void aForeignNameIsStill421() throws Exception {
    var client = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false));
    try {
      int status =
          client
              .request(
                  new RequestOptions()
                      .setServer(SocketAddress.inetSocketAddress(tls.getPort(), tls.getHost()))
                      .setHost("ci.qits.example.test")
                      .setPort(tls.getPort())
                      .setURI("/api/echo"))
              .compose(request -> request.send())
              .map(response -> response.statusCode())
              .toCompletionStage()
              .toCompletableFuture()
              .get(10, TimeUnit.SECONDS);
      assertEquals(421, status);
    } finally {
      client.close();
    }
  }
}
