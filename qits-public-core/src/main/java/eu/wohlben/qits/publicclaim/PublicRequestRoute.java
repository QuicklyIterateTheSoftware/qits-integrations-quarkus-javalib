package eu.wohlben.qits.publicclaim;

import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.List;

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
 * <p>Route order {@value #ROUTE_ORDER}: after qits-ingress-core's gate (-1500), which strips every
 * {@code X-Qits-*} header and holds a public request to the same credential check as any other,
 * and before Quarkus' CORS, authentication and authorization handlers.
 */
@ApplicationScoped
public class PublicRequestRoute {

  static final int ROUTE_ORDER = -1_400;

  /** The routing context key that holds a public request's claimed prefix. */
  public static final String PREFIX_KEY = "qits.public.prefix";

  private static volatile List<String> prefixes = List.of();

  /** The claimed prefixes; empty while nothing is claimed. */
  static void claimed(List<String> claimed) {
    prefixes = List.copyOf(claimed);
  }

  void register(@Observes Router router) {
    router.route().order(ROUTE_ORDER).handler(PublicRequestRoute::handle);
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
