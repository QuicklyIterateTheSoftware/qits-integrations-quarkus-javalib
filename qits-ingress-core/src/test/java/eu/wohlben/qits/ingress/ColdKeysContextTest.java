package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Requests that arrive while the gate fetches idp's key set for the first time (qits-3602). They
 * all wait on one fetch, which {@link ColdKeysIdp} holds open for {@value
 * ColdKeysIdp#JWKS_DELAY_MS} ms; each must still continue on its own Vert.x context, or they share
 * the first request's request scope (in a service: its Hibernate session, and a burst of 500s).
 */
@QuarkusTest
@TestProfile(ColdKeysContextTest.ColdGate.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ColdKeysContextTest {

  public static class ColdGate implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("qits.ingress.auth.enabled", "true");
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(new TestResourceEntry(ColdKeysIdp.class));
    }
  }

  private static final int CONCURRENT = 24;

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource("/")
  URL base;

  /** {@value #CONCURRENT} GETs of the probe at once, each answered with its status and body. */
  private List<String> burst(String jwt) throws Exception {
    HttpClient client =
        vertx.createHttpClient(new PoolOptions().setHttp1MaxSize(CONCURRENT));
    try {
      List<Future<String>> answers = new ArrayList<>();
      for (int i = 0; i < CONCURRENT; i++) {
        answers.add(
            client
                .request(
                    new RequestOptions()
                        .setMethod(HttpMethod.GET)
                        .setHost(base.getHost())
                        .setPort(base.getPort())
                        .setURI(ContextProbe.PATH)
                        .putHeader("Authorization", "Bearer " + jwt))
                .compose(HttpClientRequest::send)
                .compose(
                    response ->
                        response.body().map(body -> response.statusCode() + " " + body)));
      }
      Future.join(answers).toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
      return answers.stream().map(Future::result).toList();
    } finally {
      client.close();
    }
  }

  private String jwt() {
    return idp.token().subject("caller").audience("qits-platform").kid(ColdKeysIdp.freshKid()).mint();
  }

  @Test
  @Order(1)
  void concurrentRequestsDuringTheFirstKeyFetchEachContinueOnTheirOwnContext() throws Exception {
    assertEquals(Collections.nCopies(CONCURRENT, "200 own"), burst(jwt()));
  }

  @Test
  @Order(2)
  void theWarmPathContinuesOnItsOwnContextToo() throws Exception {
    assertEquals(Collections.nCopies(CONCURRENT, "200 own"), burst(jwt()));
  }
}
