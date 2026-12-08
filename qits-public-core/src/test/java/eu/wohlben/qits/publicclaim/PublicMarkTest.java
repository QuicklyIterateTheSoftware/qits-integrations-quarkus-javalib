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
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Second review (qits-3523): the public mark cannot be lost. A request whose stream ends before its
 * body still reaches the routes; it must reach them marked. The reviewer's reproduction, kept.
 */
class PublicMarkTest {

  Vertx vertx;
  int port;
  final AtomicInteger marked = new AtomicInteger();
  final AtomicInteger unmarked = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    vertx = Vertx.vertx();
    Router router = Router.router(vertx);
    PublicRequestRoute.claimed(List.of("/svc/api/public"));
    router.route().order(PublicRequestRoute.ROUTE_ORDER).handler(PublicRequestRoute::handle);
    router.route().handler(rc -> {
      if (rc.request().getHeader(Guard.PREFIX_HEADER) != null) {
        marked.incrementAndGet();
      } else {
        unmarked.incrementAndGet();
      }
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
  void aPublicRequestNeverLosesItsMark() throws Exception {
    TestPki anchors = new TestPki("a");
    TestPki publicCa = new TestPki("p");
    try (FakePublic fake = new FakePublic(publicCa, anchors, 0)) {
      PublicClaimClient c = new PublicClaimClient(new PublicClaimClient.Options(
          List.of("/svc/api/public"), "127.0.0.1", fake.port(), FakePublic.NAME,
          anchors.workload("svc").keyManager(), publicCa.trust(), "svc", "1", "svc-host", null,
          () -> port, Duration.ofMillis(50), Duration.ofSeconds(1), Duration.ofSeconds(2),
          Duration.ofMillis(50), Duration.ofMillis(400), null, null));
      c.start();
      try {
        PublicClaimClientTest.eventually("claimed", () -> fake.holder.get() != null);
        Yamux y = fake.holder.get().yamux();
        byte[] b = "POST /svc/api/public/x HTTP/1.1\r\nHost: h\r\nContent-Length: 10\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < 300; i++) {
          Yamux.Stream s = y.open();
          s.write(b, 0, b.length);
          s.close(); // FIN with no body
          Thread.sleep(2);
        }
        Thread.sleep(1500);
      } finally {
        c.stop();
      }
    }
    assertEquals(0, unmarked.get(), "public requests without their mark; marked " + marked.get());
  }

  /** Fails closed: a request from the public source with a path outside every prefix answers 404. */
  @Test
  void aRequestFromThePublicSourceOutsideThePrefixesAnswers404() throws Exception {
    assertEquals("404", raw(PublicSockets.SOURCE, "/admin").substring(9, 12));
    assertEquals("200", raw(PublicSockets.SOURCE, "/svc/api/public/x").substring(9, 12));
    assertEquals(1, marked.get());
    assertEquals("200", raw("127.0.0.1", "/svc/api/public/x").substring(9, 12));
    assertEquals(1, unmarked.get(), "a request from elsewhere is not public");
  }

  private String raw(String source, String path) throws Exception {
    try (Socket s = new Socket()) {
      s.bind(new InetSocketAddress(InetAddress.getByName(source), 0));
      s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2000);
      s.setSoTimeout(3000);
      OutputStream out = s.getOutputStream();
      out.write(("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      out.flush();
      InputStream in = s.getInputStream();
      String all = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
      assertTrue(all.startsWith("HTTP/1.1 "), all);
      return all;
    }
  }
}
