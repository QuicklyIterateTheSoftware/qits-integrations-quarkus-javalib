package eu.wohlben.qits.ingress;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Where idp is, what it calls itself, and the platform domain everything else is derived from.
 *
 * <p>The issuer and the dial address are two values on purpose. The issuer is compared for equality
 * against every token; the address is only where this process connects. Reading an address as the
 * issuer refused every machine token on the estate once (qits-162), so the two are never merged.
 *
 * <p>Both default from {@code QITS_DOMAIN}: the issuer {@code https://idp.qits.<domain>}, the
 * address {@code https://idp.qits.<domain>/idp}, which is the address every service's own oidc
 * tenant uses. Each can be set, which the suites do to reach the mock idp.
 */
@ApplicationScoped
public class Idp {

  @Inject IngressConfig config;

  /** The domain, lower case, without dots at either end; empty when none is stated. */
  public String domain() {
    return domain(config.domain());
  }

  static String domain(Optional<String> configured) {
    String domain = configured.orElse("").strip().toLowerCase(Locale.ROOT);
    while (domain.startsWith(".")) {
      domain = domain.substring(1);
    }
    while (domain.endsWith(".")) {
      domain = domain.substring(0, domain.length() - 1);
    }
    return domain;
  }

  /** Every {@code iss} an accepted token may carry: the one issuer. Empty when none is known. */
  public List<String> issuers() {
    String issuer = issuer(config.idp().issuer(), domain());
    return issuer == null ? List.of() : List.of(issuer);
  }

  static String issuer(Optional<String> configured, String domain) {
    if (configured.isPresent() && !configured.get().isBlank()) {
      return configured.get().strip();
    }
    return domain.isEmpty() ? null : "https://idp.qits." + domain;
  }

  /** The base this process connects to, without a trailing slash; null when none is known. */
  public String dialBase() {
    return dialBase(config.idp().url(), domain());
  }

  static String dialBase(Optional<String> configured, String domain) {
    String url;
    if (configured.isPresent() && !configured.get().isBlank()) {
      url = configured.get().strip();
    } else if (!domain.isEmpty()) {
      url = "https://idp.qits." + domain + "/idp";
    } else {
      return null;
    }
    while (url.endsWith("/")) {
      url = url.substring(0, url.length() - 1);
    }
    return url;
  }

  /** {@code <dial>/.well-known/openid-configuration}; the key set is the {@code jwks_uri} in it. */
  public String discoveryUri() {
    return dialBase() + "/.well-known/openid-configuration";
  }

  /** {@code <dial>/token}: RFC 6749 {@code client_credentials}, form encoded. */
  public String tokenEndpoint() {
    return dialBase() + "/token";
  }

  /** {@code <dial>/api/sessions/introspect}: a session cookie in, its user out. */
  public String sessionIntrospectionEndpoint() {
    return dialBase() + "/api/sessions/introspect";
  }

  /** {@code <dial>/api/tokens/introspect}: a {@code qits_tok_} value in, the JWT for it out. */
  public String tokenIntrospectionEndpoint() {
    return dialBase() + "/api/tokens/introspect";
  }

  /**
   * The origin of idp's login page, {@code https://idp.qits.<domain>}: where a browser without a
   * session is sent.
   */
  public String loginOrigin() {
    return "https://idp.qits." + domain();
  }
}
