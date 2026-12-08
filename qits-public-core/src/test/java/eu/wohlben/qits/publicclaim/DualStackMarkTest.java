package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Third review (qits-3523): on a dual-stack listener the source of a public request may show as
 * ::ffff:127.0.0.2. It must still be marked public.
 */
class DualStackMarkTest {

  @Test
  void anIpv4MappedSourceIsTheSameSource() {
    assertTrue(PublicSockets.isPublic("127.0.0.2"));
    assertTrue(PublicSockets.isPublic("::ffff:127.0.0.2"));
    assertTrue(PublicSockets.isPublic("0:0:0:0:0:ffff:7f00:2"));
    assertTrue(PublicSockets.isPublic("::FFFF:7F00:0002"));
    assertFalse(PublicSockets.isPublic("127.0.0.1"));
    assertFalse(PublicSockets.isPublic("::ffff:127.0.0.1"));
    assertFalse(PublicSockets.isPublic("::1"));
    assertFalse(PublicSockets.isPublic("::127.0.0.2"));
    assertFalse(PublicSockets.isPublic("localhost"));
    assertFalse(PublicSockets.isPublic(null));
  }

  /** A server on "::" (dual stack), with Java's own transport and with Netty's native epoll. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aDualStackListenerMarksThePublicSource(boolean nativeTransport) throws Exception {
    Vertx vertx = Vertx.vertx(new VertxOptions().setPreferNativeTransport(nativeTransport));
    try {
      assertEquals(nativeTransport, vertx.isNativeTransportEnabled(), "native transport");
      AtomicReference<String> seen = new AtomicReference<>();
      Router router = Router.router(vertx);
      PublicRequestRoute.claimed(List.of("/svc/api/public"));
      router.route().order(PublicRequestRoute.ROUTE_ORDER).handler(rc -> {
        seen.set(rc.request().remoteAddress().hostAddress());
        PublicRequestRoute.handle(rc);
      });
      router.route().handler(rc -> rc.response().end(
          rc.request().getHeader(Guard.PREFIX_HEADER) == null ? "internal" : "public"));
      HttpServer server = vertx.createHttpServer().requestHandler(router);
      server.listen(0, "::").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      int port = server.actualPort();

      String outside = raw(port, "/admin");
      assertTrue(outside.startsWith("HTTP/1.1 404"), "seen as " + seen.get() + ": " + outside);
      String inside = raw(port, "/svc/api/public/x");
      assertTrue(inside.endsWith("public"), "seen as " + seen.get() + ": " + inside);
      System.out.println("dual stack, native=" + nativeTransport + ": the source showed as " + seen.get());
    } finally {
      vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
  }

  private static String raw(int port, String path) throws Exception {
    try (Socket s = new Socket()) {
      s.bind(new InetSocketAddress(InetAddress.getByName(PublicSockets.SOURCE), 0));
      s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2000);
      s.setSoTimeout(3000);
      OutputStream out = s.getOutputStream();
      out.write(("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
          .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      InputStream in = s.getInputStream();
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }
}
