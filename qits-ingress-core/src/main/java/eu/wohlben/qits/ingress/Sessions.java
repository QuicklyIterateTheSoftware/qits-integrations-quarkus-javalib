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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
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

  /** idp's session cookie, the default of {@code qits.ingress.sessions.cookie-name}. */
  public static final String SESSION_COOKIE = "qits-session";

  /**
   * idp's remembered-browser cookie (idp's {@code DeviceCookie.NAME}). No service reads it; none
   * may pass it on.
   */
  public static final String DEVICE_COOKIE = "qits-device";

  /**
   * The same credential on a public installation since qits-3523: host-only on idp's host (idp's
   * {@code DeviceCookie.NAME}). No service reads it; none may pass it on.
   */
  public static final String HOST_DEVICE_COOKIE = "__Host-qits-device";

  static final String FETCH_MODE = "Sec-Fetch-Mode";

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

  /**
   * The session cookie's value on this request, or null. Read from every raw {@code Cookie} line by
   * {@link #cookieValue(List, String)}, the one reader of the session cookie.
   */
  public String cookie(HttpServerRequest request) {
    return cookieValue(request.headers().getAll("Cookie"), config.sessions().cookieName());
  }

  /** {@link #cookieValue(List, String)} for one {@code Cookie} line. */
  static String cookieValue(String header, String name) {
    return cookieValue(header == null ? List.of() : List.of(header), name);
  }

  /**
   * The one reader of the session cookie (tenth review). When the name appears more than once, in
   * any spelling a lenient reader would also take for it (after a {@code ,}, after whitespace, in
   * another case, in a second {@code Cookie} line), the request carries no session: a host under
   * the domain can plant a second cookie with a longer {@code Path}, which browsers send first. A
   * single clean pair {@code name=value} (value optionally quoted, cookie-octets only) is the
   * session; anything else is none.
   */
  static String cookieValue(List<String> lines, String name) {
    if (lines == null || name == null || name.isEmpty()) {
      return null;
    }
    String lower = name.toLowerCase(Locale.ROOT);
    int seen = 0;
    String value = null;
    for (String line : lines) {
      if (line == null) {
        continue;
      }
      String l = line.toLowerCase(Locale.ROOT);
      for (int at = l.indexOf(lower); at >= 0; at = l.indexOf(lower, at + lower.length())) {
        if (at > 0 && " \t;,\"".indexOf(l.charAt(at - 1)) < 0) {
          continue;
        }
        int k = at + lower.length();
        while (k < l.length() && (l.charAt(k) == ' ' || l.charAt(k) == '\t')) {
          k++;
        }
        if (k < l.length() && l.charAt(k) == '=') {
          seen++;
        }
      }
      for (String pair : line.split(";", -1)) {
        String p = pair.startsWith(" ") ? pair.substring(1) : pair;
        if (p.startsWith(name + "=")) {
          value = p.substring(name.length() + 1);
        }
      }
    }
    if (seen != 1 || value == null) {
      return null;
    }
    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
      value = value.substring(1, value.length() - 1);
    }
    if (value.isEmpty()) {
      return null;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c <= 0x20 || c >= 0x7f || c == '"' || c == ',' || c == ';' || c == '\\') {
        return null;
      }
    }
    return value;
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
   * requested authority when it is a private application host ({@link
   * PlatformHosts#isPrivatePage}: {@code qits.<domain>} or {@code <app>.qits.<domain>}, no port),
   * else the platform door {@code qits.<domain>}. Not the apex, {@code node.<domain>} or anything
   * else under the domain: those resolve to the public address, where qits-public answers.
   */
  static String loginLocation(
      String loginOrigin, String loginPath, String domain, String requestedAuthority, String uri) {
    String host = authority(requestedAuthority);
    if (host == null || host.indexOf(':') >= 0 || !PlatformHosts.isPrivatePage(host, domain)) {
      host = "qits." + domain;
    }
    return loginOrigin
        + loginPath
        + "?return_host="
        + URLEncoder.encode(host, StandardCharsets.UTF_8)
        + "&return_path="
        + URLEncoder.encode(redirectTarget(uri), StandardCharsets.UTF_8);
  }

  /**
   * Whether {@code Host} (or {@code :authority}) or {@code X-Forwarded-Host} names a public host
   * ({@link PlatformHosts#isPublic}), in any case and with any port.
   */
  static boolean viaPublicHost(HttpServerRequest request, String domain) {
    List<String> named = new ArrayList<>(request.headers().getAll(HttpHeaders.HOST));
    if (request.authority() != null) {
      named.add(request.authority().toString());
    }
    named.addAll(request.headers().getAll("X-Forwarded-Host"));
    return named.stream()
        .flatMap(line -> Stream.of(line.split(",")))
        .anyMatch(host -> PlatformHosts.isPublic(bare(host.strip()), domain));
  }

  /** The host without its port. */
  static String bare(String authority) {
    int colon = authority.lastIndexOf(':');
    return colon < 0 ? authority : authority.substring(0, colon);
  }

  /**
   * Whether a page at {@code origin} is a private page of the platform ({@link
   * PlatformHosts#isPrivatePage}), over https: the pages that may send credentials (CORS), act on
   * the session cookie and offer the WebSocket bearer subprotocol. A public host, {@code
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
