package eu.wohlben.qits.ingress;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The mock idp behind a slow key set: idp's key is published under {@value #KIDS} key ids, and the
 * key set answers after {@value #JWKS_DELAY_MS} ms. Every other path is handed to the {@link MockIdp}
 * as it came.
 *
 * <p>quarkus-oidc with {@code jwks.resolve-early=false} caches keys by key id and fetches the key
 * set for an id it has not seen. So a token minted with {@link #freshKid()} meets a tenant that
 * still has to fetch idp's keys: the first request after a start, or after a key rotation, on every
 * call.
 */
public class ColdKeysIdp implements QuarkusTestResourceLifecycleManager {

  static final int KIDS = 200;

  static final long JWKS_DELAY_MS = 500;

  private static final AtomicInteger NEXT = new AtomicInteger();

  private MockIdp idp;

  private HttpServer server;

  /** A key id neither the tenant nor the gate has met yet. */
  static String freshKid() {
    int n = NEXT.getAndIncrement();
    if (n >= KIDS) {
      throw new IllegalStateException("out of fresh key ids");
    }
    return "cold-" + n;
  }

  @Override
  public Map<String, String> start() {
    idp = MockIdp.start();
    HttpClient forward = HttpClient.newHttpClient();
    String mockRoot = idp.baseUrl().substring(0, idp.baseUrl().length() - "/idp".length());
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    server.setExecutor(Executors.newCachedThreadPool());
    server.createContext(
        "/",
        exchange -> {
          try {
            if (exchange.getRequestURI().getPath().equals("/idp/jwks")) {
              Thread.sleep(JWKS_DELAY_MS);
              answer(exchange, 200, "application/json", jwks().encode().getBytes(StandardCharsets.UTF_8));
              return;
            }
            HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(mockRoot + exchange.getRequestURI()))
                    .method(
                        exchange.getRequestMethod(),
                        HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
            for (String name : new String[] {"Authorization", "Content-Type", "Accept"}) {
              String value = exchange.getRequestHeaders().getFirst(name);
              if (value != null) {
                request.header(name, value);
              }
            }
            HttpResponse<byte[]> response =
                forward.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            answer(
                exchange,
                response.statusCode(),
                response.headers().firstValue("Content-Type").orElse("application/json"),
                response.body());
          } catch (Exception e) {
            answer(exchange, 502, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8));
          }
        });
    server.start();
    String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/idp";
    return Map.of(
        "qits.ingress.idp.url", base,
        "qits.ingress.idp.issuer", idp.issuer(),
        "quarkus.oidc.auth-server-url", base,
        "quarkus.oidc.token.issuer", idp.issuer());
  }

  private JsonObject jwks() {
    JsonArray keys = new JsonArray();
    for (int i = 0; i < KIDS; i++) {
      keys.add(
          new JsonObject()
              .put("kty", "RSA")
              .put("use", "sig")
              .put("alg", "RS256")
              .put("kid", "cold-" + i)
              .put("n", unsigned(idp.publicKey().getModulus()))
              .put("e", unsigned(idp.publicKey().getPublicExponent())));
    }
    return new JsonObject().put("keys", keys);
  }

  private static String unsigned(BigInteger value) {
    byte[] bytes = value.toByteArray();
    int start = 0;
    while (start < bytes.length - 1 && bytes[start] == 0) {
      start++;
    }
    byte[] out = new byte[bytes.length - start];
    System.arraycopy(bytes, start, out, 0, out.length);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
  }

  private static void answer(HttpExchange exchange, int status, String type, byte[] body)
      throws IOException {
    exchange.getResponseHeaders().set("Content-Type", type);
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      exchange.getResponseBody().write(body);
    }
    exchange.close();
  }

  @Override
  public void inject(TestInjector testInjector) {
    testInjector.injectIntoFields(idp, new TestInjector.MatchesType(MockIdp.class));
  }

  @Override
  public void stop() {
    if (server != null) {
      server.stop(0);
    }
    if (idp != null) {
      idp.close();
    }
  }
}
