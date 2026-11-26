package eu.wohlben.qits.auth;

import eu.wohlben.qits.http.ChainContext;
import io.opentelemetry.api.trace.Span;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import java.security.Principal;

/**
 * The JAX-RS half of the chain's incoming side: every request runs its resource method inside the
 * {@link ChainContext} {@link ChainRule} decides for it, and its SERVER span records the chain as
 * {@value ChainContext#ORIGIN_ATTRIBUTE} and {@value ChainContext#ON_BEHALF_OF_ATTRIBUTE}.
 *
 * <p>The arrangement is qits-environment-core's {@code EnvironmentServerFilter} and qits-eventstream's
 * {@code CausationServerFilter}: the request half swaps the scope in on the resource method's thread
 * (Quarkus REST runs a blocking method's filters on its worker), the response half restores what
 * was there. Every request establishes a value, so a pooled worker never lends the previous
 * request's chain to this one. Plain Vert.x routes get the same from {@link ChainRouteRecorder}.
 */
@Provider
@Priority(Priorities.HEADER_DECORATOR)
public class ChainServerFilter implements ContainerRequestFilter, ContainerResponseFilter {

  private static final String PREVIOUS = ChainServerFilter.class.getName() + ".previous";

  /** The box whose presence means "the request half ran here", whatever it holds. */
  private record Previous(ChainContext chain) {}

  @Override
  public void filter(ContainerRequestContext requestContext) {
    Span span = Span.current();
    ChainContext chain =
        ChainRule.decide(
            caller(requestContext.getSecurityContext()),
            requestContext.getHeaderString(ChainContext.ORIGIN_HEADER),
            requestContext.getHeaderString(ChainContext.ON_BEHALF_OF_HEADER),
            ChainContext.traceIdOf(span));
    record(span, chain);
    requestContext.setProperty(PREVIOUS, new Previous(ChainContext.swap(chain)));
  }

  @Override
  public void filter(
      ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
    if (requestContext.getProperty(PREVIOUS) instanceof Previous(ChainContext chain)) {
      ChainContext.swap(chain);
      requestContext.removeProperty(PREVIOUS);
    }
  }

  /** The SERVER span's two chain attributes; diagnostics only, never failing a request. */
  static void record(Span span, ChainContext chain) {
    try {
      span.setAttribute(ChainContext.ORIGIN_ATTRIBUTE, chain.originTraceId());
      if (chain.onBehalfOf() != null) {
        span.setAttribute(ChainContext.ON_BEHALF_OF_ATTRIBUTE, chain.onBehalfOf());
      }
    } catch (RuntimeException ignored) {
      // A request must never fail over its trace annotation.
    }
  }

  /**
   * The authenticated principal, or null. A caller whose identity cannot be read is treated as
   * anonymous — it then speaks for nobody, which can never impersonate anyone.
   */
  private static Principal caller(SecurityContext security) {
    try {
      return security == null ? null : security.getUserPrincipal();
    } catch (RuntimeException unreadable) {
      return null;
    }
  }
}
