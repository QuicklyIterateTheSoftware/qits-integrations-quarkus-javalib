package eu.wohlben.qits.ingress;

import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.websockets.next.OnOpen;
import io.quarkus.websockets.next.WebSocket;
import jakarta.inject.Inject;

/**
 * A websockets-next endpoint judged by the service's own quarkus-oidc tenant, as in qits-events: on
 * open it sends the name the tenant found.
 */
@WebSocket(path = "/tenant-ws")
@Authenticated
public class TenantSocket {

  @Inject SecurityIdentity identity;

  @OnOpen
  String open() {
    return "hello " + identity.getPrincipal().getName();
  }
}
