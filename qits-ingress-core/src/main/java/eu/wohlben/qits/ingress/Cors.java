package eu.wohlben.qits.ingress;

import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import java.util.List;

/**
 * CORS, ported from the edge's {@code EdgeCors}.
 *
 * <ul>
 *   <li>An https origin that is a private platform page ({@link PlatformHosts#isPrivatePage}) is
 *       echoed with {@code Access-Control-Allow-Credentials: true}; qits-public's host and {@code
 *       null} never are.
 *   <li>A loopback origin ({@code http://localhost[:port]}, {@code http://127.0.0.1[:port]}) is
 *       echoed WITHOUT credentials: an {@code ng serve} page sends a bearer, never a cookie.
 *   <li>A preflight is answered 204 before the gate: it carries no credential by definition.
 *   <li>Every response gets {@code Vary: Origin}; any {@code Access-Control-*} header the service
 *       wrote itself is replaced, so there is one source of these headers.
 *   <li>Exposed: {@code Location, ETag, Retry-After, Content-Disposition, Link}. Preflight max-age
 *       600.
 * </ul>
 */
final class Cors {

  static final String PREFIX = "Access-Control-";
  static final String ALLOW_ORIGIN = "Access-Control-Allow-Origin";
  static final String ALLOW_CREDENTIALS = "Access-Control-Allow-Credentials";
  static final String ALLOW_METHODS = "Access-Control-Allow-Methods";
  static final String ALLOW_HEADERS = "Access-Control-Allow-Headers";
  static final String EXPOSE_HEADERS = "Access-Control-Expose-Headers";
  static final String MAX_AGE = "Access-Control-Max-Age";
  static final String REQUEST_METHOD = "Access-Control-Request-Method";
  static final String REQUEST_HEADERS = "Access-Control-Request-Headers";

  static final String EXPOSED = "Location, ETag, Retry-After, Content-Disposition, Link";

  static final String PREFLIGHT_MAX_AGE = "600";

  private Cors() {}

  /**
   * Arrange this request's CORS headers, and answer it when it is a preflight.
   *
   * @return true when the request was answered here (a preflight from an admitted origin)
   */
  static boolean handle(RoutingContext rc, String domain) {
    HttpServerRequest request = rc.request();
    String origin = request.getHeader(HttpHeaders.ORIGIN);
    boolean credentials = Sessions.admitsOrigin(origin, domain);
    if (!credentials && !isLoopback(origin)) {
      rc.addHeadersEndHandler(ignored -> apply(rc.response().headers(), null, false, null));
      return false;
    }
    Preflight preflight =
        isPreflight(request)
            ? new Preflight(request.getHeader(REQUEST_METHOD), request.getHeader(REQUEST_HEADERS))
            : null;
    rc.addHeadersEndHandler(
        ignored -> apply(rc.response().headers(), origin, credentials, preflight));
    if (preflight == null) {
      return false;
    }
    rc.response().setStatusCode(204).end();
    return true;
  }

  /** Exactly {@code http://localhost} or {@code http://127.0.0.1}, with an optional valid port. */
  static boolean isLoopback(String origin) {
    if (origin == null) {
      return false;
    }
    String rest;
    if (origin.startsWith("http://localhost")) {
      rest = origin.substring("http://localhost".length());
    } else if (origin.startsWith("http://127.0.0.1")) {
      rest = origin.substring("http://127.0.0.1".length());
    } else {
      return false;
    }
    if (rest.isEmpty()) {
      return true;
    }
    if (rest.charAt(0) != ':' || rest.length() < 2 || rest.length() > 6) {
      return false;
    }
    for (int i = 1; i < rest.length(); i++) {
      if (rest.charAt(i) < '0' || rest.charAt(i) > '9') {
        return false;
      }
    }
    return Integer.parseInt(rest.substring(1)) <= 65535;
  }

  record Preflight(String method, String headers) {}

  static boolean isPreflight(HttpServerRequest request) {
    return request.method() == HttpMethod.OPTIONS
        && request.getHeader(HttpHeaders.ORIGIN) != null
        && request.getHeader(REQUEST_METHOD) != null;
  }

  /** Write the CORS headers onto a response; {@code origin} null means none is admitted. */
  static void apply(MultiMap headers, String origin, boolean credentials, Preflight preflight) {
    for (String name : List.copyOf(headers.names())) {
      if (name.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
        headers.remove(name);
      }
    }
    vary(headers, "Origin");
    if (origin == null) {
      return;
    }
    headers.set(ALLOW_ORIGIN, origin);
    if (credentials) {
      headers.set(ALLOW_CREDENTIALS, "true");
    }
    if (preflight == null) {
      headers.set(EXPOSE_HEADERS, EXPOSED);
      return;
    }
    headers.set(ALLOW_METHODS, preflight.method());
    if (preflight.headers() != null && !preflight.headers().isBlank()) {
      headers.set(ALLOW_HEADERS, preflight.headers());
    }
    headers.set(MAX_AGE, PREFLIGHT_MAX_AGE);
    vary(headers, REQUEST_METHOD);
    vary(headers, REQUEST_HEADERS);
  }

  private static void vary(MultiMap headers, String wanted) {
    for (String value : headers.getAll(HttpHeaders.VARY)) {
      for (String token : value.split(",")) {
        String name = token.strip();
        if (name.equals("*") || name.equalsIgnoreCase(wanted)) {
          return;
        }
      }
    }
    headers.add(HttpHeaders.VARY, wanted);
  }
}
