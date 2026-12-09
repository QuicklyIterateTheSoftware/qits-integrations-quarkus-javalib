package eu.wohlben.qits.ingress;

import io.vertx.core.Future;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * The credential normaliser and the docker realm, ported from the edge's {@code EdgeAuth}.
 *
 * <p>A request may carry any of these, and an accepted one leaves here as {@code Authorization:
 * Bearer <JWT>}, so the service's own oidc tenant and {@code @RolesAllowed} stay as they are:
 *
 * <ul>
 *   <li><b>Bearer JWT</b>: checked offline against idp's published keys ({@link IdpKeys}): issuer,
 *       expiry, audience, signature.
 *   <li><b>Basic {@code <client id>:<secret>}</b> (maven, npm, git): spent at idp with a {@code
 *       client_credentials} grant, and the minted JWT replaces the pair. The secret stops here.
 *       Cached by a SHA-256 of the credential for at most {@link IngressConfig.Auth#basicCacheTtl()}
 *       and never past the token's own life less {@link #TOKEN_MARGIN_MS}. Refusals are not cached:
 *       a rotated secret must work the moment it is right.
 *   <li><b>{@code qits_tok_}</b> as a Basic password or a Bearer: introspected at idp with the
 *       service's own client; the JWT it stands for replaces it. Cached for {@link
 *       IngressConfig.Auth#tokenCacheTtl()}, refusals included: a token is never fixed in place, so
 *       caching a no costs nothing and stops a revoked token in a CI config from hammering idp.
 *   <li><b>Basic {@code oauth2:<JWT>}</b> (git's credential helper): checked offline like a Bearer
 *       and moved into {@code Bearer}.
 * </ul>
 *
 * <p>Only the audience {@link IngressConfig.Auth#audience()} opens anything. An idp that cannot be
 * reached is a 503 ({@link IdpUnreachable}), never a 401: git's credential helper erases a stored
 * credential on a 401.
 *
 * <h2>The docker realm</h2>
 *
 * <p>{@code docker login} stores a password and resends it forever, while an idp token lives a few
 * minutes. So a refusal names a realm ({@code https://<host>/token}); docker fetches a token there
 * with Basic and retries with it ({@link #token}). The realm accepts a client id and secret, a
 * {@code qits_tok_} password and {@code oauth2:<JWT>}, and answers {@code {token, access_token,
 * expires_in, issued_at}}. docker's {@code service} and {@code scope} parameters are read and
 * dropped: the permission is the audience the token carries.
 */
@ApplicationScoped
public class Credentials {

  private static final Logger LOG = Logger.getLogger(Credentials.class);

  /** The realm's path. Fixed: it is baked into every challenge, so no client is told it twice. */
  public static final String TOKEN_PATH = "/token";

  static final String WWW_AUTHENTICATE = "WWW-Authenticate";

  private static final String BEARER = "bearer ";
  private static final String BASIC = "basic ";

  /** The role idp mints for the platform's own services, and only for them. */
  static final String SYSTEM_ROLE = "qits:system";

  /** The reason given when no credential was presented. It is the one challenge without error. */
  static final String NO_CREDENTIAL = "no bearer token";

  /** The reason every idp refusal of a token is given, whatever idp's own status was. */
  static final String TOKEN_REFUSED = "the identity provider refused this token";

  /** The reason the realm gives every {@code oauth2:<JWT>} that fails the offline check. */
  static final String JWT_REFUSED = "the token is not valid";

  /** The reason every token is given while the service holds no client to introspect with. */
  static final String TOKEN_UNCHECKABLE = "this service cannot introspect tokens";

  /**
   * How close to its own expiry a cached token stops being worth forwarding. It is validated again
   * a moment later by the service's oidc tenant, against that clock; sixty seconds covers the gap.
   */
  static final long TOKEN_MARGIN_MS = 60_000;

  @Inject IngressConfig config;

  @Inject Idp idp;

  @Inject IdpKeys keys;

  @Inject IdpCalls calls;

  /** Credential fingerprint to what idp said about it. Bounded and least-recently-used. */
  private Map<String, Validated> validated;

  /** Token fingerprint to what idp said about it, refusals included. Bounded likewise. */
  private Map<String, Introspected> tokens;

  @PostConstruct
  void open() {
    validated = lru(config.auth().basicCacheSize());
    tokens = lru(config.auth().tokenCacheSize());
  }

  /**
   * A bounded, synchronized, least-recently-used map. The key comes from a caller, so an unbounded
   * map would be a caller-sized allocation.
   */
  private static <V> Map<String, V> lru(int capacity) {
    return Collections.synchronizedMap(
        new LinkedHashMap<>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
            return size() > capacity;
          }
        });
  }

  /**
   * A client id and secret idp accepted: the minted token, its audiences and when this belief
   * stops. The token is held because it is what goes out; a hit with only a verdict would forward
   * nothing. In memory only, never logged.
   */
  private record Validated(JsonArray audiences, String token, long expiresAtMillis) {}

  /**
   * What idp said about one opaque token: the JWT it stands for, or a refusal.
   *
   * @param tokenExpiresAtMillis the JWT's own {@code exp}, which the realm reports as what is left
   */
  private record Introspected(
      JsonArray audiences,
      String accessToken,
      long tokenExpiresAtMillis,
      long expiresAtMillis,
      String refusal) {

    static Introspected refused(String reason, long untilMillis) {
      return new Introspected(null, null, 0, untilMillis, reason);
    }
  }

  /**
   * idp could not be reached: the network, not a verdict. Answered 503 with {@code Retry-After},
   * never 401, and never a pass.
   */
  static final class IdpUnreachable extends RuntimeException {
    IdpUnreachable(String endpoint, Throwable cause) {
      super(endpoint + " could not be reached: " + cause, cause);
    }
  }

  /** Whether this request is docker fetching a token. */
  static boolean isTokenRequest(HttpServerRequest request) {
    return TOKEN_PATH.equals(request.path())
        && (request.method() == HttpMethod.GET || request.method() == HttpMethod.POST);
  }

  /** Whether the request carries a Bearer or a Basic credential at all, whatever it says. */
  static boolean carriesCredential(HttpServerRequest request) {
    String header = request.getHeader(HttpHeaders.AUTHORIZATION);
    if (header == null) {
      return false;
    }
    String scheme = header.toLowerCase(Locale.ROOT);
    return scheme.startsWith(BEARER) || scheme.startsWith(BASIC);
  }

  /**
   * Whether this {@code Authorization} value, as PRESENTED, is a Bearer JWT whose roles include
   * {@link #SYSTEM_ROLE}. It reads claims without a key, so it is asked only of a request {@link
   * #check} already accepted. A Basic pair and a {@code qits_tok_} value are never service bearers,
   * whatever JWT idp handed back for them: an agent's token is not a service's statement about
   * itself.
   */
  static boolean isServiceBearer(String authorization) {
    if (authorization == null || !authorization.toLowerCase(Locale.ROOT).startsWith(BEARER)) {
      return false;
    }
    String presented = authorization.substring(BEARER.length()).trim();
    if (TokenValue.isToken(presented)) {
      return false;
    }
    try {
      return SignedJwt.parse(presented).roles().contains(SYSTEM_ROLE);
    } catch (RuntimeException unreadable) {
      return false;
    }
  }

  /**
   * Check the presented credential and, when it is good, rewrite it on the request as the Bearer
   * JWT it stands for.
   *
   * @return null when accepted, the reason otherwise; a failed future carrying {@link
   *     IdpUnreachable} when idp could not be asked
   */
  public Future<String> check(HttpServerRequest request) {
    String header = request.getHeader(HttpHeaders.AUTHORIZATION);
    if (header != null && header.toLowerCase(Locale.ROOT).startsWith(BASIC)) {
      String credential = header.substring(BASIC.length()).trim();
      String opaque = TokenValue.fromBasic(credential);
      if (opaque != null) {
        // Looked for FIRST, so a token is never spent as a client secret nor parsed as a JWT.
        return checkToken(request, opaque);
      }
      String jwt = oauth2Token(credential);
      if (jwt != null) {
        return checkBearer(jwt)
            .map(
                problem -> {
                  if (problem == null) {
                    request.headers().set(HttpHeaders.AUTHORIZATION, "Bearer " + jwt);
                  }
                  return problem;
                });
      }
      return checkBasic(request, credential);
    }
    if (header == null || !header.toLowerCase(Locale.ROOT).startsWith(BEARER)) {
      return Future.succeededFuture(NO_CREDENTIAL);
    }
    String presented = header.substring(BEARER.length()).trim();
    if (TokenValue.isToken(presented)) {
      return checkToken(request, presented);
    }
    return checkBearer(presented);
  }

  /** Validate a JWT offline: claims first, so a made-up kid cannot force a key fetch. */
  private Future<String> checkBearer(String compact) {
    SignedJwt jwt;
    try {
      jwt = SignedJwt.parse(compact);
    } catch (IllegalArgumentException e) {
      return Future.succeededFuture(e.getMessage());
    }
    String problem =
        jwt.problem(
            idp.issuers(), config.auth().audience(), Instant.now(), config.auth().clockSkewSeconds());
    if (problem != null) {
      return Future.succeededFuture(problem);
    }
    return keys.find(jwt.kid())
        .map(key -> jwt.signatureMatches(key) ? null : "the token's signature does not verify")
        .recover(failure -> keyFailure(failure, failure.getMessage()));
  }

  /**
   * A failed key lookup: an unknown {@code kid} is a refusal with {@code reason}; anything else is
   * the key set not reaching this process, which is {@link IdpUnreachable}.
   */
  private Future<String> keyFailure(Throwable failure, String reason) {
    if (failure instanceof IdpKeys.UnknownKey) {
      return Future.succeededFuture(reason);
    }
    return Future.failedFuture(new IdpUnreachable(idp.discoveryUri(), failure));
  }

  /**
   * The JWT inside git's {@code oauth2:<JWT>} Basic pair, or null. The {@code oauth2} user says
   * the password is already an access token, not a client secret.
   */
  static String oauth2Token(String credential) {
    if (credential == null || credential.isBlank()) {
      return null;
    }
    try {
      String decoded = new String(Base64.getDecoder().decode(credential), StandardCharsets.UTF_8);
      return decoded.startsWith("oauth2:") && decoded.length() > "oauth2:".length()
          ? decoded.substring("oauth2:".length())
          : null;
    } catch (IllegalArgumentException invalidBase64) {
      return null;
    }
  }

  /**
   * A client id and secret: cached belief first, then idp. The verdict and the rewrite are one
   * step, so there is no way to accept a pair without replacing it.
   */
  private Future<String> checkBasic(HttpServerRequest request, String credential) {
    if (!isClientCredentials(credential)) {
      // Refused without a call: there is nothing to ask idp, and asking would hold the client for
      // the whole patience window during an idp outage.
      return Future.succeededFuture("the credential is not a client id and a secret");
    }
    String fingerprint = fingerprint(credential);
    Validated known = validated.get(fingerprint);
    if (known != null) {
      if (known.expiresAtMillis() > System.currentTimeMillis()) {
        return Future.succeededFuture(forward(request, known.audiences(), known.token()));
      }
      validated.remove(fingerprint, known);
    }
    String endpoint = idp.tokenEndpoint();
    return calls
        .grant("Basic " + credential)
        .recover(failure -> Future.failedFuture(new IdpUnreachable(endpoint, failure)))
        .compose(
            grant -> {
              if (grant.status() != 200) {
                return Future.succeededFuture("the identity provider refused these credentials");
              }
              String issued;
              SignedJwt minted;
              try {
                issued = new JsonObject(grant.body()).getString("access_token");
                minted = SignedJwt.parse(issued);
              } catch (RuntimeException e) {
                return Future.succeededFuture("the identity provider issued no usable token");
              }
              String problem =
                  minted.problem(idp.issuers(), Instant.now(), config.auth().clockSkewSeconds());
              if (problem != null) {
                return Future.succeededFuture(problem);
              }
              // The same signature check a presented Bearer gets: a credential never buys more
              // than the token it stands for.
              return keys.find(minted.kid())
                  .map(
                      key -> {
                        if (!minted.signatureMatches(key)) {
                          return "the minted token's signature does not verify";
                        }
                        Validated fresh =
                            new Validated(
                                minted.audiences(),
                                issued,
                                believeUntil(
                                    System.currentTimeMillis(),
                                    config.auth().basicCacheTtl().toMillis(),
                                    minted.expiry(),
                                    TOKEN_MARGIN_MS));
                        validated.put(fingerprint, fresh);
                        return forward(request, fresh.audiences(), fresh.token());
                      })
                  .recover(
                      failure ->
                          keyFailure(failure, "the minted token's signing key is not published"));
            });
  }

  /** An opaque token: idp's cached answer, and the rewrite when it is yes. */
  private Future<String> checkToken(HttpServerRequest request, String token) {
    return introspectToken(token)
        .map(
            known ->
                known.refusal() != null
                    ? known.refusal()
                    : forward(request, known.audiences(), known.accessToken()));
  }

  /**
   * idp's answer about one token, cached; shared by the gate and the realm. Only idp's own no is
   * cached as a refusal. A 200 whose JWT does not hold up here is refused and NOT written down: it
   * is a fault between two processes, and a fault is asked about again.
   */
  private Future<Introspected> introspectToken(String token) {
    String fingerprint = fingerprint(token);
    Introspected known = tokens.get(fingerprint);
    if (known != null) {
      if (known.expiresAtMillis() > System.currentTimeMillis()) {
        return Future.succeededFuture(known);
      }
      tokens.remove(fingerprint, known);
    }
    if (!calls.canIntrospect()) {
      return Future.succeededFuture(Introspected.refused(TOKEN_UNCHECKABLE, 0));
    }
    String endpoint = idp.tokenIntrospectionEndpoint();
    long ttl = config.auth().tokenCacheTtl().toMillis();
    return calls
        .introspectToken(token)
        .recover(failure -> Future.failedFuture(new IdpUnreachable(endpoint, failure)))
        .compose(
            answer -> {
              if (answer.status() != 200) {
                Introspected refused =
                    Introspected.refused(TOKEN_REFUSED, System.currentTimeMillis() + ttl);
                tokens.put(fingerprint, refused);
                return Future.succeededFuture(refused);
              }
              String issued;
              long expiresIn;
              SignedJwt minted;
              try {
                JsonObject body = new JsonObject(answer.body());
                issued = body.getString("accessToken");
                Number life = body.getNumber("expiresIn");
                expiresIn = life == null ? 0 : life.longValue();
                minted = SignedJwt.parse(issued);
              } catch (RuntimeException e) {
                return Future.succeededFuture(
                    Introspected.refused("the identity provider issued no usable token", 0));
              }
              String problem =
                  minted.problem(idp.issuers(), Instant.now(), config.auth().clockSkewSeconds());
              if (problem != null) {
                return Future.succeededFuture(Introspected.refused(problem, 0));
              }
              return keys.find(minted.kid())
                  .map(
                      key -> {
                        if (!minted.signatureMatches(key)) {
                          return Introspected.refused(
                              "the minted token's signature does not verify", 0);
                        }
                        long now = System.currentTimeMillis();
                        Introspected fresh =
                            new Introspected(
                                minted.audiences(),
                                issued,
                                minted.expiry().toEpochMilli(),
                                tokenBelieveUntil(now, ttl, expiresIn, TOKEN_MARGIN_MS),
                                null);
                        tokens.put(fingerprint, fresh);
                        return fresh;
                      })
                  .recover(
                      failure ->
                          keyFailure(failure, "the minted token's signing key is not published")
                              .map(reason -> Introspected.refused(reason, 0)));
            });
  }

  /**
   * When to stop believing idp's yes about a token: its {@code expiresIn} less the margin, capped
   * by the TTL. Fed from the answer's relative lifetime, so it holds against a clock that disagrees
   * with idp's.
   */
  static long tokenBelieveUntil(long now, long ttlMs, long expiresInSeconds, long marginMs) {
    return believeUntil(
        now, ttlMs, Instant.ofEpochMilli(now + Math.max(0, expiresInSeconds) * 1000), marginMs);
  }

  /** The audience verdict and, when it is yes, the JWT written onto the request. */
  private String forward(HttpServerRequest request, JsonArray carried, String jwt) {
    String problem = refusalFor(carried, config.auth().audience());
    if (problem == null) {
      request.headers().set(HttpHeaders.AUTHORIZATION, "Bearer " + jwt);
    }
    return problem;
  }

  /** null when the audiences name {@code audience}, the reason when they do not. */
  static String refusalFor(JsonArray carried, String audience) {
    return carried.contains(audience) ? null : "the credential is not for " + audience;
  }

  /**
   * When to stop believing a credential: the token's remaining life less the margin, capped by the
   * TTL, never negative. A token already inside the margin gives an entry that has run out, so the
   * credential is spent again next time.
   */
  static long believeUntil(long now, long ttlMs, Instant tokenExpiry, long marginMs) {
    long usableMs = tokenExpiry == null ? 0 : tokenExpiry.toEpochMilli() - now - marginMs;
    return now + Math.max(0, Math.min(ttlMs, usableMs));
  }

  /**
   * Whether this is base64 of {@code <client id>:<secret>}: the shape, nothing about whether idp
   * knows it. The pair is decoded here and nowhere else, and never logged or stored.
   */
  static boolean isClientCredentials(String credential) {
    if (credential == null || credential.isBlank()) {
      return false;
    }
    String decoded;
    try {
      decoded = new String(Base64.getDecoder().decode(credential), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException notBase64) {
      return false;
    }
    int colon = decoded.indexOf(':');
    return colon > 0 && colon < decoded.length() - 1;
  }

  /** A credential as a cache key: SHA-256, so the secret is never a map key or a log line. */
  static String fingerprint(String credential) {
    try {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(
              MessageDigest.getInstance("SHA-256")
                  .digest(credential.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not usable in this JVM", e);
    }
  }

  /**
   * The 401 for a caller without a good credential: the Distribution spec's error envelope and the
   * challenges.
   *
   * <p>With the docker realm on, two challenges, in this order: {@code Bearer realm="https://<host>
   * /token",service="<host>"} FIRST, because docker and containerd act on the first scheme they
   * know; then {@code Basic}, because maven's resolver only spends configured credentials against a
   * scheme it implements. With the realm off, the Bearer challenge names the host as its realm.
   */
  public void challenge(HttpServerRequest request, String reason) {
    String authority = authority(request);
    LOG.debugf("401 on %s%s: %s", authority, request.path(), reason);
    // qits-public's name is never a realm: no client is sent there to log in (qits-3523).
    boolean onPublicHost = PlatformHosts.isPublic(Sessions.bare(authority), idp.domain());
    if (onPublicHost) {
      authority = "qits";
    }
    String bearer =
        config.dockerRealm() && !onPublicHost
            ? bearerChallenge(scheme(request), authority, reason)
            : plainBearerChallenge(authority, reason);
    var response = request.response().setStatusCode(401);
    // add, not put: two headers of one name.
    response.headers().add(WWW_AUTHENTICATE, bearer).add(WWW_AUTHENTICATE, basicChallenge(authority));
    response
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .end(dockerErrors("UNAUTHORIZED", "authentication required").encode());
  }

  /** The 503 for a credential idp could not vouch for. No challenge: the credential may be fine. */
  public void unavailable(HttpServerRequest request) {
    request
        .response()
        .setStatusCode(503)
        .putHeader(HttpHeaders.RETRY_AFTER, "1")
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .end(dockerErrors("UNAVAILABLE", "the identity provider could not be reached").encode());
  }

  /**
   * The realm challenge. {@code error="invalid_token"} only when a credential WAS presented: it
   * tells docker to fetch a new token rather than give up, and confuses clients on a first request.
   */
  static String bearerChallenge(String scheme, String authority, String reason) {
    String challenge =
        "Bearer realm=\""
            + scheme
            + "://"
            + authority
            + TOKEN_PATH
            + "\",service=\""
            + authority
            + "\"";
    return NO_CREDENTIAL.equals(reason) ? challenge : challenge + ",error=\"invalid_token\"";
  }

  /** The Bearer challenge of a service without the realm. */
  static String plainBearerChallenge(String authority, String reason) {
    String challenge = "Bearer realm=\"" + authority + "\"";
    return NO_CREDENTIAL.equals(reason) ? challenge : challenge + ",error=\"invalid_token\"";
  }

  /** The Basic challenge: the same authority the Bearer challenge serves. */
  static String basicChallenge(String authority) {
    return "Basic realm=\"" + authority + "\"";
  }

  /**
   * The realm: Basic in, a docker-shaped token out. Every arm ends a response, because docker has
   * no timeout of its own on a realm call.
   */
  public void token(HttpServerRequest request) {
    String basic = request.getHeader(HttpHeaders.AUTHORIZATION);
    if (basic == null || !basic.toLowerCase(Locale.ROOT).startsWith(BASIC)) {
      // Basic, not Bearer: this endpoint sells bearer tokens, so asking for one here would loop.
      tokenChallenge(request, "client credentials required");
      return;
    }
    String credential = basic.substring(BASIC.length()).trim();
    String opaque = TokenValue.fromBasic(credential);
    if (opaque != null) {
      realmToken(request, opaque);
      return;
    }
    String jwt = oauth2Token(credential);
    if (jwt != null) {
      realmJwt(request, jwt);
      return;
    }
    if (!isClientCredentials(credential)) {
      tokenChallenge(request, "client credentials required");
      return;
    }
    LOG.debugf(
        "token request for service=%s scope=%s",
        request.getParam("service"), request.getParam("scope"));
    calls
        .grant(basic)
        .onSuccess(answer -> relay(request, answer))
        .onFailure(failure -> realmUnavailable(request));
  }

  /**
   * The realm's answer to a {@code qits_tok_} password: the JWT it stands for, with {@code
   * expires_in} as what that JWT has LEFT, so docker comes back here when it runs out.
   */
  private void realmToken(HttpServerRequest request, String token) {
    introspectToken(token)
        .onSuccess(
            known -> {
              if (known.refusal() != null) {
                LOG.debugf("the realm refused a token: %s", known.refusal());
                realmRefused(request, TOKEN_REFUSED);
                return;
              }
              long remaining =
                  Math.max(0, (known.tokenExpiresAtMillis() - System.currentTimeMillis()) / 1000);
              issue(request, known.accessToken(), remaining);
            })
        .onFailure(
            failure -> {
              LOG.warnf("the realm could not introspect a token: %s", failure.getMessage());
              realmUnavailable(request);
            });
  }

  /** The realm's answer to {@code oauth2:<JWT>}: the same JWT once it passes the offline check. */
  private void realmJwt(HttpServerRequest request, String jwt) {
    checkBearer(jwt)
        .onSuccess(
            problem -> {
              if (problem != null) {
                LOG.debugf("the realm refused a JWT: %s", problem);
                realmRefused(request, JWT_REFUSED);
                return;
              }
              Instant expiry = SignedJwt.parse(jwt).expiry();
              long remaining =
                  Math.max(0, expiry.getEpochSecond() - Instant.now().getEpochSecond());
              issue(request, jwt, remaining);
            })
        .onFailure(
            failure -> {
              LOG.warnf("the realm could not check a JWT: %s", failure.getMessage());
              realmUnavailable(request);
            });
  }

  private static void realmUnavailable(HttpServerRequest request) {
    request
        .response()
        .setStatusCode(502)
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .end(dockerErrors("UNAVAILABLE", "the identity provider could not be reached").encode());
  }

  private static void realmRefused(HttpServerRequest request, String message) {
    request
        .response()
        .setStatusCode(401)
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .end(dockerErrors("UNAUTHORIZED", message).encode());
  }

  /** The realm's 401: Basic ALONE, since naming Bearer here would point back at this endpoint. */
  private static void tokenChallenge(HttpServerRequest request, String message) {
    request
        .response()
        .setStatusCode(401)
        .putHeader(WWW_AUTHENTICATE, basicChallenge(authority(request)))
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .end(dockerErrors("UNAUTHORIZED", message).encode());
  }

  /** idp's RFC 6749 token response, redressed as the Distribution spec's. */
  private static void relay(HttpServerRequest request, IdpCalls.Answer answer) {
    if (answer.status() != 200) {
      LOG.debugf("idp refused a token request with %d", answer.status());
      realmRefused(request, "the identity provider refused these credentials");
      return;
    }
    JsonObject issued;
    try {
      issued = new JsonObject(answer.body());
    } catch (RuntimeException notJson) {
      realmUnavailable(request);
      return;
    }
    issue(request, issued.getString("access_token"), issued.getValue("expires_in"));
  }

  /** {@code token} and {@code access_token} carry the same JWT: clients differ about which. */
  private static void issue(HttpServerRequest request, String accessToken, Object expiresIn) {
    JsonObject dockerToken = new JsonObject();
    dockerToken.put("token", accessToken);
    dockerToken.put("access_token", accessToken);
    dockerToken.put("expires_in", expiresIn);
    dockerToken.put("issued_at", Instant.now().toString());
    request
        .response()
        .setStatusCode(200)
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        .end(dockerToken.encode());
  }

  static JsonObject dockerErrors(String code, String message) {
    return new JsonObject()
        .put(
            "errors",
            new JsonArray()
                .add(new JsonObject().put("code", code).put("message", message).putNull("detail")));
  }

  /**
   * The name the client asked for, port included, filtered to host-name characters. It is echoed
   * into {@code WWW-Authenticate}, and a Host holding a quote would let a caller write its own
   * realm.
   */
  static String authority(HttpServerRequest request) {
    String host = request.getHeader(HttpHeaders.HOST);
    if (host == null && request.authority() != null) {
      host = request.authority().toString();
    }
    return safeAuthority(host);
  }

  /** The host-name charset and nothing else. */
  static String safeAuthority(String host) {
    if (host == null) {
      return "";
    }
    StringBuilder safe = new StringBuilder(host.length());
    for (int i = 0; i < host.length(); i++) {
      char c = host.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '-'
              || c == ':';
      if (ok) {
        safe.append(c);
      }
    }
    return safe.toString();
  }

  /**
   * The realm's scheme. {@code https} on TLS, and for every name under the domain: such a name is
   * only ever served over TLS to a client, also when an edge hands the request to the plain port.
   * Proxy headers are never read; this module turns their forwarding off.
   */
  String scheme(HttpServerRequest request) {
    if (request.isSSL()) {
      return "https";
    }
    String domain = idp.domain();
    String host = Sessions.authority(authority(request));
    if (!domain.isEmpty() && host != null) {
      String bare = host.contains(":") ? host.substring(0, host.indexOf(':')) : host;
      if (bare.equals(domain) || bare.endsWith("." + domain)) {
        return "https";
      }
    }
    return request.scheme() == null ? "http" : request.scheme();
  }
}
