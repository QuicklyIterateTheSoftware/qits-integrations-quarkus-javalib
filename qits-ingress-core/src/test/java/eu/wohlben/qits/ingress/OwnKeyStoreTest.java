package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.math.BigInteger;
import java.net.URL;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * A service that still carries its own key store provider for {@code qits-wildcard} starts, and its
 * provider is the one that serves TLS: the library's {@code WildcardTls} is a default bean and
 * steps aside.
 */
@QuarkusTest
@TestProfile(OwnKeyStoreTest.Own.class)
class OwnKeyStoreTest {

  public static class Own implements QuarkusTestProfile {
    @Override
    public String getConfigProfile() {
      return OwnKeyStore.PROFILE;
    }

    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(OwnKeyStore.SWITCH, "true", "qits.ingress.anonymous-paths", "/public/*");
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(
          new TestResourceEntry(TlsResource.class), new TestResourceEntry(MockIdpResource.class));
    }
  }

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @Test
  void theServicesOwnProviderServesTls() throws Exception {
    var client =
        vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false));
    try {
      BigInteger serial =
          client
              .request(
                  new RequestOptions()
                      .setServer(SocketAddress.inetSocketAddress(tls.getPort(), tls.getHost()))
                      .setHost(TlsProfile.HOST)
                      .setPort(tls.getPort())
                      .setURI("/public/ping"))
              .compose(
                  request ->
                      request
                          .send()
                          .map(
                              response -> {
                                assertEquals(200, response.statusCode());
                                try {
                                  return ((X509Certificate)
                                          request.connection().peerCertificates().get(0))
                                      .getSerialNumber();
                                } catch (Exception e) {
                                  throw new IllegalStateException(e);
                                }
                              }))
              .toCompletionStage()
              .toCompletableFuture()
              .get(10, TimeUnit.SECONDS);
      assertEquals(BigInteger.valueOf(OwnKeyStore.SERIAL), serial);
    } finally {
      client.close();
    }
  }
}
