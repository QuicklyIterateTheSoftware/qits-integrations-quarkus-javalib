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
import io.vertx.core.http.HttpServerOptions;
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
    return send(port, ssl, host, version, HttpMethod.GET, path, authorization, null, null);
  }

  private Answer send(
      int port,
      boolean ssl,
      String host,
      HttpVersion version,
      HttpMethod method,
      String path,
      String authorization,
      String extraHeader,
      String body)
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
    if (extraHeader != null) {
      headers.add("X-Padding", extraHeader);
    }
    if (body != null) {
      headers.add("Content-Type", "text/plain");
    }
    try {
      return client
          .request(
              new RequestOptions()
                  .setMethod(method)
                  .setServer(SocketAddress.inetSocketAddress(port, own.getHost()))
                  .setHost(host)
                  .setPort(port)
                  .setURI(path)
                  .setHeaders(headers))
          .compose(
              request ->
                  (body == null ? request.send() : request.send(body))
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

  // --- no softer than the HTTP server's own TLS port --------------------------------------------

  @Test
  void theListenerTakesTheHttpServersLimits() {
    HttpServerOptions options = listener.startedWith();
    long idle = options.getIdleTimeoutUnit().toMillis(options.getIdleTimeout());
    assertTrue(idle > 0, "an idle timeout is set");
    assertEquals(
        ConfigProvider.getConfig().getValue("quarkus.http.idle-timeout", java.time.Duration.class).toMillis(),
        idle);
    assertEquals(4096, options.getMaxHeaderSize());
    assertEquals(io.vertx.core.http.ClientAuth.NONE, options.getClientAuth());
  }

  @Test
  void anIdleConnectionIsClosedOnBothTlsPortsAlike() throws Exception {
    long ownClosed = idleUntilClosed(own.getPort());
    long wildcardClosed = idleUntilClosed(listener.port());
    // quarkus.http.idle-timeout=2S in the profile: both close after it, neither stays open.
    assertTrue(ownClosed >= 1_500 && ownClosed < 8_000, "own " + ownClosed);
    assertTrue(wildcardClosed >= 1_500 && wildcardClosed < 8_000, "wildcard " + wildcardClosed);
  }

  @Test
  void anOversizedHeaderIsRefusedOnBothTlsPortsAlike() throws Exception {
    String padding = "x".repeat(6_000);
    int ownStatus =
        send(own.getPort(), true, "localhost", HttpVersion.HTTP_1_1, HttpMethod.GET, "/public/ping", null, padding, null)
            .status();
    int wildcardStatus =
        send(listener.port(), true, TlsProfile.HOST, HttpVersion.HTTP_1_1, HttpMethod.GET, "/public/ping", null, padding, null)
            .status();
    assertEquals(431, ownStatus);
    assertEquals(ownStatus, wildcardStatus);
  }

  @Test
  void anOversizedBodyIsRefusedOnEveryPortAlike() throws Exception {
    String jwt = "Bearer " + idp.token().audience("qits-platform").mint();
    String body = "y".repeat(2_048);
    int plainStatus =
        send(plain.getPort(), false, "localhost", HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/echo", jwt, null, body)
            .status();
    int wildcardStatus =
        send(listener.port(), true, TlsProfile.HOST, HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/echo", jwt, null, body)
            .status();
    assertEquals(413, plainStatus);
    assertEquals(plainStatus, wildcardStatus);
    assertEquals(
        200,
        send(listener.port(), true, TlsProfile.HOST, HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/echo", jwt, null, "small")
            .status());
  }

  @Test
  void anAnonymousRequestGetsTheSameAnswerAsOnThePlainPort() throws Exception {
    Answer onPlain = send(plain.getPort(), false, TlsProfile.HOST, HttpVersion.HTTP_1_1, "/api/echo", null);
    Answer onWildcard = wildcard(TlsProfile.HOST, "/api/echo", null);
    assertEquals(401, onPlain.status());
    assertEquals(onPlain.status(), onWildcard.status());
    assertEquals(
        onPlain.challenges().stream().map(c -> c.replace(":" + plain.getPort(), ":<port>")).toList(),
        onWildcard.challenges().stream().map(c -> c.replace(":" + listener.port(), ":<port>")).toList());
  }

  /** Milliseconds until the server closes a TLS connection that sends nothing after the handshake. */
  private long idleUntilClosed(int port) throws Exception {
    javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
    context.init(
        null,
        new javax.net.ssl.TrustManager[] {
          new javax.net.ssl.X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String type) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String type) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }
          }
        },
        null);
    try (javax.net.ssl.SSLSocket socket =
        (javax.net.ssl.SSLSocket) context.getSocketFactory().createSocket(own.getHost(), port)) {
      socket.setSoTimeout(15_000);
      socket.startHandshake();
      long started = System.currentTimeMillis();
      try {
        socket.getInputStream().read();
      } catch (java.io.IOException closed) {
        // a reset or a close alert: closed all the same
      }
      return System.currentTimeMillis() - started;
    }
  }
}
