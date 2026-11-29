package eu.wohlben.qits.trust;

import io.quarkus.oidc.client.OidcClient;
import io.quarkus.oidc.client.OidcClients;
import io.quarkus.oidc.client.Tokens;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The bearer from the named oidc client, {@code quarkus.oidc-client.qits} unless {@code
 * qits.trust.bearer.client} names another.
 *
 * <p>The client is looked up lazily through {@link OidcClients}, never injected with {@code
 * @NamedOidcClient}: a consumer that switches the module or its bearer off may not configure the
 * client at all, and an injection point would make it mandatory. A token this cannot mint is a
 * reason, not an exception: the fetch then goes out bare and the edge's 401 is what the poller's
 * WARN reports, together with this reason.
 *
 * <p><b>Renewed before its {@code exp}, not at it</b> (qits-2815). The token is held and handed out
 * until {@link #SKEW_SECONDS} (or the client's own {@code refresh-token-time-skew}, if longer)
 * before it expires. Quarkus' {@code TokensHelper}, which this used before, renews only once {@code
 * now > exp} in whole seconds, so within the exp second it hands out a token every resource server
 * refuses — and a ten-minute poll against an idp token of one hour lands in exactly that second on
 * every sixth fetch: an hourly 401 at qits-certificates. {@link #refresh()} mints regardless of
 * what is held, for the 401 that still happens (a rotated key, a revoked client).
 */
@Singleton
public class OidcBearerSource implements BearerSource {

  /** How long before its {@code exp} a held token is renewed when the client configures less. */
  static final long SKEW_SECONDS = 30;

  @Inject Instance<OidcClients> clients;

  private volatile OidcClient client;

  private volatile Tokens held;

  @Override
  public Lookup lookup() {
    return mint(false);
  }

  @Override
  public Lookup refresh() {
    return mint(true);
  }

  private Lookup mint(boolean fresh) {
    TrustSettings settings = TrustSettings.read();
    String name = settings.client();
    if (!enabled(name)) {
      return Lookup.none("quarkus.oidc-client." + name + ".client-enabled is false");
    }
    try {
      OidcClient resolved = resolve(name);
      if (resolved == null) {
        return Lookup.none("no oidc client named '" + name + "' is configured");
      }
      Tokens current = held;
      if (fresh || !usable(current, System.currentTimeMillis() / 1000)) {
        current = resolved.getTokens().await().atMost(settings.tokenTimeout());
        held = current;
      }
      return Lookup.of(current == null ? null : current.getAccessToken());
    } catch (RuntimeException e) {
      return Lookup.none("the oidc client '" + name + "' could not mint a token: " + e);
    }
  }

  /**
   * Whether {@code tokens} may still be sent at {@code nowSeconds}: it has an access token, and its
   * {@code exp} (when the grant named one) is more than the skew away.
   */
  static boolean usable(Tokens tokens, long nowSeconds) {
    if (tokens == null || tokens.getAccessToken() == null || tokens.getAccessToken().isBlank()) {
      return false;
    }
    Long expiresAt = tokens.getAccessTokenExpiresAt();
    if (expiresAt == null) {
      return true;
    }
    Long configured = tokens.getRefreshTokenTimeSkew();
    long skew = configured == null ? SKEW_SECONDS : Math.max(configured, SKEW_SECONDS);
    return nowSeconds + skew < expiresAt;
  }

  private OidcClient resolve(String name) {
    OidcClient current = client;
    if (current == null && clients.isResolvable()) {
      current = clients.get().getClient(name);
      client = current;
    }
    return current;
  }

  /** The extension's own switch; Quarkus' default for it is {@code true}. */
  private static boolean enabled(String name) {
    return ConfigProvider.getConfig()
        .getOptionalValue("quarkus.oidc-client." + name + ".client-enabled", Boolean.class)
        .orElse(true);
  }
}
