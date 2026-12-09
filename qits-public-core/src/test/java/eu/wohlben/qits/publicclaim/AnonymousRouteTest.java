package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Seventh review (qits-3523): qits-ingress-core's gate runs before the public route, so a platform
 * cookie or bearer on a public request could authenticate it. A stand-in for the gate, at the
 * gate's route order, records what credential it would see; a public request must show none, also
 * when it reaches the port from the public source without the claim client's own scrubbing.
 */
class AnonymousRouteTest {

  static final Path INGRESS = Path.of("../qits-ingress-core/src/main/java/eu/wohlben/qits/ingress");

  Vertx vertx;
  int port;
  final List<String> gateSaw = new CopyOnWriteArrayList<>();
  final List<String> handlerSaw = new CopyOnWriteArrayList<>();
  final List<String> vertxCookies = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws Exception {
    vertx = Vertx.vertx();
    Router router = Router.router(vertx);
    PublicRequestRoute.claimed(List.of("/svc/api/public"));
    PublicRequestRoute.guard(Guard.defaults(null));
    new PublicRequestRoute().register(router);
    router.route().order(gateOrder()).handler(rc -> {
      var h = rc.request().headers();
      gateSaw.add("authorization=" + h.get("Authorization") + " cookie=" + h.get("Cookie")
          + " protocol=" + h.get("Sec-WebSocket-Protocol") + " user=" + h.get("X-Forwarded-User"));
      rc.next();
    });
    router.route().handler(rc -> {
      for (String name : HostileCookies.PLATFORM) {
        var c = rc.request().getCookie(name);
        if (c != null) {
          vertxCookies.add(name + "=" + c.getValue());
        }
      }
      handlerSaw.add("cookie=" + rc.request().getHeader("Cookie"));
      rc.response().end("ok");
    });
    HttpServer server = vertx.createHttpServer().requestHandler(router);
    server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    port = server.actualPort();
  }

  @AfterEach
  void stop() {
    vertx.close();
  }

  @Test
  void aPublicRequestIsAnonymousBeforeTheGate() throws Exception {
    String answer = send("127.0.0.2",
        "GET /svc/api/public/x HTTP/1.1\r\nHost: x\r\n"
            + "Authorization: Bearer eyJhbGciOiJSUzI1NiJ9.e30.sig\r\n"
            + "Proxy-Authorization: Basic eDp5\r\n"
            + "Cookie: theme=dark; qits-session=stolen; QITS-SESSION=upper\r\n"
            + "Cookie: qits-device=dev;tz=CET\r\n"
            + "Sec-WebSocket-Protocol: qits.bearer.abc\r\n"
            + "X-Forwarded-User: admin\r\n"
            + "Connection: close\r\n\r\n");
    assertTrue(answer.startsWith("HTTP/1.1 200"), answer);
    assertEquals(
        List.of("authorization=null cookie=theme=dark; tz=CET protocol=null user=null"), gateSaw);
    assertEquals(List.of("cookie=theme=dark; tz=CET"), handlerSaw);
  }

  /** Eighth review: Vert.x getCookie finds no platform cookie, however the host spells it. */
  @Test
  void getCookieFindsNoPlatformCookie() throws Exception {
    for (String cookie : HostileCookies.ATTACKS) {
      String answer = send("127.0.0.2",
          "GET /svc/api/public/x HTTP/1.1\r\nHost: x\r\nCookie: " + cookie + "\r\nConnection: close\r\n\r\n");
      if (answer.startsWith("HTTP/1.1 400")) {
        continue;
      }
      assertTrue(answer.startsWith("HTTP/1.1 200"), answer);
      assertEquals(List.of(), vertxCookies, "sent " + cookie);
      String last = handlerSaw.get(handlerSaw.size() - 1);
      assertEquals(List.of(), HostileCookies.platformCookiesIn(last.substring("cookie=".length())), cookie);
    }
  }

  /** Any other request keeps its credentials: the gate judges them as before. */
  @Test
  void aRequestFromElsewhereKeepsItsCredentials() throws Exception {
    send("127.0.0.1",
        "GET /svc/api/public/x HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer t\r\n"
            + "Cookie: qits-session=s\r\nConnection: close\r\n\r\n");
    assertEquals(List.of("authorization=Bearer t cookie=qits-session=s protocol=null user=null"), gateSaw);
  }

  /** The names and the gate's order are qits-ingress-core's, read from its source. */
  @Test
  void theNamesAndTheOrderAreTheIngressOnes() throws Exception {
    String sessions = Files.readString(INGRESS.resolve("Sessions.java"));
    assertEquals(
        List.of(
            constant(sessions, "SESSION_COOKIE"),
            constant(sessions, "DEVICE_COOKIE"),
            constant(sessions, "HOST_DEVICE_COOKIE")),
        Guard.PLATFORM_COOKIES);
    assertTrue(PublicRequestRoute.ANONYMOUS_ORDER < gateOrder(), "the anonymous route runs after the gate");
    assertTrue(PublicRequestRoute.ROUTE_ORDER > gateOrder());
  }

  static int gateOrder() throws Exception {
    Matcher m = Pattern.compile("static final int ROUTE_ORDER = (-?[0-9_]+);")
        .matcher(Files.readString(INGRESS.resolve("IngressFilter.java")));
    assertTrue(m.find(), "IngressFilter.ROUTE_ORDER not found");
    return Integer.parseInt(m.group(1).replace("_", ""));
  }

  static String constant(String source, String name) {
    Matcher m = Pattern.compile("static final String " + name + " = \"([^\"]+)\";").matcher(source);
    assertTrue(m.find(), name + " not found");
    return m.group(1);
  }

  String send(String from, String raw) throws Exception {
    try (Socket s = new Socket()) {
      s.bind(new InetSocketAddress(InetAddress.getByName(from), 0));
      s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
      s.setSoTimeout(5000);
      OutputStream out = s.getOutputStream();
      out.write(raw.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      InputStream in = s.getInputStream();
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }
}
