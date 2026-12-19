package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * Direct ingress, switched on at run time by the deployer's variables alone ({@link TlsResource}):
 * TLS on 443 from the files, 421 for a name not in {@code QITS_SERVED_HOSTS}, a certificate swap
 * without a restart, the gate on both ports with health open, CORS, the opt-in docker realm, and the
 * shutdown delay.
 */
@QuarkusTest
@TestProfile(TlsProfile.class)
class TlsTest {

  TlsFiles files;

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @TestHTTPResource("/")
  URL plain;

  record Answer(int status, MultiMap headers, BigInteger serial) {}

  private Answer get(URL base, boolean ssl, String host, HttpVersion version) throws Exception {
    return send(base, ssl, host, version, HttpMethod.GET, "/public/ping", MultiMap.caseInsensitiveMultiMap());
  }

  private Answer send(
      URL base,
      boolean ssl,
      String host,
      HttpVersion version,
      HttpMethod method,
      String path,
      MultiMap headers)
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
    try {
      return client
          .request(
              new RequestOptions()
                  .setMethod(method)
                  // Dial the test port, but name the host as a client would: on HTTP/2 the name
                  // travels as :authority, not as a Host header.
                  .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
                  .setHost(host)
                  .setPort(base.getPort())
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
                                    ((X509Certificate)
                                            request.connection().peerCertificates().get(0))
                                        .getSerialNumber();
                              } catch (Exception e) {
                                throw new IllegalStateException(e);
                              }
                            }
                            return new Answer(response.statusCode(), response.headers(), serial);
                          }))
          .toCompletionStage()
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private Answer get(boolean ssl, String path, MultiMap headers) throws Exception {
    return send(ssl ? tls : plain, ssl, TlsProfile.HOST, HttpVersion.HTTP_1_1, HttpMethod.GET, path, headers);
  }

  @Test
  void theBuildDidNotSeeTheDeployersVariables() {
    // The overrides are what the build reads; the variables arrive from a test resource, which
    // Quarkus applies at run time only. Direct ingress is on all the same.
    assertTrue(
        new TlsProfile().getConfigOverrides().keySet().stream()
            .noneMatch(key -> key.startsWith("QITS_")),
        "the profile must not hand the build any deployer variable");
    var config = ConfigProvider.getConfig();
    assertEquals("qits-wildcard", config.getValue("quarkus.http.tls-configuration-name", String.class));
    // 443 beats Quarkus' default 8443 although the library's source sits just above the defaults.
    // The test framework sets the real port as a system property, so read the sources below it.
    List<String> below = new java.util.ArrayList<>();
    for (var source : config.getConfigSources()) {
      String value = source.getValue("quarkus.http.ssl-port");
      if (value != null && source.getOrdinal() < 400) {
        below.add(source.getName() + "=" + value);
      }
    }
    // Sources come highest ordinal first: the library's, then only Quarkus' defaults.
    assertEquals(
        List.of(
            "PropertiesConfigSource[source=qits-ingress-core direct ingress]=443",
            "DefaultValuesConfigSource=8443"),
        below);
    assertEquals(Duration.ofSeconds(5), config.getValue("quarkus.shutdown.delay", Duration.class));
  }

  @Test
  void theServiceAnswersOnTlsWithTheFileCertificateAndOnPlainAsBefore() throws Exception {
    Answer secure = get(tls, true, TlsProfile.HOST, HttpVersion.HTTP_1_1);
    assertEquals(200, secure.status());
    assertEquals(200, get(plain, false, "localhost", HttpVersion.HTTP_1_1).status());
  }

  @Test
  void aNameNotServedOnTlsIs421OnBothProtocolsAndThePlainPortIsNotChecked() throws Exception {
    assertEquals(421, get(tls, true, "ci.qits.example.test", HttpVersion.HTTP_1_1).status());
    assertEquals(421, get(tls, true, "ci.qits.example.test", HttpVersion.HTTP_2).status());
    assertEquals(200, get(tls, true, "REGISTRY.qits.example.test", HttpVersion.HTTP_2).status());
    assertEquals(200, get(tls, true, "registry.dev.qits.example.test", HttpVersion.HTTP_1_1).status());
    assertEquals(200, get(plain, false, "ci.qits.example.test", HttpVersion.HTTP_1_1).status());
  }

  @Test
  void theGateHoldsOnBothPortsAndLeavesHealthOpen() throws Exception {
    String jwt = idp.token().audience("qits-platform").mint();
    for (boolean ssl : new boolean[] {true, false}) {
      String port = ssl ? "TLS" : "plain";
      Answer refused = get(ssl, "/api/echo", MultiMap.caseInsensitiveMultiMap());
      assertEquals(401, refused.status(), port);
      // The realm is declared in the profile, as a registry declares it in application.properties.
      String authority = TlsProfile.HOST + ":" + (ssl ? tls : plain).getPort();
      assertEquals(
          List.of(
              "Bearer realm=\"https://" + authority + "/token\",service=\"" + authority + "\"",
              "Basic realm=\"" + authority + "\""),
          refused.headers().getAll("WWW-Authenticate"),
          port);
      assertEquals(
          200,
          get(ssl, "/api/echo", MultiMap.caseInsensitiveMultiMap().add("Authorization", "Bearer " + jwt))
              .status(),
          port);
      // No health extension in this sample: 404, never 401.
      assertNotEquals(401, get(ssl, "/q/health/live", MultiMap.caseInsensitiveMultiMap()).status(), port);
    }
  }

  @Test
  void aPageUnderTheDomainGetsCors() throws Exception {
    Answer preflight =
        send(
            tls,
            true,
            TlsProfile.HOST,
            HttpVersion.HTTP_1_1,
            HttpMethod.OPTIONS,
            "/api/echo",
            MultiMap.caseInsensitiveMultiMap()
                .add("Origin", "https://landing.qits.example.test")
                .add("Access-Control-Request-Method", "GET"));
    assertEquals(204, preflight.status());
    assertEquals("https://landing.qits.example.test", preflight.headers().get("Access-Control-Allow-Origin"));
    Answer foreign =
        get(true, "/public/ping", MultiMap.caseInsensitiveMultiMap().add("Origin", "https://example.org"));
    assertNull(foreign.headers().get("Access-Control-Allow-Origin"));
  }

  @Test
  void aNewCertificateIsServedWithoutARestart() throws Exception {
    BigInteger before = get(tls, true, TlsProfile.HOST, HttpVersion.HTTP_1_1).serial();
    BigInteger next = files.write(before.longValue() + 100);
    long deadline = System.currentTimeMillis() + 15_000;
    BigInteger served = before;
    while (System.currentTimeMillis() < deadline && !next.equals(served)) {
      Thread.sleep(250);
      served = get(tls, true, TlsProfile.HOST, HttpVersion.HTTP_1_1).serial();
    }
    assertEquals(next, served);
  }
}
