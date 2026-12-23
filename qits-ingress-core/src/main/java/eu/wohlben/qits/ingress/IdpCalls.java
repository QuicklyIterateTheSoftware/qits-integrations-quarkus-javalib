package eu.wohlben.qits.ingress;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * Every call this module makes to idp that is not a key fetch: the {@code client_credentials}
 * grant, token introspection and session introspection. Ported from the edge's {@code IdpGrants}
 * and {@code IdpIntrospection}, with their patience.
 *
 * <p><b>Patience.</b> idp is redeployed like any other container, and for a few seconds its name
 * refuses, drops or accepts and never answers. Each attempt is bounded by {@link
 * IngressConfig.Idp#callTimeout()}, connection included, and connection failures are retried with a
 * doubling backoff until {@link IngressConfig.Idp#retryWindow()} runs out. An ANSWER is never
 * retried: idp saying no is idp deciding.
 *
 * <p><b>Introspection uses the service's own client</b> ({@code QITS_RESOURCE_IDP_CLIENT_ID} and
 * {@code _SECRET}). That is what makes introspection a privilege rather than an oracle. Without it
 * {@link #canIntrospect()} is false and the callers decide what that means: every token is refused,
 * and the session gate refuses to start.
 */
@ApplicationScoped
public class IdpCalls {

  private static final Logger LOG = Logger.getLogger(IdpCalls.class);

  /** The first wait between two attempts. It doubles from here. */
  static final long FIRST_BACKOFF_MS = 200;

  /** The longest wait between two attempts. */
  static final long BACKOFF_CAP_MS = 2000;

  /** What idp answered, whatever its status. An unreachable idp is a failed future instead. */
  public record Answer(int status, String body) {}

  @Inject Vertx vertx;

  @Inject IngressConfig config;

  @Inject Idp idp;

  private HttpClient client;

  /** {@code Basic <id>:<secret>} of the service's own client; null when unset. */
  private String ownCredential;

  @PostConstruct
  void open() {
    client = vertx.createHttpClient();
    ownCredential =
        basicAuthorization(
            config.idp().clientId().orElse(null), config.idp().clientSecret().orElse(null));
  }

  /**
   * {@code Basic base64(<id>:<secret>)}, or null when either half is missing or blank: a half
   * credential is no credential.
   */
  static String basicAuthorization(String clientId, String clientSecret) {
    if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
      return null;
    }
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
  }

  /** Whether the service holds a client of its own to introspect with. */
  public boolean canIntrospect() {
    return ownCredential != null;
  }

  /**
   * Spend a caller's Basic credential at idp's token endpoint. NO {@code audience} parameter: idp
   * then grants the client's whole allowed list, and the audience is checked on the way back, where
   * the reason for a refusal is known.
   *
   * @param authorization the caller's {@code Authorization} value, relayed verbatim
   */
  public Future<Answer> grant(String authorization) {
    return patiently(
        idp.tokenEndpoint(),
        () ->
            post(
                idp.tokenEndpoint(),
                authorization,
                "application/x-www-form-urlencoded",
                "grant_type=client_credentials"));
  }

  /** Ask idp's token introspection about one {@code qits_tok_} value. */
  public Future<Answer> introspectToken(String token) {
    return introspect(idp.tokenIntrospectionEndpoint(), token);
  }

  /** Ask idp's session introspection about one cookie value. */
  public Future<Answer> introspectSession(String cookie) {
    return introspect(idp.sessionIntrospectionEndpoint(), cookie);
  }

  private Future<Answer> introspect(String endpoint, String value) {
    if (ownCredential == null) {
      return Future.failedFuture(
          new IllegalStateException("this service holds no idp client to introspect with"));
    }
    String body = new JsonObject().put("token", value).encode();
    return patiently(endpoint, () -> post(endpoint, ownCredential, "application/json", body));
  }

  private Future<Answer> patiently(String endpoint, Supplier<Future<Answer>> call) {
    // A client secret, a session cookie or a token never goes to a public host (qits-5005). A
    // redirect is not followed (Vert.x' default), so this is the only place it could.
    if (PublicHosts.isPublicAddress(endpoint, idp.domain())) {
      return Future.failedFuture(
          new IllegalStateException("a public host gets no platform credential"));
    }
    long deadline = System.currentTimeMillis() + config.idp().retryWindow().toMillis();
    return attempt(endpoint, call, deadline, 0);
  }

  private Future<Answer> attempt(
      String endpoint, Supplier<Future<Answer>> call, long deadlineMillis, int made) {
    return call.get()
        .recover(
            failure -> {
              long backoff = backoffMs(made);
              if (!connectionClassed(failure)
                  || System.currentTimeMillis() + backoff >= deadlineMillis) {
                LOG.warnf("could not reach %s: %s", endpoint, failure.toString());
                return Future.failedFuture(failure);
              }
              LOG.debugf(
                  "%s did not answer (%s); trying again in %dms", endpoint, failure, backoff);
              Promise<Answer> next = Promise.promise();
              vertx.setTimer(
                  backoff, id -> attempt(endpoint, call, deadlineMillis, made + 1).onComplete(next));
              return next.future();
            });
  }

  private Future<Answer> post(
      String endpoint, String authorization, String contentType, String body) {
    long timeout = config.idp().callTimeout().toMillis();
    RequestOptions options =
        new RequestOptions()
            .setMethod(HttpMethod.POST)
            .setAbsoluteURI(endpoint)
            // Both halves: the connect timeout bounds a dropped SYN, the request timeout a
            // connection that was accepted and is never answered.
            .setConnectTimeout(timeout)
            .setTimeout(timeout);
    return client
        .request(options)
        .compose(
            request -> {
              request.putHeader(HttpHeaders.AUTHORIZATION, authorization);
              request.putHeader(HttpHeaders.CONTENT_TYPE, contentType);
              request.putHeader(HttpHeaders.ACCEPT, "application/json");
              return request.send(body);
            })
        .compose(
            response ->
                response.body().map(answer -> new Answer(response.statusCode(), answer.toString())));
  }

  /** {@link #FIRST_BACKOFF_MS} doubling to {@link #BACKOFF_CAP_MS}. */
  static long backoffMs(int attemptsMade) {
    long backoff = FIRST_BACKOFF_MS << Math.min(attemptsMade, 16);
    return Math.min(backoff, BACKOFF_CAP_MS);
  }

  /**
   * Whether this failure is the network rather than an answer: refused, unresolved, dropped, closed
   * or silent. Those are the shapes a redeploying container takes, and each is safe to repeat.
   */
  static boolean connectionClassed(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof IOException || cause instanceof TimeoutException) {
        return true;
      }
      String message = cause.getMessage();
      if (message != null) {
        String said = message.toLowerCase(Locale.ROOT);
        // Vert.x reports these as a plain VertxException with no cause.
        if (said.contains("connection was closed")
            || said.contains("connection reset")
            || said.contains("timeout")) {
          return true;
        }
      }
      if (cause.getCause() == cause) {
        return false;
      }
    }
    return false;
  }
}
