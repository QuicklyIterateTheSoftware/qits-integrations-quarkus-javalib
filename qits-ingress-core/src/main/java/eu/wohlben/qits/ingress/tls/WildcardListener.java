package eu.wohlben.qits.ingress.tls;

import eu.wohlben.qits.ingress.DirectIngress;
import eu.wohlben.qits.ingress.IngressConfig;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.runtime.VertxHttpBuildTimeConfig;
import io.quarkus.vertx.http.runtime.VertxHttpConfig;
import io.quarkus.vertx.http.runtime.options.HttpServerOptionsUtils;
import io.smallrye.config.SmallRyeConfig;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.JdkSSLEngineOptions;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;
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
 * <p><b>It is no softer than the HTTP server's own TLS port, and shares nothing of its TLS.</b>
 * Its options are built on a clean object from the common part Quarkus gives its own ports from
 * {@code quarkus.http.*} (idle timeout, header and initial-line limits, HTTP/2 settings,
 * compression, ALPN), then the TLS configuration {@value WildcardTls#NAME} alone: no client
 * certificate, no trust store, and that configuration's suites and protocols, never the service's.
 * The PROXY protocol is off whatever {@code quarkus.http.proxy.use-proxy-protocol} says: callers
 * connect directly, so the header would be a caller's own claim about its address. {@code
 * quarkus.http.limits.max-connections} caps its connections, counted on this listener. The body
 * size limit and the gate are on the router, so they hold here as on every port.
 */
@ApplicationScoped
public class WildcardListener {

  private static final Logger LOG = Logger.getLogger(WildcardListener.class);

  @Inject Vertx vertx;

  @Inject Config config;

  @Inject IngressConfig ingress;

  @Inject TlsConfigurationRegistry registry;

  private volatile HttpServer server;

  private volatile HttpServerOptions options;

  /** Open connections on this listener, against {@code quarkus.http.limits.max-connections}. */
  private final AtomicInteger connections = new AtomicInteger();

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
    HttpServerOptions options = options(tls);
    this.options = new HttpServerOptions(options);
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
    HttpServer created = vertx.createHttpServer(options).requestHandler(root);
    OptionalInt maxConnections = httpConfig().limits().maxConnections();
    if (maxConnections.isPresent()) {
      int max = maxConnections.getAsInt();
      created.connectionHandler(
          connection -> {
            if (connections.incrementAndGet() > max) {
              connections.decrementAndGet();
              LOG.debugf("TLS on %d: over %d connections, one closed", port, max);
              connection.close();
              return;
            }
            connection.closeHandler(closed -> connections.decrementAndGet());
          });
    }
    server =
        created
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

  /**
   * The common options Quarkus gives its own ports from {@code quarkus.http.*} (idle timeout,
   * header, initial-line, chunk and form limits, HTTP/2 settings, compression, ALPN), on a clean
   * object, with the TLS configuration {@value WildcardTls#NAME} and nothing of the service's own
   * TLS configuration: no client certificate asked, no trust store, its own suites and protocols.
   * The PROXY protocol is off.
   */
  HttpServerOptions options(TlsConfiguration tls) throws Exception {
    VertxHttpConfig http = httpConfig();
    VertxHttpBuildTimeConfig build =
        config.unwrap(SmallRyeConfig.class).getConfigMapping(VertxHttpBuildTimeConfig.class);
    List<String> subprotocols =
        config
            .getOptionalValues("quarkus.websockets-next.server.supported-subprotocols", String.class)
            .orElse(List.of());
    // A clean object: the common, non-TLS part of the HTTP server's options, built from the same
    // configuration, and then the wildcard configuration alone. Nothing of the service's own TLS
    // configuration (key, trust store, client auth, cipher suites, SNI) is carried over.
    HttpServerOptions options = new HttpServerOptions();
    boolean alpn = http.http2() && JdkSSLEngineOptions.isAlpnAvailable();
    options.setUseAlpn(alpn);
    if (alpn) {
      options.setAlpnVersions(List.of(HttpVersion.HTTP_2, HttpVersion.HTTP_1_1));
    }
    options.setIdleTimeout((int) http.idleTimeout().toMillis());
    options.setIdleTimeoutUnit(TimeUnit.MILLISECONDS);
    HttpServerOptionsUtils.applyCommonOptions(options, build, http, subprotocols);
    HttpServerOptionsUtils.applyTlsConfigurationToHttpServerOptions(tls, options);
    options.setSsl(true);
    options.setClientAuth(ClientAuth.NONE);
    // Direct ingress: callers connect themselves, so a PROXY header would be a caller's claim
    // about its own address. Never accepted here, whatever quarkus.http.proxy.* says.
    options.setUseProxyProtocol(false);
    options.setPort(ingress.tls().separatePort());
    return options;
  }

  private VertxHttpConfig httpConfig() {
    return config.unwrap(SmallRyeConfig.class).getConfigMapping(VertxHttpConfig.class);
  }

  /** A copy of the options the listener was started with; null while there is none. For tests. */
  public HttpServerOptions startedWith() {
    HttpServerOptions current = options;
    return current == null ? null : new HttpServerOptions(current);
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
