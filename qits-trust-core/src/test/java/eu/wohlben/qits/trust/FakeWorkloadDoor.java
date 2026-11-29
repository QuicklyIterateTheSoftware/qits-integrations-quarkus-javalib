package eu.wohlben.qits.trust;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * qits-certificates' workload certificate door (qits-2756) and the idp's token endpoint on one
 * local port. The door signs every CSR with a {@link TestCa} for {@link #application}, or answers
 * {@link #failWith} when that is set. Every request is recorded with its bearer and CSR.
 */
final class FakeWorkloadDoor implements AutoCloseable {

  static final String PATH = "/certificates/api/workload-certificates";

  /** One captured request; a header it did not carry is null. */
  record Request(String authorization, String contentType, String csr) {}

  final List<Request> requests = new CopyOnWriteArrayList<>();
  final List<X509Certificate> issued = new CopyOnWriteArrayList<>();
  final AtomicInteger minted = new AtomicInteger();
  final TestCa ca;
  volatile String application = "qits-edge";
  volatile Duration life = Duration.ofDays(1);
  volatile int failWith;

  /** An {@code Authorization} value answered 401, as a resource server answers an expired token. */
  volatile String refused;

  private final HttpServer server;

  FakeWorkloadDoor() throws Exception {
    ca = new TestCa();
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(PATH, this::door);
    server.createContext("/idp/token", this::token);
    server.start();
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  URI url() {
    return URI.create(base() + PATH);
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private void door(HttpExchange exchange) throws IOException {
    String body;
    try (InputStream in = exchange.getRequestBody()) {
      body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    String csr = null;
    try {
      csr = new JsonObject(body).getString("csr");
    } catch (RuntimeException e) {
      // recorded as null
    }
    requests.add(
        new Request(
            exchange.getRequestHeaders().getFirst("Authorization"),
            exchange.getRequestHeaders().getFirst("Content-Type"),
            csr));
    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
    if (refused != null && refused.equals(authorization)) {
      send(exchange, 401, "{\"error\":\"invalid_token\"}");
      return;
    }
    if (failWith != 0) {
      send(exchange, failWith, "{\"error\":\"a person's token\"}");
      return;
    }
    try {
      X509Certificate certificate =
          ca.sign(csr, application, Instant.now().minus(Duration.ofMinutes(5)), life);
      issued.add(certificate);
      send(exchange, 201, ca.answer(certificate, application));
    } catch (Exception e) {
      send(exchange, 400, "{\"error\":\"" + e.getClass().getSimpleName() + "\"}");
    }
  }

  private void token(HttpExchange exchange) throws IOException {
    try (InputStream in = exchange.getRequestBody()) {
      in.readAllBytes();
    }
    send(
        exchange,
        200,
        "{\"access_token\":\"token-"
            + minted.incrementAndGet()
            + "\",\"token_type\":\"Bearer\",\"expires_in\":300}");
  }

  private static void send(HttpExchange exchange, int status, String json) throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
