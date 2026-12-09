package eu.wohlben.qits.ingress;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Every switch of qits-ingress-core. Each feature is off by default, so a service that adds the jar
 * and sets nothing behaves exactly as before. Defaults that read the environment live in this
 * jar's {@code META-INF/microprofile-config.properties}.
 */
@ConfigMapping(prefix = "qits.ingress")
public interface IngressConfig {

  /**
   * The platform domain ({@code QITS_DOMAIN}). Origins, the login page, the idp address and the
   * issuer are derived from it. Required by every feature that needs one; checked at startup.
   */
  Optional<String> domain();

  /**
   * TLS on 443. It runs only when the deployer sets {@code QITS_TLS_CERT_FILE} and {@code
   * QITS_TLS_KEY_FILE} ({@link DirectIngress}); there is no build-time switch.
   */
  Tls tls();

  /**
   * The gate: the credential normaliser, default deny, the 401 challenges, the WebSocket bearer
   * subprotocol and the {@code X-Qits-*} strip.
   */
  Auth auth();

  /**
   * Paths served without a credential, on top of the health paths. An entry is an exact path, or
   * a prefix written as {@code /prefix/*}. Only a canonical spelling of a path matches.
   */
  Optional<List<String>> anonymousPaths();

  /**
   * The docker {@code /token} realm and the realm challenge. Acts only while the gate is on.
   */
  @WithDefault("false")
  boolean dockerRealm();

  /**
   * Paths that serve pages: a request with no credential there may pass with a live {@code
   * qits-session} cookie. Same entry syntax as {@link #anonymousPaths()}. Empty: no session gate.
   * Acts only while the gate is on.
   */
  Optional<List<String>> sessionPaths();

  /** The session gate's details. */
  Sessions sessions();

  /** CORS for the platform's private pages and for loopback pages. */
  Cors cors();

  /**
   * The names this service answers on TLS, for example {@code mirror.qits.example.com}. A TLS
   * request for any other Host gets 421. Empty: no check. The plain port is never checked. In
   * direct ingress the default is the deployer's {@code QITS_SERVED_HOSTS}.
   */
  Optional<List<String>> hosts();

  /** Where idp is and how it is asked. */
  Idp idp();

  /** Shutdown linger. The delay itself is {@code qits.ingress.shutdown.delay}, see the README. */
  Shutdown shutdown();

  /** TLS settings. */
  interface Tls {

    /**
     * The off switch of direct ingress ({@code QITS_INGRESS_TLS_ENABLED}). {@code false} keeps TLS,
     * and everything {@link DirectIngress} adds with it, off even when the deployer hands over the
     * certificate. {@code true} turns nothing on by itself: the certificate files decide.
     */
    @WithDefault("true")
    boolean enabled();

    /** How often the file source looks for a new certificate. */
    @WithDefault("1m")
    Duration reloadPeriod();

    /**
     * Opt-in, for a service whose own TLS listener stays as it is (qits-certificates' key listener
     * on 8443). {@code true}: the wildcard certificate is served by a listener of this module's
     * own on {@link #separatePort}, which hands every request to the same router; {@link
     * DirectIngress} then leaves {@code quarkus.http.ssl-port} and {@code
     * quarkus.http.tls-configuration-name} alone, and 421 is checked on that listener only.
     * {@code false}: the HTTP server's TLS port serves the wildcard certificate.
     */
    @WithDefault("false")
    boolean separateListener();

    /** The port of the separate listener. */
    @WithDefault("443")
    int separatePort();
  }

  /** Gate settings. */
  interface Auth {

    @WithDefault("false")
    boolean enabled();

    /** The one audience a token must carry. */
    @WithDefault("qits-platform")
    String audience();

    @WithDefault("30")
    long clockSkewSeconds();

    /** How long an accepted client id and secret is believed. Refusals are never cached. */
    @WithDefault("300s")
    Duration basicCacheTtl();

    @WithDefault("1024")
    int basicCacheSize();

    /** How long idp's answer about a {@code qits_tok_} value is believed, refusals included. */
    @WithDefault("15s")
    Duration tokenCacheTtl();

    @WithDefault("1024")
    int tokenCacheSize();
  }

  /** Session gate settings. */
  interface Sessions {

    @WithDefault(eu.wohlben.qits.ingress.Sessions.SESSION_COOKIE)
    String cookieName();

    @WithDefault("/idp/login")
    String loginPath();

    @WithDefault("30s")
    Duration cacheTtl();

    @WithDefault("1024")
    int cacheSize();

    /** How long a cached session still answers while idp cannot be reached. */
    @WithDefault("60s")
    Duration staleGrace();
  }

  /** CORS settings. */
  interface Cors {

    @WithDefault("false")
    boolean enabled();
  }

  /** idp settings. */
  interface Idp {

    /** The base the service dials. Default {@code https://idp.qits.<domain>/idp}. */
    Optional<String> url();

    /** The one accepted {@code iss}. Default {@code https://idp.qits.<domain>}. */
    Optional<String> issuer();

    /**
     * The service's own idp client, used to introspect {@code qits_tok_} values and session
     * cookies. Default {@code QITS_RESOURCE_IDP_CLIENT_ID} and {@code _SECRET}.
     */
    Optional<String> clientId();

    Optional<String> clientSecret();

    /** One attempt's bound, connection included. */
    @WithDefault("5s")
    Duration callTimeout();

    /** How long connection failures are retried before idp counts as unreachable. */
    @WithDefault("45s")
    Duration retryWindow();

    /** The shortest gap between two key set fetches for an unknown {@code kid}. */
    @WithDefault("5s")
    Duration jwksRefreshCooldown();
  }

  /** Shutdown settings. */
  interface Shutdown {

    /**
     * Quarkus' shutdown delay ({@code quarkus.shutdown.delay}): after SIGTERM the service keeps
     * serving and reports not ready for this long. Absent: no delay.
     */
    Optional<Duration> delay();

    /** How long the process waits at the very end, so the kernel can flush the last answers. */
    @WithDefault("0s")
    Duration linger();
  }
}
