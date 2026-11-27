package eu.wohlben.qits.auth;

import eu.wohlben.qits.http.CallerRouteRecorder;
import eu.wohlben.qits.http.ChainContext;
import io.opentelemetry.api.trace.Span;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.security.Principal;
import java.util.regex.Pattern;

/**
 * The incoming side of the call chain for EVERY request on the Quarkus HTTP router, not only the
 * JAX-RS ones — plain {@code @Observes Router} routes (smart-HTTP, registries) never run {@link
 * ChainServerFilter}. One route decides the request's {@link ChainContext} by {@link ChainRule},
 * records it on the SERVER span, keeps it on the routing context ({@link #of}) and runs the rest of
 * routing inside it, so a synchronous handler further down reads it from {@link
 * ChainContext#current()}. A handler that moves to a worker reads {@link #of} and re-establishes it
 * with {@link ChainContext#with}.
 *
 * <p><b>Why {@value #ROUTE_ORDER}.</b> The rule needs the validated bearer, and Quarkus
 * authenticates in a filter route at order -200 (priority 200); its authorization runs at -100. So
 * this route sits between them, unlike {@link CallerRouteRecorder}, which needs no identity.
 *
 * <p><b>Lazy authentication.</b> Under {@code quarkus.http.auth.proactive=false} the identity is
 * still deferred here, and this route resolves it only where the rule could use it: an {@code
 * Authorization: Bearer} whose token is JWT-shaped ({@link #JWT}) together with at least one chain
 * header. Any other request runs in an anonymous chain and the deferred identity is left untouched.
 * Resolving it unconditionally would turn lazy authentication into proactive authentication on
 * every request, and a failed lazy resolution does not come back as anonymous: Quarkus' failure
 * path ends the request with its own empty 401 before the service's routes run. A service runs
 * lazy exactly so that a stray bearer such as {@code Bearer qits-ci} reaches its own guard instead
 * of the identity provider, and this route must not undo that (qits-2748). The one request that
 * still resolves is a caller that both sent a token and claims a chain, which only a service client
 * may carry; if that token fails, Quarkus answers its 401 as it would for any route that asks.
 *
 * <p>It never ends a request and never fails one; it always calls {@code next()} exactly once. The
 * one 401 that can follow it is Quarkus' own, for a JWT-shaped token that failed to authenticate.
 */
@ApplicationScoped
public class ChainRouteRecorder {

  static final int ROUTE_ORDER = -120;

  /** The shape of a compact JWS, the only bearer worth resolving a deferred identity for. */
  static final Pattern JWT = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

  private static final String BEARER = "Bearer ";

  /** The routing-context key the decided chain is kept under. */
  public static final String KEY = ChainRouteRecorder.class.getName() + ".chain";

  void register(@Observes Router router) {
    router.route().order(ROUTE_ORDER).handler(this::handle);
  }

  /** The chain this request runs in, or null where this route did not run. */
  public static ChainContext of(RoutingContext routingContext) {
    return routingContext.get(KEY) instanceof ChainContext chain ? chain : null;
  }

  void handle(RoutingContext routingContext) {
    SecurityIdentity settled = null;
    Uni<SecurityIdentity> deferred = null;
    try {
      if (routingContext.user() instanceof QuarkusHttpUser user) {
        settled = user.getSecurityIdentity();
      } else {
        deferred = routingContext.get(QuarkusHttpUser.DEFERRED_IDENTITY_KEY);
      }
    } catch (RuntimeException | LinkageError unreadable) {
      // Anonymous, below.
    }
    if (deferred == null) {
      proceed(routingContext, settled);
      return;
    }
    if (!worthResolving(routingContext)) {
      proceed(routingContext, null);
      return;
    }
    try {
      deferred
          .subscribe()
          .with(
              identity -> proceed(routingContext, identity),
              failure -> proceed(routingContext, null));
    } catch (RuntimeException subscribe) {
      proceed(routingContext, null);
    }
  }

  /** A JWT-shaped bearer and a chain header: the only deferred request the rule could honour. */
  private static boolean worthResolving(RoutingContext routingContext) {
    try {
      var request = routingContext.request();
      if (request.getHeader(ChainContext.ORIGIN_HEADER) == null
          && request.getHeader(ChainContext.ON_BEHALF_OF_HEADER) == null) {
        return false;
      }
      String authorization = request.getHeader("Authorization");
      return authorization != null
          && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
          && JWT.matcher(authorization.substring(BEARER.length())).matches();
    } catch (RuntimeException | LinkageError unreadable) {
      return false;
    }
  }

  private static void proceed(RoutingContext routingContext, SecurityIdentity identity) {
    ChainContext chain;
    try {
      Span span = CallerRouteRecorder.serverSpan(routingContext.request());
      chain =
          ChainRule.decide(
              principal(identity),
              routingContext.request().getHeader(ChainContext.ORIGIN_HEADER),
              routingContext.request().getHeader(ChainContext.ON_BEHALF_OF_HEADER),
              ChainContext.traceIdOf(span));
      ChainServerFilter.record(span, chain);
      routingContext.put(KEY, chain);
    } catch (RuntimeException | LinkageError bookkeeping) {
      routingContext.next();
      return;
    }
    ChainContext.with(chain, routingContext::next);
  }

  private static Principal principal(SecurityIdentity identity) {
    return identity == null || identity.isAnonymous() ? null : identity.getPrincipal();
  }
}
