package eu.wohlben.qits.trust;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * qits-certificates' anchors door and the idp's token endpoint on one local port. The anchors
 * answer is set by the test ({@link #answer}); an {@code If-None-Match} naming the current ETag gets
 * 304, exactly as {@code AnchorsResource} does. Every anchors request is recorded with the headers
 * the client is responsible for.
 */
final class FakeCertificates implements AutoCloseable {

  static final String PATH = "/certificates/api/anchors";

  /** One captured anchors request; a header the request did not carry is null. */
  record Request(String accept, String authorization, String ifNoneMatch) {}

  /** What the door answers: a status, a body and an ETag (null for none). */
  record Answer(int status, String body, String etag) {}

  final List<Request> requests = new CopyOnWriteArrayList<>();
  final AtomicInteger minted = new AtomicInteger();
  volatile Answer answer = new Answer(503, "no anchor is loaded\n", null);

  /** An {@code Authorization} value answered 401, as a resource server answers an expired token. */
  volatile String refused;

  private final HttpServer server;

  FakeCertificates() {
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    server.createContext(PATH, this::anchors);
    server.createContext("/idp/token", this::token);
    server.start();
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  URI url() {
    return URI.create(base() + PATH);
  }

  void serve(String pem, String etag) {
    answer = new Answer(200, pem, etag);
  }

  void fail(int status) {
    answer = new Answer(status, "down\n", null);
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private void anchors(HttpExchange exchange) throws IOException {
    try (InputStream body = exchange.getRequestBody()) {
      body.readAllBytes();
    }
    String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
    requests.add(
        new Request(
            exchange.getRequestHeaders().getFirst("Accept"),
            exchange.getRequestHeaders().getFirst("Authorization"),
            ifNoneMatch));
    if (refused != null && refused.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
      exchange.sendResponseHeaders(401, -1);
      exchange.close();
      return;
    }
    Answer current = answer;
    if (current.status() == 200 && current.etag() != null && current.etag().equals(ifNoneMatch)) {
      exchange.getResponseHeaders().add("ETag", current.etag());
      exchange.sendResponseHeaders(304, -1);
      exchange.close();
      return;
    }
    byte[] bytes = current.body().getBytes(StandardCharsets.US_ASCII);
    exchange.getResponseHeaders().add("Content-Type", AnchorPoller.PEM);
    if (current.etag() != null) {
      exchange.getResponseHeaders().add("ETag", current.etag());
    }
    exchange.sendResponseHeaders(current.status(), bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private void token(HttpExchange exchange) throws IOException {
    try (InputStream body = exchange.getRequestBody()) {
      body.readAllBytes();
    }
    String json =
        "{\"access_token\":\"token-"
            + minted.incrementAndGet()
            + "\",\"token_type\":\"Bearer\",\"expires_in\":300}";
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
