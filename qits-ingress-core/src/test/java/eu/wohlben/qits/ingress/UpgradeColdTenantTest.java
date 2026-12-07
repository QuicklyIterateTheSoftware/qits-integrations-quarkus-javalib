package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * A request that reaches the service while its own quarkus-oidc tenant still has to fetch idp's
 * keys: the first after a start, and the first after a key rotation. Every token here carries a key
 * id the tenant has not met ({@link ColdKeysIdp#freshKid()}), so the tenant fetches the slow key set
 * for each one, after the gate has passed the request on.
 *
 * <p>Quarkus pauses every request when it arrives and resumes it only when a handler reads the body.
 * A gate that resumes it on the way through lets Vert.x read a body-less upgrade to its end while
 * the tenant waits, and the upgrade then fails with "Request has already been read": the client
 * never gets an answer. A body must still arrive whole.
 */
@QuarkusTest
@TestProfile(UpgradeColdTenantTest.ColdTenant.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class UpgradeColdTenantTest {

  public static class ColdTenant implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.ofEntries(
          Map.entry("quarkus.oidc.tenant-enabled", "true"),
          Map.entry("quarkus.oidc.application-type", "service"),
          Map.entry("quarkus.oidc.discovery-enabled", "false"),
          Map.entry("quarkus.oidc.jwks-path", "jwks"),
          Map.entry("quarkus.oidc.jwks.resolve-early", "false"),
          Map.entry("quarkus.oidc.token.audience", "qits-platform"),
          Map.entry("quarkus.websockets-next.server.supported-subprotocols", "qits.bearer"),
          Map.entry("quarkus.http.limits.max-body-size", "64M"),
          Map.entry("qits.ingress.idp.client-id", "dev-qits-sample"),
          Map.entry("qits.ingress.idp.client-secret", "sample-secret"),
          Map.entry("qits.ingress.idp.retry-window", "1s"));
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(new TestResourceEntry(TlsResource.class), new TestResourceEntry(ColdKeysIdp.class));
    }
  }

  private static final String HOST = TlsProfile.HOST;

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource("/")
  URL plain;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  /** A JWT the tenant has to fetch keys for. */
  private String coldJwt() {
    return idp.token().subject("caller").audience("qits-platform").kid(ColdKeysIdp.freshKid()).mint();
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  // --- WebSocket upgrades ------------------------------------------------------------------------

  /** Dial the tenant-judged socket and return its first message. */
  private String dial(boolean ssl, Map<String, String> headers, List<String> subprotocols)
      throws Exception {
    URL base = ssl ? tls : plain;
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      WebSocketConnectOptions options = new WebSocketConnectOptions();
      // The WebSocket client resolves the host it is given, so dial the test address and name the
      // service in the Host header, as a client that resolved the name would send it.
      options.setHost(base.getHost()).setPort(base.getPort()).setSsl(ssl).setURI("/tenant-ws");
      options.addHeader("Host", HOST + ":" + base.getPort());
      options.setSubProtocols(subprotocols);
      headers.forEach(options::addHeader);
      CompletableFuture<String> first = new CompletableFuture<>();
      client
          .connect(options)
          .onSuccess(socket -> socket.textMessageHandler(first::complete))
          .onFailure(first::completeExceptionally);
      return first.get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private static Map<String, String> bearer(String token) {
    return Map.of("Authorization", "Bearer " + token);
  }

  @Test
  @Order(1)
  void aJwtUpgradeWithTheGatesKeysColdToo() throws Exception {
    // The first request of the suite: the gate fetches the key set as well (its asynchronous path).
    assertEquals("hello caller", dial(false, bearer(coldJwt()), List.of()));
  }

  @Test
  @Order(2)
  void aJwtUpgradeOnBothPorts() throws Exception {
    // The gate now holds every key id (its synchronous path); the tenant still fetches.
    assertEquals("hello caller", dial(false, bearer(coldJwt()), List.of()));
    assertEquals("hello caller", dial(true, bearer(coldJwt()), List.of()));
  }

  @Test
  @Order(3)
  void aCommissionedTokenUpgradeOnBothPorts() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      idp.service()
          .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", coldJwt(), "expiresIn", 300));
      assertEquals(
          "hello caller", dial(ssl, bearer("qits_tok_upgrade" + ssl), List.of()), ssl ? "TLS" : "plain");
    }
  }

  @Test
  @Order(4)
  void aBasicClientUpgradeOnBothPorts() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      idp.service().stub("POST", "/idp/token", Map.of("access_token", coldJwt(), "expires_in", 300));
      String basic =
          Base64.getEncoder()
              .encodeToString(("client-" + ssl + ":secret").getBytes(StandardCharsets.UTF_8));
      assertEquals(
          "hello caller",
          dial(ssl, Map.of("Authorization", "Basic " + basic), List.of()),
          ssl ? "TLS" : "plain");
    }
  }

  @Test
  @Order(5)
  void aBearerSubprotocolUpgradeOnBothPorts() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      assertEquals(
          "hello caller",
          dial(ssl, Map.of("Origin", "http://localhost:4200"), List.of("qits.bearer", coldJwt())),
          ssl ? "TLS" : "plain");
    }
  }

  // --- bodies the gate must not lose -------------------------------------------------------------

  private static String digest(byte[] body) throws Exception {
    return body.length + ":" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
  }

  /** POST a body to the digest endpoint; chunked sends it in 64 KiB pieces with no length. */
  private String post(boolean ssl, String authorization, byte[] body, boolean chunked) throws Exception {
    URL base = ssl ? tls : plain;
    HttpClient client =
        vertx.createHttpClient(new HttpClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      return await(
          client
              .request(
                  new RequestOptions()
                      .setMethod(HttpMethod.POST)
                      .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
                      .setHost(HOST)
                      .setPort(base.getPort())
                      .setURI("/api/digest")
                      .putHeader("Authorization", authorization)
                      .putHeader("Content-Type", "application/octet-stream"))
              .compose(
                  request -> {
                    if (!chunked) {
                      return request.send(Buffer.buffer(body));
                    }
                    request.setChunked(true);
                    for (int at = 0; at < body.length; at += 64 * 1024) {
                      request.write(
                          Buffer.buffer(
                              java.util.Arrays.copyOfRange(body, at, Math.min(body.length, at + 64 * 1024))));
                    }
                    request.end();
                    return request.response();
                  })
              .compose(
                  response ->
                      response
                          .body()
                          .map(text -> response.statusCode() + " " + text.toString(StandardCharsets.UTF_8))));
    } finally {
      client.close();
    }
  }

  private static byte[] bytes(int size) {
    byte[] body = new byte[size];
    new Random(size).nextBytes(body);
    return body;
  }

  @Test
  @Order(6)
  void aBodyArrivesWholeThroughEveryCredentialPath() throws Exception {
    byte[] small = bytes(1000);
    byte[] large = bytes(8 * 1024 * 1024);
    for (boolean ssl : new boolean[] {false, true}) {
      String port = ssl ? "TLS" : "plain";
      // JWT: the gate checks it at once, the tenant fetches keys.
      assertEquals("200 " + digest(small), post(ssl, "Bearer " + coldJwt(), small, false), port);
      assertEquals("200 " + digest(large), post(ssl, "Bearer " + coldJwt(), large, false), port);
      assertEquals("200 " + digest(large), post(ssl, "Bearer " + coldJwt(), large, true), port);
      // qits_tok_: the gate waits for idp's introspection while the body is held.
      for (boolean chunked : new boolean[] {false, true}) {
        idp.service()
            .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", coldJwt(), "expiresIn", 300));
        assertEquals(
            "200 " + digest(large),
            post(ssl, "Bearer qits_tok_body" + ssl + chunked, large, chunked),
            port);
      }
      // Basic: the gate waits for idp's grant while the body is held.
      idp.service().stub("POST", "/idp/token", Map.of("access_token", coldJwt(), "expires_in", 300));
      String basic =
          Base64.getEncoder()
              .encodeToString(("body-client-" + ssl + ":secret").getBytes(StandardCharsets.UTF_8));
      assertEquals("200 " + digest(large), post(ssl, "Basic " + basic, large, true), port);
    }
  }
}
