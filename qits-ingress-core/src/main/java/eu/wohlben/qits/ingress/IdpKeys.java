package eu.wohlben.qits.ingress;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * idp's published signing keys, fetched on demand and held in memory. Ported from the edge's
 * {@code IdpKeys}, without its database copy: a service validates the same keys with its own oidc
 * tenant, so a cold start fetches them anyway.
 *
 * <p>The key set's address is the {@code jwks_uri} of idp's discovery document, moved onto the
 * dial origin, as every quarkus-oidc tenant on the estate reads it. An unknown {@code kid} triggers
 * a refetch at most once per {@link IngressConfig.Idp#jwksRefreshCooldown()}, so made-up kids
 * cannot hammer idp. Concurrent misses share one fetch, but never its callbacks: each caller gets
 * the result on its own Vert.x context (qits-3602).
 */
@ApplicationScoped
public class IdpKeys {

  private static final Logger LOG = Logger.getLogger(IdpKeys.class);

  @Inject Vertx vertx;

  @Inject IngressConfig config;

  @Inject Idp idp;

  private HttpClient client;

  private volatile Map<String, RSAPublicKey> keys = Map.of();

  private volatile long lastFetchMillis;

  private volatile String jwksUri;

  private Future<Map<String, RSAPublicKey>> inFlight;

  @PostConstruct
  void open() {
    client = vertx.createHttpClient();
  }

  /**
   * idp publishes no key with this {@code kid}: a verdict about the token, not an outage. Any other
   * failure of {@link #find} means the key set could not be fetched.
   */
  static final class UnknownKey extends RuntimeException {
    UnknownKey(String kid) {
      super("no published key with kid " + kid, null, false, false);
    }
  }

  /** The key with this {@code kid}, fetching the set once if it is not known yet. */
  public Future<RSAPublicKey> find(String kid) {
    RSAPublicKey known = keys.get(kid);
    if (known != null) {
      return Future.succeededFuture(known);
    }
    return onCallersContext(refresh())
        .compose(
            fetched -> {
              RSAPublicKey key = fetched.get(kid);
              return key != null
                  ? Future.succeededFuture(key)
                  : Future.failedFuture(new UnknownKey(kid));
            });
  }

  /**
   * {@code shared}, completed on the caller's own Vert.x context. A Vert.x future runs its callbacks
   * on the context it was created on, so a fetch shared by concurrent requests would continue every
   * one of them on the first request's duplicated context, and with it in that request's CDI request
   * scope and Hibernate session (qits-3602). Off a Vert.x context it is {@code shared} itself.
   */
  static <T> Future<T> onCallersContext(Future<T> shared) {
    Context caller = Vertx.currentContext();
    if (caller == null) {
      return shared;
    }
    Promise<T> own = Promise.promise();
    shared.onComplete(
        result -> {
          if (Vertx.currentContext() == caller) {
            own.handle(result);
          } else {
            caller.runOnContext(ignored -> own.handle(result));
          }
        });
    return own.future();
  }

  private synchronized Future<Map<String, RSAPublicKey>> refresh() {
    if (inFlight != null) {
      return inFlight;
    }
    if (System.currentTimeMillis() - lastFetchMillis
        < config.idp().jwksRefreshCooldown().toMillis()) {
      return Future.succeededFuture(keys);
    }
    Future<Map<String, RSAPublicKey>> fetch = discoverJwksUri().compose(this::get).map(
        body -> parse(new JsonObject(body)));
    inFlight = fetch;
    fetch.onComplete(
        result -> {
          synchronized (this) {
            inFlight = null;
            lastFetchMillis = System.currentTimeMillis();
          }
          if (result.succeeded()) {
            keys = result.result();
            LOG.debugf("read %d signing keys from %s", keys.size(), jwksUri);
          } else {
            jwksUri = null;
            LOG.warnf("could not read the signing keys of %s: %s", idp.dialBase(), result.cause());
          }
        });
    return fetch;
  }

  private Future<String> discoverJwksUri() {
    String known = jwksUri;
    if (known != null) {
      return Future.succeededFuture(known);
    }
    return get(idp.discoveryUri())
        .map(
            body -> {
              String discovered =
                  onDialOrigin(discovered(new JsonObject(body), idp.issuers()), idp.dialBase());
              jwksUri = discovered;
              return discovered;
            });
  }

  /** The {@code jwks_uri} of a discovery document; a WARN when idp names another issuer. */
  static String discovered(JsonObject document, List<String> issuers) {
    String uri = document.getString("jwks_uri");
    if (uri == null || uri.isBlank()) {
      throw new IllegalArgumentException("idp's discovery document names no jwks_uri");
    }
    String issuer = document.getString("issuer");
    if (issuer != null && !issuers.contains(issuer)) {
      LOG.warnf(
          "idp calls itself %s, but this service accepts only %s: its tokens will be refused",
          issuer, issuers);
    }
    return uri;
  }

  /**
   * The {@code jwks_uri}'s path and query on the dial origin. idp writes the URI for the name it
   * was asked on; the dial address is what this process can reach.
   */
  static String onDialOrigin(String jwksUri, String dialBase) {
    URI jwks = URI.create(jwksUri);
    URI dial = URI.create(dialBase);
    if (jwks.getRawPath() == null || dial.getScheme() == null || dial.getRawAuthority() == null) {
      throw new IllegalArgumentException("idp's jwks_uri is not a usable address: " + jwksUri);
    }
    return dial.getScheme()
        + "://"
        + dial.getRawAuthority()
        + jwks.getRawPath()
        + (jwks.getRawQuery() == null ? "" : "?" + jwks.getRawQuery());
  }

  private Future<String> get(String uri) {
    long timeout = config.idp().callTimeout().toMillis();
    RequestOptions options =
        new RequestOptions()
            .setMethod(HttpMethod.GET)
            .setAbsoluteURI(uri)
            .setConnectTimeout(timeout)
            .setTimeout(timeout);
    return client
        .request(options)
        .compose(HttpClientRequest::send)
        .compose(
            response ->
                response.statusCode() == 200
                    ? response.body().map(Object::toString)
                    : Future.failedFuture(uri + " answered " + response.statusCode()));
  }

  /** The RSA keys of a JWKS document by {@code kid}; other key types are skipped. */
  static Map<String, RSAPublicKey> parse(JsonObject document) {
    Map<String, RSAPublicKey> parsed = new LinkedHashMap<>();
    JsonArray keys = document.getJsonArray("keys");
    if (keys == null) {
      throw new IllegalArgumentException("a JWKS document has a `keys` array");
    }
    for (int i = 0; i < keys.size(); i++) {
      JsonObject jwk = keys.getJsonObject(i);
      String kid = jwk.getString("kid");
      if (kid == null || !"RSA".equals(jwk.getString("kty"))) {
        continue;
      }
      parsed.put(kid, rsa(jwk.getString("n"), jwk.getString("e")));
    }
    return Map.copyOf(parsed);
  }

  private static RSAPublicKey rsa(String modulus, String exponent) {
    try {
      RSAPublicKeySpec spec =
          new RSAPublicKeySpec(
              new BigInteger(1, Base64.getUrlDecoder().decode(modulus)),
              new BigInteger(1, Base64.getUrlDecoder().decode(exponent)));
      return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new IllegalArgumentException("a published key is not a usable RSA key", e);
    }
  }
}
