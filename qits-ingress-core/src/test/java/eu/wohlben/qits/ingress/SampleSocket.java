package eu.wohlben.qits.ingress;

import io.quarkus.vertx.http.HttpServerOptionsCustomizer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.ext.web.Router;
import java.util.List;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

/**
 * A WebSocket endpoint for the subprotocol suite: it answers one message with the {@code
 * Authorization} it received and the subprotocol the handshake selected.
 */
@ApplicationScoped
public class SampleSocket implements HttpServerOptionsCustomizer {

  /** The endpoint lists {@code qits.bearer}, as the README asks of every adopter. */
  @Override
  public void customizeHttpServer(HttpServerOptions options) {
    options.setWebSocketSubProtocols(new java.util.ArrayList<>(List.of("qits.bearer")));
  }

  @Override
  public void customizeHttpsServer(HttpServerOptions options) {
    options.setWebSocketSubProtocols(new java.util.ArrayList<>(List.of("qits.bearer")));
  }

  void register(@Observes Router router) {
    router
        .route("/ws")
        .handler(
            rc -> {
              String authorization = rc.request().getHeader("Authorization");
              rc.request()
                  .toWebSocket()
                  .onSuccess(
                      socket ->
                          socket.writeTextMessage(authorization + "|" + socket.subProtocol()))
                  .onFailure(rc::fail);
            });
  }
}
