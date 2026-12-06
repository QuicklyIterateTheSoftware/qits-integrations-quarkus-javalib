package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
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
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * TLS from the certificate files, 421 for a foreign Host on TLS, and a certificate swap without a
 * restart.
 */
@QuarkusTest
@TestProfile(TlsProfile.class)
class TlsTest {

  TlsFiles files;

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @TestHTTPResource("/")
  URL plain;

  record Answer(int status, BigInteger serial) {}

  private Answer get(URL base, boolean ssl, String host, HttpVersion version) throws Exception {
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
                  .setMethod(HttpMethod.GET)
                  // Dial the test port, but name the host as a client would: on HTTP/2 the name
                  // travels as :authority, not as a Host header.
                  .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
                  .setHost(host.contains(":") ? host.substring(0, host.indexOf(':')) : host)
                  .setPort(base.getPort())
                  .setURI("/public/ping"))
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
                            return new Answer(response.statusCode(), serial);
                          }))
          .toCompletionStage()
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  @Test
  void theServiceAnswersOnTlsWithTheFileCertificateAndOnPlainAsBefore() throws Exception {
    Answer secure = get(tls, true, TlsProfile.HOST, HttpVersion.HTTP_1_1);
    assertEquals(200, secure.status());
    assertEquals(200, get(plain, false, "localhost", HttpVersion.HTTP_1_1).status());
  }

  @Test
  void aForeignHostOnTlsIs421OnBothProtocolsAndThePlainPortIsNotChecked() throws Exception {
    assertEquals(421, get(tls, true, "ci.qits.example.test", HttpVersion.HTTP_1_1).status());
    assertEquals(421, get(tls, true, "ci.qits.example.test", HttpVersion.HTTP_2).status());
    assertEquals(200, get(tls, true, "MIRROR.qits.example.test", HttpVersion.HTTP_2).status());
    assertEquals(200, get(plain, false, "ci.qits.example.test", HttpVersion.HTTP_1_1).status());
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
