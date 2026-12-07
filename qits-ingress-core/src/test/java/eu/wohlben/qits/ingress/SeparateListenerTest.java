package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ingress.tls.WildcardListener;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.math.BigInteger;
import java.net.URL;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * {@code qits.ingress.tls.separate-listener=true}: the service keeps its own TLS port with its own
 * certificate, and the wildcard certificate is served by a listener of the library's own that hands
 * every request to the same router. 421 holds on that listener only; the gate holds on every port.
 */
@QuarkusTest
@TestProfile(SeparateListenerProfile.class)
class SeparateListenerTest {

  TlsFiles files;

  MockIdp idp;

  @Inject Vertx vertx;

  @Inject WildcardListener listener;

  @TestHTTPResource(value = "/", tls = true)
  URL own;

  @TestHTTPResource("/")
  URL plain;

  record Answer(int status, List<String> challenges, BigInteger serial) {}

  private Answer send(int port, boolean ssl, String host, HttpVersion version, String path, String authorization)
      throws Exception {
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setSsl(ssl)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setUseAlpn(version == HttpVersion.HTTP_2)
                .setProtocolVersion(version)
                .setKeepAlive(false));
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    if (authorization != null) {
      headers.add("Authorization", authorization);
    }
    try {
      return client
          .request(
              new RequestOptions()
                  .setMethod(HttpMethod.GET)
                  .setServer(SocketAddress.inetSocketAddress(port, own.getHost()))
                  .setHost(host)
                  .setPort(port)
                  .setURI(path)
                  .setHeaders(headers))
          .compose(
              request ->
                  request
                      .send()
                      .map(
                          response -> {
                            BigInteger serial = null;
                            if (ssl) {
                              try {
                                serial =
                                    ((X509Certificate) request.connection().peerCertificates().get(0))
                                        .getSerialNumber();
                              } catch (Exception e) {
                                throw new IllegalStateException(e);
                              }
                            }
                            return new Answer(
                                response.statusCode(), response.headers().getAll("WWW-Authenticate"), serial);
                          }))
          .toCompletionStage()
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private Answer wildcard(String host, String path, String authorization) throws Exception {
    return send(listener.port(), true, host, HttpVersion.HTTP_1_1, path, authorization);
  }

  private Answer ownTls(String host, String path, String authorization) throws Exception {
    return send(own.getPort(), true, host, HttpVersion.HTTP_1_1, path, authorization);
  }

  @Test
  void theLibrarySetsNoServerKeyAndTheServiceKeepsItsOwnTlsPort() throws Exception {
    var config = ConfigProvider.getConfig();
    assertEquals(
        SeparateListenerProfile.OWN_TLS,
        config.getValue("quarkus.http.tls-configuration-name", String.class));
    assertTrue(listener.port() > 0, "the separate listener is up");
    assertTrue(listener.port() != own.getPort());
    assertEquals(
        BigInteger.valueOf(SeparateListenerResource.OWN_SERIAL),
        ownTls("localhost", "/public/ping", null).serial());
    // The wildcard pair (serial 1, or a later one once the renewal test has run), never the own.
    BigInteger wildcard = wildcard(TlsProfile.HOST, "/public/ping", null).serial();
    assertTrue(
        !wildcard.equals(BigInteger.valueOf(SeparateListenerResource.OWN_SERIAL)), "" + wildcard);
  }

  @Test
  void bothTlsPortsServeTheSameRouter() throws Exception {
    assertEquals(200, wildcard(TlsProfile.HOST, "/public/ping", null).status());
    assertEquals(200, ownTls("dev-qits-certificates", "/public/ping", null).status());
    assertEquals(
        200,
        send(listener.port(), true, TlsProfile.HOST, HttpVersion.HTTP_2, "/public/ping", null).status());
    assertEquals(200, send(plain.getPort(), false, "localhost", HttpVersion.HTTP_1_1, "/public/ping", null).status());
  }

  @Test
  void aForeignNameIs421OnTheWildcardListenerOnly() throws Exception {
    assertEquals(421, wildcard("ci.qits.example.test", "/public/ping", null).status());
    assertEquals(
        421,
        send(listener.port(), true, "ci.qits.example.test", HttpVersion.HTTP_2, "/public/ping", null)
            .status());
    // The service's own TLS port answers its own names, such as a wire alias.
    assertEquals(200, ownTls("dev-qits-certificates", "/public/ping", null).status());
    assertEquals(200, ownTls("ci.qits.example.test", "/public/ping", null).status());
  }

  @Test
  void theGateHoldsOnEveryPort() throws Exception {
    String jwt = "Bearer " + idp.token().audience("qits-platform").mint();
    assertEquals(401, wildcard(TlsProfile.HOST, "/api/echo", null).status());
    assertEquals(200, wildcard(TlsProfile.HOST, "/api/echo", jwt).status());
    Answer refused = ownTls("dev-qits-certificates", "/api/echo", null);
    assertEquals(401, refused.status());
    assertEquals(
        List.of(
            "Bearer realm=\"dev-qits-certificates:" + own.getPort() + "\"",
            "Basic realm=\"dev-qits-certificates:" + own.getPort() + "\""),
        refused.challenges());
    assertEquals(200, ownTls("dev-qits-certificates", "/api/echo", jwt).status());
    assertEquals(401, send(plain.getPort(), false, "localhost", HttpVersion.HTTP_1_1, "/api/echo", null).status());
  }

  @Test
  void aNewCertificateReachesTheSeparateListenerWithoutARestart() throws Exception {
    BigInteger next = files.write(100);
    long deadline = System.currentTimeMillis() + 15_000;
    BigInteger served = wildcard(TlsProfile.HOST, "/public/ping", null).serial();
    while (System.currentTimeMillis() < deadline && !next.equals(served)) {
      Thread.sleep(250);
      served = wildcard(TlsProfile.HOST, "/public/ping", null).serial();
    }
    assertEquals(next, served);
    assertEquals(
        BigInteger.valueOf(SeparateListenerResource.OWN_SERIAL),
        ownTls("localhost", "/public/ping", null).serial());
  }
}
