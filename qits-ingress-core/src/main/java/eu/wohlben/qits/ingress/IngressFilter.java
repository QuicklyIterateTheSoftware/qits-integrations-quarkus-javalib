package eu.wohlben.qits.ingress;

import eu.wohlben.qits.ingress.tls.WildcardListener;
import io.vertx.core.Future;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The one route this module adds, ahead of everything a request meets in the service: 421 for a
 * foreign Host, CORS, the WebSocket bearer subprotocol, the docker realm, and the gate.
 *
 * <p>When no feature is on, no route is registered at all.
 *
 * <p><b>The gate</b> ({@code qits.ingress.auth.enabled}) denies by default. A request passes when:
 *
 * <ol>
 *   <li>it carries a credential {@link Credentials} accepts; that credential then arrives as {@code
 *       Authorization: Bearer <JWT>}, which the service's oidc tenant validates as before;
 *   <li>it carries none, and its path is a health path or one of {@code
 *       qits.ingress.anonymous-paths};
 *   <li>it carries none, its path is one of {@code qits.ingress.session-paths}, and its {@code
 *       qits-session} cookie is live at idp. A WebSocket upgrade or a write (any method but GET,
 *       HEAD, OPTIONS) that relies on the cookie also needs its page ({@code Origin}, else {@code
 *       Referer}) a private platform page ({@link PlatformHosts}), or it gets 403.
 * </ol>
 *
 * <p>Anonymous paths match exactly, or by a declared {@code /prefix/*} on a segment boundary, and
 * only on a canonical spelling. A path with a dot segment or an escaped slash is refused with 400
 * before any matching, so the matcher and the router never disagree. The one exception is a segment
 * that is exactly an npm scoped name, {@code @scope%2fname}, which is how npm asks for a scoped
 * packument (qits-3325). It passes the 400 but is never canonical, so it never matches an anonymous
 * or session path and always needs a credential.
 *
 * <p>A credential is always held to every rule, also on an anonymous path: junk in {@code
 * Authorization} is never a way past the gate. Every request that passes has its {@code X-Qits-*}
 * headers stripped unless it presented a {@code qits:system} JWT.
 *
 * <p>Route order {@value #ROUTE_ORDER} puts this ahead of Quarkus' own CORS (-300), authentication
 * (-200) and authorization (-100) handlers.
 */
@ApplicationScoped
public class IngressFilter {

  private static final Logger LOG = Logger.getLogger(IngressFilter.class);

  static final int ROUTE_ORDER = -1_500;

  @Inject IngressConfig config;

  @Inject Idp idp;

  @Inject IdpCalls calls;

  @Inject Credentials credentials;

  @Inject Sessions sessions;

  @Inject WildcardListener wildcardListener;

  @ConfigProperty(name = "quarkus.http.non-application-root-path", defaultValue = "/q")
  String nonApplicationRootPath;

  private List<String> anonymous;

  private List<String> sessionPaths;

  private Misdirected misdirected;

  void register(@Observes Router router) {
    misdirected =
        wildcardListener.wanted()
            ? new Misdirected(Paths.entries(config.hosts()), wildcardListener::arrivedHere)
            : new Misdirected(Paths.entries(config.hosts()));
    sessionPaths = Paths.entries(config.sessionPaths());
    List<String> open = new ArrayList<>(Paths.health(nonApplicationRootPath));
    open.addAll(Paths.entries(config.anonymousPaths()));
    anonymous = List.copyOf(open);
    validate();
    if (!config.auth().enabled() && !config.cors().enabled() && !misdirected.enabled()) {
      return;
    }
    router.route().order(ROUTE_ORDER).handler(this::handle);
    boolean auth = config.auth().enabled();
    LOG.infof(
        "ingress: TLS %s, gate %s, docker realm %s, session paths %s, anonymous %s, CORS %s, hosts %s",
        direct() ? "on" : "off",
        auth ? "on" : "off",
        auth && config.dockerRealm() ? "on" : "off",
        auth ? sessionPaths : List.of(),
        anonymous,
        config.cors().enabled() ? "on" : "off",
        config.hosts().orElse(List.of()));
  }

  /** Refuse to start on a combination that cannot work. There is no fallback mode. */
  void validate() {
    List<String> problems = new ArrayList<>();
    boolean auth = config.auth().enabled();
    // The realm and the session paths are declared once in application.properties and act only
    // while the gate is on, so a service behind the edge (gate off) starts with them declared.
    boolean sessions = auth && !sessionPaths.isEmpty();
    if (auth && (idp.issuers().isEmpty() || idp.dialBase() == null)) {
      problems.add(
          "qits.ingress.auth.enabled needs QITS_DOMAIN (or qits.ingress.idp.url and"
              + " qits.ingress.idp.issuer) to find idp");
    }
    if (sessions && idp.domain().isEmpty()) {
      problems.add("qits.ingress.session-paths needs QITS_DOMAIN for the login page");
    }
    if (sessions && !calls.canIntrospect()) {
      problems.add(
          "qits.ingress.session-paths needs the service's own idp client"
              + " (QITS_RESOURCE_IDP_CLIENT_ID and _SECRET) to introspect sessions");
    }
    if (config.cors().enabled() && idp.domain().isEmpty()) {
      problems.add("qits.ingress.cors.enabled needs QITS_DOMAIN");
    }
    if (config.cors().enabled() && quarkusCors()) {
      problems.add(
          "qits.ingress.cors.enabled and quarkus.http.cors.enabled are both on; turn Quarkus' off");
    }
    if ((auth || direct()) && proxyForwarding()) {
      problems.add(
          "quarkus.http.proxy.proxy-address-forwarding must stay off: a client could forge"
              + " X-Forwarded-Host into login and realm addresses");
    }
    if (!problems.isEmpty()) {
      throw new IllegalStateException("qits-ingress-core: " + String.join("; ", problems));
    }
    if (auth && !calls.canIntrospect()) {
      LOG.warnf(
          "ingress: this service holds no idp client (QITS_RESOURCE_IDP_CLIENT_ID and _SECRET),"
              + " so every %s… token is refused",
          TokenValue.PREFIX);
    }
  }

  /** Whether direct ingress, and with it TLS on 443, is on. */
  private static boolean direct() {
    var config = ConfigProvider.getConfig();
    return DirectIngress.active(name -> config.getOptionalValue(name, String.class).orElse(null));
  }

  private static boolean quarkusCors() {
    var config = ConfigProvider.getConfig();
    return config.getOptionalValue("quarkus.http.cors.enabled", Boolean.class).orElse(false)
        || config.getOptionalValue("quarkus.http.cors", Boolean.class).orElse(false);
  }

  private static boolean proxyForwarding() {
    return ConfigProvider.getConfig()
        .getOptionalValue("quarkus.http.proxy.proxy-address-forwarding", Boolean.class)
        .orElse(false);
  }

  void handle(RoutingContext rc) {
    HttpServerRequest request = rc.request();
    if (misdirected.misdirected(request)) {
      misdirected.answer(request);
      return;
    }
    if (config.cors().enabled() && Cors.handle(rc, idp.domain())) {
      return;
    }
    if (!config.auth().enabled()) {
      rc.next();
      return;
    }
    if (Paths.ambiguous(request.path())) {
      request
          .response()
          .setStatusCode(400)
          .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
          .end("The path holds a dot segment or an escaped slash.\n");
      return;
    }
    if (WebSocketBearer.isUpgrade(request) && WebSocketBearer.offersBearer(request.headers())) {
      String origin = request.getHeader(HttpHeaders.ORIGIN);
      if (!Cors.isLoopback(origin) && !Sessions.admitsOrigin(origin, idp.domain())) {
        request
            .response()
            .setStatusCode(403)
            .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
            .end(
                "The "
                    + WebSocketBearer.MARKER
                    + " subprotocol is accepted from a loopback page or a page under the platform"
                    + " domain only.\n");
        return;
      }
      if (!WebSocketBearer.moveToAuthorization(request.headers())) {
        credentials.challenge(request, "no bearer token after " + WebSocketBearer.MARKER);
        return;
      }
    }
    if (config.dockerRealm() && Credentials.isTokenRequest(request)) {
      credentials.token(request);
      return;
    }
    if (Credentials.carriesCredential(request)) {
      checkCredential(rc);
      return;
    }
    if (Paths.matches(request.path(), anonymous)) {
      pass(rc, false);
      return;
    }
    String cookie = Paths.matches(request.path(), sessionPaths) ? sessions.cookie(request) : null;
    if (cookie == null) {
      refuse(request);
      return;
    }
    if (!cookieMayAct(request)) {
      request
          .response()
          .setStatusCode(403)
          .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
          .end(
              "A session cookie opens a WebSocket or a write only for a page under the platform"
                  + " domain.\n");
      return;
    }
    Future<Sessions.Session> introspected = onOwnContext(sessions.introspect(cookie));
    introspected
        .onSuccess(
            session -> {
              if (session == null) {
                refuse(request);
              } else {
                pass(rc, false);
              }
            })
        .onFailure(
            failure -> {
              LOG.warnf("could not introspect a session: %s", failure.getMessage());
              refuse(request);
            });
  }

  private void checkCredential(RoutingContext rc) {
    HttpServerRequest request = rc.request();
    // Read BEFORE the check, which rewrites an accepted Basic or opaque token into the Bearer JWT
    // it stood for: only a JWT the caller itself presented can make it a service bearer.
    String presented = request.getHeader(HttpHeaders.AUTHORIZATION);
    Future<String> checked = onOwnContext(credentials.check(request));
    checked
        .onSuccess(
            rejection -> {
              if (rejection != null) {
                request.resume();
                credentials.challenge(request, rejection);
                return;
              }
              pass(rc, Credentials.isServiceBearer(presented));
            })
        .onFailure(
            failure -> {
              request.resume();
              if (failure instanceof Credentials.IdpUnreachable) {
                LOG.warnf("%s; answered 503", failure.getMessage());
                credentials.unavailable(request);
                return;
              }
              LOG.errorf(failure, "could not check a credential");
              credentials.challenge(request, "the credential could not be checked");
            });
  }

  /**
   * {@code answer}, completed on this request's own Vert.x context, so whatever continues the
   * request (the service's handlers, its request scope) runs there and nowhere else, whichever
   * context the answer was settled on (qits-3602). An answer already settled on this context, as on
   * every warm path, continues at once, as before.
   */
  private static <T> Future<T> onOwnContext(Future<T> answer) {
    return IdpKeys.onCallersContext(answer);
  }

  /**
   * Whether a request that relies on its session cookie alone may act on it. A safe read (GET,
   * HEAD, OPTIONS) may. A WebSocket upgrade or any other method may only when its page, the
   * {@code Origin} or else the {@code Referer}'s origin, is a private platform page by the CORS rule.
   * Loopback pages never count: a cookie is the browser's, not the page's (cross-site request
   * forgery and WebSocket hijacking).
   */
  boolean cookieMayAct(HttpServerRequest request) {
    boolean safe =
        switch (request.method().name()) {
          case "GET", "HEAD", "OPTIONS" -> true;
          default -> false;
        };
    if (safe && !WebSocketBearer.isUpgrade(request)) {
      return true;
    }
    String page =
        ReservedHeaders.callerOrigin(
            request.getHeader(HttpHeaders.ORIGIN), request.getHeader(HttpHeaders.REFERER));
    return Sessions.admitsOrigin(page, idp.domain());
  }

  /**
   * On to the service, with the reserved namespace cleaned.
   *
   * <p>The request is handed on exactly as paused as it arrived. Quarkus pauses every request when
   * it arrives and resumes it only when a handler reads the body ({@code ResumingRequestWrapper}),
   * so a body waits while this gate asks idp, and while the service's own oidc tenant fetches idp's
   * keys after it. This gate must never call {@code pause()} or {@code resume()} on a request it
   * passes: {@code resume()} lets Vert.x read the request to its end with nobody listening, so a
   * body is lost and a WebSocket upgrade fails with "Request has already been read"; {@code
   * pause()} alone turns off Quarkus' resume-on-read for the rest of the request.
   */
  private static void pass(RoutingContext rc, boolean serviceBearer) {
    HttpServerRequest request = rc.request();
    ReservedHeaders.apply(
        request.headers(),
        ReservedHeaders.callerOrigin(
            request.getHeader(HttpHeaders.ORIGIN), request.getHeader(HttpHeaders.REFERER)),
        serviceBearer);
    rc.next();
  }

  /**
   * A request with no usable credential. A browser on a service with a session gate gets the login
   * page (navigation) or a 401 naming it; a browser must not meet a Basic challenge, which opens
   * its own credential dialog. Everything else gets the challenge.
   */
  private void refuse(HttpServerRequest request) {
    request.resume();
    String fetchMode = request.getHeader(Sessions.FETCH_MODE);
    if (!sessionPaths.isEmpty()
        && (fetchMode != null
            || Sessions.isNavigation(
                request.method(), null, request.getHeader(HttpHeaders.ACCEPT)))) {
      sessions.refuse(request);
      return;
    }
    credentials.challenge(request, Credentials.NO_CREDENTIAL);
  }
}
