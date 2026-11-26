package eu.wohlben.qits.http;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.ext.Provider;

/**
 * The REST-client half of the chain's outgoing side: every REST-client request this process sends
 * carries {@link ChainContext#outgoing()} as {@link ChainContext#ORIGIN_HEADER} and, when the chain
 * acts for someone, {@link ChainContext#ON_BEHALF_OF_HEADER}. Raw {@code java.net.http} traffic
 * gets the same from {@link TracingHttpClient}.
 *
 * <p>{@code @Provider} is the whole registration, as for {@link CallerClientFilter}. A header the
 * caller set itself wins; a call with no chain and no span stamps nothing.
 */
@Provider
@Priority(Priorities.HEADER_DECORATOR)
public class ChainClientFilter implements ClientRequestFilter {

  @Override
  public void filter(ClientRequestContext requestContext) {
    ChainContext chain = ChainContext.outgoing();
    if (chain == null) {
      return;
    }
    var headers = requestContext.getHeaders();
    if (!headers.containsKey(ChainContext.ORIGIN_HEADER)) {
      headers.add(ChainContext.ORIGIN_HEADER, chain.originTraceId());
    }
    if (chain.onBehalfOf() != null && !headers.containsKey(ChainContext.ON_BEHALF_OF_HEADER)) {
      headers.add(ChainContext.ON_BEHALF_OF_HEADER, chain.onBehalfOf());
    }
  }
}
