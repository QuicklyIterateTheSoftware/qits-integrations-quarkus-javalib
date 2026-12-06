package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The WebSocket bearer subprotocol and the cookie origin rule, through a real handshake. */
@QuarkusTest
@TestProfile(GateProfile.class)
class WebSocketGateTest {

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource("/")
  URL base;

  private WebSocketClient client;

  @BeforeEach
  void open() {
    client = vertx.createWebSocketClient();
    idp.reset();
  }

  @AfterEach
  void close() {
    client.close();
  }

  private WebSocketConnectOptions options(String origin, List<String> subprotocols) {
    WebSocketConnectOptions options =
        new WebSocketConnectOptions()
            .setHost(base.getHost())
            .setPort(base.getPort())
            .setURI("/ws")
            .setSubProtocols(subprotocols);
    if (origin != null) {
      options.addHeader("Origin", origin);
    }
    return options;
  }

  /** The first message, or the handshake's failure. */
  private Object connect(WebSocketConnectOptions options) throws Exception {
    CompletableFuture<Object> answer = new CompletableFuture<>();
    client
        .connect(options)
        .onSuccess(socket -> socket.textMessageHandler(answer::complete))
        .onFailure(answer::complete);
    return answer.get(10, TimeUnit.SECONDS);
  }

  @Test
  void aLoopbackPagesBearerArrivesAsAuthorizationAndTheMarkerIsSelected() throws Exception {
    String jwt = idp.token().audience("qits-platform").mint();
    assertEquals(
        "Bearer " + jwt + "|qits.bearer",
        connect(options("http://localhost:4200", List.of("qits.bearer", jwt))));
  }

  @Test
  void aPlatformPagesBearerArrivesToo() throws Exception {
    String jwt = idp.token().audience("qits-platform").mint();
    assertEquals(
        "Bearer " + jwt + "|qits.bearer",
        connect(options("https://landing.qits.example.test", List.of("qits.bearer", jwt))));
  }

  @Test
  void aForeignPageMayNotOfferABearer() throws Exception {
    String jwt = idp.token().audience("qits-platform").mint();
    for (String origin : List.of("https://evil.example", "https://example.test.evil", "http://landing.qits.example.test")) {
      Object failure = connect(options(origin, List.of("qits.bearer", jwt)));
      assertEquals(403, assertInstanceOf(UpgradeRejectedException.class, failure).getStatus(), origin);
    }
  }

  @Test
  void aBadBearerOrNoneAfterTheMarkerIsRefused() throws Exception {
    Object bad = connect(options("http://localhost:4200", List.of("qits.bearer", "junk")));
    assertEquals(401, assertInstanceOf(UpgradeRejectedException.class, bad).getStatus());
    Object none = connect(options("http://localhost:4200", List.of("qits.bearer")));
    assertEquals(401, assertInstanceOf(UpgradeRejectedException.class, none).getStatus());
  }

  @Test
  void aCookieOpensNoSocketForAPageOutsideTheDomain() throws Exception {
    idp.service()
        .stub("POST", "/idp/api/sessions/introspect", Map.of("userId", "u-1", "username", "operator"));
    for (String origin : java.util.Arrays.asList("https://evil.example", "http://localhost:4200", null)) {
      WebSocketConnectOptions options = options(origin, List.of()).addHeader("Cookie", "qits-session=c");
      options.setURI("/pages/ws");
      Object failure = connect(options);
      assertEquals(403, assertInstanceOf(UpgradeRejectedException.class, failure).getStatus(), origin);
    }
    assertEquals(0, idp.recordedRequests().size());
  }

  @Test
  void aCookieSocketFromAPageUnderTheDomainPassesTheGate() throws Exception {
    idp.service()
        .stub("POST", "/idp/api/sessions/introspect", Map.of("userId", "u-1", "username", "operator"));
    WebSocketConnectOptions options =
        options("https://docs.qits.example.test", List.of()).addHeader("Cookie", "qits-session=c2");
    options.setURI("/pages/ws");
    Object answer = connect(options);
    // No socket endpoint at /pages/ws: 404 means the gate let it through.
    assertEquals(404, assertInstanceOf(UpgradeRejectedException.class, answer).getStatus());
  }

}
