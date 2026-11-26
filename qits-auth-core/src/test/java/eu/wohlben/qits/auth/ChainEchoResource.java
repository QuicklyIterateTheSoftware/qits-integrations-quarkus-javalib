package eu.wohlben.qits.auth;

import eu.wohlben.qits.http.ChainContext;
import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Test-only: answers the chain a request ran in as {@code origin|onBehalfOf}, from a JAX-RS
 * resource method and from a plain Vert.x route.
 */
@Path("/chain")
@Produces(MediaType.TEXT_PLAIN)
public class ChainEchoResource {

  @GET
  public String get() {
    return render(ChainContext.current());
  }

  static String render(ChainContext chain) {
    return chain == null ? "none" : chain.originTraceId() + "|" + chain.onBehalfOf();
  }

  /** The plain route: answers what it sees in scope, and what the routing context kept. */
  @ApplicationScoped
  public static class Route {
    void register(@Observes Router router) {
      router
          .get("/chain-route")
          .handler(
              rc -> {
                String scoped = render(ChainContext.current());
                String kept = render(ChainRouteRecorder.of(rc));
                rc.response().end(scoped + "&" + kept);
              });
    }
  }
}
