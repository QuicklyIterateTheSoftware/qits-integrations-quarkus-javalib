package eu.wohlben.qits.ingress.tls;

import eu.wohlben.qits.ingress.DirectIngress;
import eu.wohlben.qits.ingress.IngressConfig;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.tls.CertificateUpdatedEvent;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.quarkus.vertx.http.runtime.VertxHttpRecorder;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SSLOptions;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

/**
 * The wildcard certificate on a TLS listener of this module's own, for a service whose HTTP server
 * keeps its own TLS port ({@code qits.ingress.tls.separate-listener=true}; qits-certificates, whose
 * key listener on 8443 serves its own platform-CA certificate).
 *
 * <p>Quarkus' HTTP server has one TLS port. So when the service keeps it, this bean starts one more
 * Vert.x server on {@code qits.ingress.tls.separate-port} (443) with the TLS configuration {@value
 * WildcardTls#NAME}, and hands every request to Quarkus' own root handler: the same router, filters,
 * gate, graceful-shutdown count and endpoints as the service's other ports. Only the transport is
 * its own. It follows a renewal in place, as the HTTP server does.
 *
 * <p>Nothing happens unless direct ingress is on and the service opted in. Then 421 is checked on
 * this listener only ({@link #arrivedHere}); the service's own TLS port is not a wildcard name's.
 *
 * <p>What the HTTP server's own options set (body and header limits, idle timeout, compression) is
 * not copied: this listener has Vert.x' defaults, HTTP/1.1 and HTTP/2 by ALPN.
 */
@ApplicationScoped
public class WildcardListener {

  private static final Logger LOG = Logger.getLogger(WildcardListener.class);

  @Inject Vertx vertx;

  @Inject Config config;

  @Inject IngressConfig ingress;

  @Inject TlsConfigurationRegistry registry;

  private volatile HttpServer server;

  /** Whether this listener is wanted: direct ingress on, and the service opted in. */
  public boolean wanted() {
    return DirectIngress.active(this::value) && DirectIngress.separateListener(this::value);
  }

  void start(@Observes @Priority(100) StartupEvent ignored) throws Exception {
    if (!wanted()) {
      return;
    }
    TlsConfiguration tls =
        registry
            .get(WildcardTls.NAME)
            .orElseThrow(
                () -> new IllegalStateException("no TLS configuration " + WildcardTls.NAME));
    HttpServerOptions options =
        new HttpServerOptions()
            .setSsl(true)
            .setUseAlpn(true)
            .setKeyCertOptions(tls.getKeyStoreOptions());
    SSLOptions ssl = tls.getSSLOptions();
    if (ssl != null) {
      options.setEnabledSecureTransportProtocols(ssl.getEnabledSecureTransportProtocols());
      ssl.getEnabledCipherSuites().forEach(options::addEnabledCipherSuite);
    }
    String host = value("quarkus.http.host");
    int port = ingress.tls().separatePort();
    Handler<HttpServerRequest> root =
        request -> {
          Handler<HttpServerRequest> handler = VertxHttpRecorder.getRootHandler();
          if (handler == null) {
            request.response().setStatusCode(503).end();
            return;
          }
          handler.handle(request);
        };
    server =
        vertx
            .createHttpServer(options)
            .requestHandler(root)
            .listen(port, host == null || host.isBlank() ? "0.0.0.0" : host)
            .toCompletionStage()
            .toCompletableFuture()
            .get(30, TimeUnit.SECONDS);
    LOG.infof(
        "TLS on %d: a separate listener serves configuration %s; the HTTP server keeps its own TLS"
            + " port",
        server.actualPort(),
        WildcardTls.NAME);
  }

  /** The renewed pair, for connections opened from now on. Open ones keep theirs. */
  void renewed(@Observes CertificateUpdatedEvent event) throws Exception {
    HttpServer current = server;
    if (current == null || !WildcardTls.NAME.equals(event.name())) {
      return;
    }
    TlsConfiguration tls = event.tlsConfiguration();
    SSLOptions ssl = tls.getSSLOptions() == null ? new SSLOptions() : new SSLOptions(tls.getSSLOptions());
    current
        .updateSSLOptions(ssl.setKeyCertOptions(tls.getKeyStoreOptions()))
        .toCompletionStage()
        .toCompletableFuture()
        .get(30, TimeUnit.SECONDS);
    LOG.infof("TLS on %d: the separate listener took the renewed certificate", current.actualPort());
  }

  /** The port this listener took, or -1 while there is none. */
  public int port() {
    HttpServer current = server;
    return current == null ? -1 : current.actualPort();
  }

  /** Whether a request came in on this listener. False for every request while there is none. */
  public boolean arrivedHere(HttpServerRequest request) {
    int port = port();
    return port > 0
        && request.isSSL()
        && request.localAddress() != null
        && request.localAddress().port() == port;
  }

  private String value(String name) {
    return config.getOptionalValue(name, String.class).orElse(null);
  }
}
