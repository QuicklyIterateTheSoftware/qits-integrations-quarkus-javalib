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
 * this route sits between them, unlike {@link CallerRouteRecorder}, which needs no identity. Under
 * lazy authentication ({@code quarkus.http.auth.proactive=false}) the identity is still deferred
 * here, and this route resolves it; a failed resolution counts as anonymous.
 *
 * <p>It never ends a request and never fails one; it always calls {@code next()} exactly once.
 */
@ApplicationScoped
public class ChainRouteRecorder {

  static final int ROUTE_ORDER = -120;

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
