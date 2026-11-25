package eu.wohlben.qits.trust;

import io.quarkus.oidc.client.OidcClient;
import io.quarkus.oidc.client.OidcClients;
import io.quarkus.oidc.client.runtime.TokensHelper;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The bearer from the named oidc client, {@code quarkus.oidc-client.qits} unless {@code
 * qits.trust.bearer.client} names another — qits-telemetry-core's {@code OidcBearerSource}, the
 * same client and the same {@link TokensHelper} cache-and-refresh.
 *
 * <p>The client is looked up lazily through {@link OidcClients}, never injected with {@code
 * @NamedOidcClient}: a consumer that switches the module or its bearer off may not configure the
 * client at all, and an injection point would make it mandatory. A token this cannot mint is a
 * reason, not an exception: the fetch then goes out bare and the edge's 401 is what the poller's
 * WARN reports, together with this reason.
 */
@Singleton
public class OidcBearerSource implements BearerSource {

  @Inject Instance<OidcClients> clients;

  private final TokensHelper helper = new TokensHelper();

  private volatile OidcClient client;

  @Override
  public Lookup lookup() {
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
      return Lookup.of(
          helper.getTokens(resolved).await().atMost(settings.tokenTimeout()).getAccessToken());
    } catch (RuntimeException e) {
      return Lookup.none("the oidc client '" + name + "' could not mint a token: " + e);
    }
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
