package eu.wohlben.qits.publicclaim;

import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Marks a public request inside the service (qits-3523), so the application never takes one for a
 * loopback or internal call.
 *
 * <p>A request is public when it comes from {@value PublicSockets#SOURCE}, the loopback address
 * the claim client sends every public request from ({@link PublicSockets}). That holds for the
 * whole connection, so the mark cannot be lost; it fails closed.
 * Such a request gets {@value Guard#PREFIX_HEADER} set to its claimed prefix, and the routing
 * context key {@value #PREFIX_KEY}; a path outside every claimed prefix answers 404 here too. Any
 * other request loses a {@value Guard#PREFIX_HEADER} it brought, so the header is true whenever it
 * is present.
 *
 * <p>A public request is anonymous, whatever it carries. At route order {@value #ANONYMOUS_ORDER},
 * ahead of qits-ingress-core's gate (-1500) and of Quarkus' authentication, it loses every header
 * the claim client does not send ({@link #SENT}): {@code Authorization}, {@code
 * Proxy-Authorization}, the WebSocket bearer in {@code Sec-WebSocket-Protocol}, forwarded
 * identities such as {@code X-Forwarded-User}, every {@code X-Qits-*}; and {@code Cookie} loses
 * the platform's cookies ({@link Guard#PLATFORM_COOKIES} and {@code
 * qits.ingress.sessions.cookie-name}). So neither the gate's session check nor a bearer can
 * authenticate it: it passes the gate only on a path the service declares in {@code
 * qits.ingress.anonymous-paths}. The claim client drops the same headers already; this holds also
 * for a request that reaches the port from {@value PublicSockets#SOURCE} some other way.
 *
 * <p>Route order {@value #ROUTE_ORDER}: after qits-ingress-core's gate (-1500), which strips every
 * {@code X-Qits-*} header and holds a public request to the same credential check as any other,
 * and before Quarkus' CORS, authentication and authorization handlers.
 */
@ApplicationScoped
public class PublicRequestRoute {

  static final int ROUTE_ORDER = -1_400;

  /** Ahead of qits-ingress-core's gate, -1500. */
  static final int ANONYMOUS_ORDER = -1_600;

  /**
   * The headers the claim client sends that are not in {@link Guard#ALLOWED}; extra headers a
   * service names are kept too.
   */
  static final Set<String> SENT =
      Set.of("host", "content-length", "transfer-encoding", "connection", "x-forwarded-host",
          "x-forwarded-proto", Guard.PREFIX_HEADER.toLowerCase(Locale.ROOT));

  private static volatile Guard guard = Guard.defaults(null);

  private static volatile List<String> platformCookies = Guard.PLATFORM_COOKIES;

  /** The routing context key that holds a public request's claimed prefix. */
  public static final String PREFIX_KEY = "qits.public.prefix";

  private static volatile List<String> prefixes = List.of();

  /** The claimed prefixes; empty while nothing is claimed. */
  static void claimed(List<String> claimed) {
    prefixes = List.copyOf(claimed);
  }

  /** The bounds the claim client applies; its extra headers are kept. */
  static void guard(Guard g) {
    guard = g;
  }

  void register(@Observes Router router) {
    List<String> names = new ArrayList<>(Guard.PLATFORM_COOKIES);
    ConfigProvider.getConfig()
        .getOptionalValue("qits.ingress.sessions.cookie-name", String.class)
        .ifPresent(names::add);
    platformCookies = List.copyOf(names);
    router.route().order(ANONYMOUS_ORDER).handler(PublicRequestRoute::anonymous);
    router.route().order(ROUTE_ORDER).handler(PublicRequestRoute::handle);
  }

  /** Makes a public request anonymous before any credential check sees it. */
  static void anonymous(RoutingContext rc) {
    var request = rc.request();
    SocketAddress remote = request.remoteAddress();
    if (remote == null || !PublicSockets.isPublic(remote.hostAddress())) {
      rc.next();
      return;
    }
    var headers = request.headers();
    List<String> cookies = headers.getAll("Cookie");
    Guard g = guard;
    for (String name : List.copyOf(headers.names())) {
      String lower = name.toLowerCase(Locale.ROOT);
      if (lower.equals("cookie") || !(SENT.contains(lower) || g.allows(name))) {
        headers.remove(name);
      }
    }
    String kept = Guard.withoutCookies(cookies, platformCookies);
    if (kept != null) {
      headers.set("Cookie", kept);
    }
    rc.next();
  }

  static void handle(RoutingContext rc) {
    var request = rc.request();
    SocketAddress remote = request.remoteAddress();
    boolean isPublic =
        remote != null && PublicSockets.isPublic(remote.hostAddress());
    if (!isPublic) {
      request.headers().remove(Guard.PREFIX_HEADER);
      rc.next();
      return;
    }
    String path = Guard.canonicalPath(request.path());
    String prefix = path == null ? null : Guard.match(path, prefixes);
    if (prefix == null) {
      request.response().setStatusCode(404).end();
      return;
    }
    request.headers().set(Guard.PREFIX_HEADER, prefix);
    rc.put(PREFIX_KEY, prefix);
    rc.next();
  }
}
