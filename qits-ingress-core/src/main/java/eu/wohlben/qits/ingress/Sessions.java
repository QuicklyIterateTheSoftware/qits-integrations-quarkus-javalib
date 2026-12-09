package eu.wohlben.qits.ingress;

import io.vertx.core.Future;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * The browser session gate, ported from the edge's {@code EdgeSessions}, plus the domain rules CORS
 * and the WebSocket subprotocol share.
 *
 * <p>idp sets the opaque {@code qits-session} cookie with {@code Domain=<QITS_DOMAIN>}, so every
 * service host receives it. On a session path a request without a credential passes when idp's
 * session introspection says the cookie is live. <b>The session is a gate only</b>: it writes no
 * identity, and the service's own checks still decide what the page may show.
 *
 * <p>Introspection uses the service's own idp client. Answers are cached for {@link
 * IngressConfig.Sessions#cacheTtl()}; while idp cannot be reached, a cached session still answers
 * for {@link IngressConfig.Sessions#staleGrace()} more. An unknown cookie is never remembered.
 *
 * <p>Without a usable session, a navigation gets a 302 to idp's login page with {@code return_host}
 * and {@code return_path}; anything else gets a 401 that names the login page. The return host is
 * the requested name only when it is under the domain; the path is only ever a path on that host.
 */
@ApplicationScoped
public class Sessions {

  private static final Logger LOG = Logger.getLogger(Sessions.class);

  static final String FETCH_MODE = "Sec-Fetch-Mode";

  /** How many labels a browser return host may have left of the domain. */
  static final int RETURN_HOST_LABELS = 3;

  @Inject IngressConfig config;

  @Inject Idp idp;

  @Inject IdpCalls calls;

  private Map<String, Cached> sessions;

  /** What idp said about one live session. Read for its expiry only; no identity is written. */
  public record Session(String userId, long expiresAtMillis) {}

  private record Cached(Session session, long freshUntilMillis) {}

  @PostConstruct
  void open() {
    int capacity = config.sessions().cacheSize();
    sessions =
        Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
              @Override
              protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
                return size() > capacity;
              }
            });
  }

  /** The session cookie's value on this request, or null. */
  public String cookie(HttpServerRequest request) {
    return cookieValue(request.getHeader("Cookie"), config.sessions().cookieName());
  }

  /** One cookie's value out of a {@code Cookie} header, unquoted; null when absent or empty. */
  static String cookieValue(String header, String name) {
    if (header == null || name == null) {
      return null;
    }
    for (String pair : header.split(";")) {
      int equals = pair.indexOf('=');
      if (equals <= 0 || !pair.substring(0, equals).strip().equals(name)) {
        continue;
      }
      String value = pair.substring(equals + 1).strip();
      if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
        value = value.substring(1, value.length() - 1);
      }
      return value.isEmpty() ? null : value;
    }
    return null;
  }

  /**
   * idp's answer about one cookie: the session, null when idp says it is not live, or a failed
   * future when idp cannot be reached and no cached session may stand in.
   */
  public Future<Session> introspect(String cookie) {
    String fingerprint = Credentials.fingerprint(cookie);
    long now = System.currentTimeMillis();
    Cached known = sessions.get(fingerprint);
    if (known != null && known.freshUntilMillis() > now && live(known.session(), now)) {
      return Future.succeededFuture(known.session());
    }
    return calls
        .introspectSession(cookie)
        .map(
            answer -> {
              Session session = answer.status() == 200 ? read(answer.body()) : null;
              if (session == null) {
                sessions.remove(fingerprint);
                return null;
              }
              sessions.put(
                  fingerprint,
                  new Cached(
                      session, System.currentTimeMillis() + config.sessions().cacheTtl().toMillis()));
              return session;
            })
        .recover(
            failure -> {
              Cached grace = sessions.get(fingerprint);
              long moment = System.currentTimeMillis();
              if (grace != null
                  && moment < grace.freshUntilMillis() + config.sessions().staleGrace().toMillis()
                  && live(grace.session(), moment)) {
                LOG.warnf(
                    "%s is unreachable (%s); a cached session answers for a while longer",
                    idp.sessionIntrospectionEndpoint(), failure.toString());
                return Future.succeededFuture(grace.session());
              }
              return Future.failedFuture(failure);
            });
  }

  private static boolean live(Session session, long nowMillis) {
    return session.expiresAtMillis() > nowMillis;
  }

  /** The 302 to the login page for a navigation, the 401 naming it for anything else. */
  public void refuse(HttpServerRequest request) {
    String location =
        loginLocation(
            idp.loginOrigin(),
            config.sessions().loginPath(),
            idp.domain(),
            request.getHeader(HttpHeaders.HOST),
            request.uri());
    if (isNavigation(
        request.method(), request.getHeader(FETCH_MODE), request.getHeader(HttpHeaders.ACCEPT))) {
      request
          .response()
          .setStatusCode(302)
          .putHeader(HttpHeaders.LOCATION, location)
          .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
          .end();
      return;
    }
    request
        .response()
        .setStatusCode(401)
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        .end(
            new JsonObject()
                .put("error", "authentication required")
                .put("login", location)
                .encode());
  }

  /**
   * Whether this request could render a login page. {@code Sec-Fetch-Mode} decides when present;
   * without it, a GET that accepts HTML.
   */
  static boolean isNavigation(HttpMethod method, String fetchMode, String accept) {
    if (fetchMode != null) {
      return fetchMode.strip().equalsIgnoreCase("navigate");
    }
    return method == HttpMethod.GET
        && accept != null
        && accept.toLowerCase(Locale.ROOT).contains("text/html");
  }

  /**
   * {@code <login origin><login path>?return_host=…&return_path=…}. The return host is the
   * requested authority when it is a browser host under the domain, else the platform door {@code
   * qits.<domain>}: an open-redirect guard. qits-public's host is never a return host.
   */
  static String loginLocation(
      String loginOrigin, String loginPath, String domain, String requestedAuthority, String uri) {
    String host = authority(requestedAuthority);
    if (host == null
        || !underDomain(bare(host), domain, RETURN_HOST_LABELS)
        || PlatformHosts.isPublic(bare(host), domain)) {
      host = "qits." + domain;
    }
    return loginOrigin
        + loginPath
        + "?return_host="
        + URLEncoder.encode(host, StandardCharsets.UTF_8)
        + "&return_path="
        + URLEncoder.encode(redirectTarget(uri), StandardCharsets.UTF_8);
  }

  /** The host without its port. */
  static String bare(String authority) {
    int colon = authority.lastIndexOf(':');
    return colon < 0 ? authority : authority.substring(0, colon);
  }

  /**
   * Whether {@code host} is the domain itself, or a name under it with at most {@code maxLabels}
   * labels to its left.
   */
  static boolean underDomain(String host, String domain, int maxLabels) {
    if (host == null || domain == null || domain.isEmpty()) {
      return false;
    }
    if (host.equals(domain)) {
      return true;
    }
    if (!host.endsWith("." + domain)) {
      return false;
    }
    String leading = host.substring(0, host.length() - domain.length() - 1);
    if (leading.isEmpty()) {
      return false;
    }
    int labels = 1;
    for (int i = 0; i < leading.length(); i++) {
      if (leading.charAt(i) == '.') {
        labels++;
      }
    }
    return labels <= maxLabels;
  }

  /**
   * Whether a page at {@code origin} is a private page of the platform ({@link
   * PlatformHosts#isPrivatePage}), over https: the pages that may send credentials (CORS), act on
   * the session cookie and offer the WebSocket bearer subprotocol. qits-public's host, {@code
   * null}, deeper names and other projects' hosts never are (qits-3523).
   */
  static boolean admitsOrigin(String origin, String domain) {
    if (origin == null || domain == null || domain.isEmpty()) {
      return false;
    }
    String scheme = "https://";
    if (!origin.regionMatches(true, 0, scheme, 0, scheme.length())) {
      return false;
    }
    String rest = origin.substring(scheme.length());
    // No port, not even :443 or an empty one: one page has one spelling, as in the Go library
    // (eighth review).
    if (rest.indexOf(':') >= 0) {
      return false;
    }
    String host = authority(rest);
    return host != null && PlatformHosts.isPrivatePage(host, domain);
  }

  /**
   * A raw authority as {@code host[:port]}, lower case; null for anything that is not exactly an
   * authority (a path, user info, a query, a backslash).
   */
  static String authority(String raw) {
    if (raw == null || raw.isBlank() || raw.indexOf('/') >= 0 || raw.indexOf('\\') >= 0) {
      return null;
    }
    try {
      URI parsed = URI.create("https://" + raw.strip());
      if (parsed.getHost() == null
          || parsed.getUserInfo() != null
          || parsed.getPath().length() != 0
          || parsed.getRawQuery() != null
          || parsed.getRawFragment() != null) {
        return null;
      }
      String host = parsed.getHost().toLowerCase(Locale.ROOT);
      return parsed.getPort() < 0 ? host : host + ":" + parsed.getPort();
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  /**
   * The path to return to: the request URI when it is a path on this host, else {@code /}. A
   * scheme-relative {@code //other} or a backslash spelling of one is refused.
   */
  static String redirectTarget(String uri) {
    if (uri == null || uri.isBlank()) {
      return "/";
    }
    for (int i = 0; i < uri.length(); i++) {
      char c = uri.charAt(i);
      if (c < 0x20 || c == 0x7f) {
        return "/";
      }
    }
    String parsed = uri.replace('\\', '/');
    if (!parsed.startsWith("/") || parsed.startsWith("//")) {
      return "/";
    }
    return uri;
  }

  /** idp's introspection answer, or null when it names no usable user. */
  static Session read(String body) {
    JsonObject answered;
    try {
      answered = new JsonObject(body);
    } catch (RuntimeException notJson) {
      LOG.warn("the identity provider's introspection answer was not JSON");
      return null;
    }
    String userId = answered.getString("userId");
    if (userId == null || userId.isBlank()) {
      LOG.warn("the identity provider named no usable user");
      return null;
    }
    return new Session(userId, expiry(answered));
  }

  /** A session with no readable expiry is believed for the cache's own window only. */
  private static long expiry(JsonObject answered) {
    String expiresAt = answered.getString("expiresAt");
    if (expiresAt == null || expiresAt.isBlank()) {
      return Long.MAX_VALUE;
    }
    try {
      return Instant.parse(expiresAt.strip()).toEpochMilli();
    } catch (DateTimeParseException notAnInstant) {
      LOG.warnf("the identity provider dated a session `%s`, which is not an instant", expiresAt);
      return Long.MAX_VALUE;
    }
  }
}
