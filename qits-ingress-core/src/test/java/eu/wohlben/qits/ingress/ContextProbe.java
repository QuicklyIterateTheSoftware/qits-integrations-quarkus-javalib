package eu.wohlben.qits.ingress;

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

/**
 * Two routes on {@value #PATH} around the gate: the first notes the Vert.x context a request
 * arrived on, the second, reached only once the gate has passed it, answers {@code own} when the
 * request continues on that same context and {@code shared} when it continues on another
 * (qits-3602). A request scope lives on its context, so {@code shared} is a shared request scope.
 */
@ApplicationScoped
public class ContextProbe {

  static final String PATH = "/api/context-probe";

  private static final String ARRIVED = ContextProbe.class.getName() + ".arrived";

  void register(@Observes Router router) {
    router
        .route(PATH)
        .order(IngressFilter.ROUTE_ORDER - 100)
        .handler(
            rc -> {
              rc.put(ARRIVED, Vertx.currentContext());
              rc.next();
            });
    router
        .route(PATH)
        .order(IngressFilter.ROUTE_ORDER + 100)
        .handler(
            rc -> {
              Context arrived = rc.get(ARRIVED);
              rc.response()
                  .putHeader("Content-Type", "text/plain")
                  .end(arrived != null && arrived == Vertx.currentContext() ? "own" : "shared");
            });
  }
}
