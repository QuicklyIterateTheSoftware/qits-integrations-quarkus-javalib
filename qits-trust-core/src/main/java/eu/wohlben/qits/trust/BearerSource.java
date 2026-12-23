package eu.wohlben.qits.trust;

import java.net.URI;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Where a fetch's bearer comes from. One method, so the poller can be proven against a token that
 * changes on command, without an idp.
 */
@FunctionalInterface
public interface BearerSource {

  /** A source that never has a token — the opt-out ({@code qits.trust.bearer.enabled=false}). */
  BearerSource NONE = () -> Lookup.none(TrustSettings.BEARER_ENABLED + " is false");

  /** The current token, or why there is none. Must return within a bounded time. */
  Lookup lookup();

  /**
   * A token minted afresh rather than the one held, after a door refused the held one with 401
   * (qits-2815): an exp the holder misjudged, a key the idp rotated, a revoked grant. Must return
   * within a bounded time. A source with nothing to refresh answers {@link #lookup()}.
   */
  default Lookup refresh() {
    return lookup();
  }

  /**
   * This source for requests to {@code url}, or one that never has a token when that is a public
   * host ({@link PublicHosts}, qits-5005). The clients that use it follow no redirect.
   */
  default BearerSource to(URI url) {
    String domain =
        ConfigProvider.getConfig().getOptionalValue("QITS_DOMAIN", String.class).orElse("");
    return to(url, domain);
  }

  /** {@link #to(URI)} with the platform domain given. */
  default BearerSource to(URI url, String domain) {
    return PublicHosts.isPublicAddress(url.toString(), domain)
        ? () -> Lookup.none(url.getAuthority() + " is a public host, which gets no platform token")
        : this;
  }

  /** A token, or the reason there is none. Exactly one of the two is non-null. */
  record Lookup(String token, String reason) {

    public static Lookup of(String token) {
      return token == null || token.isBlank()
          ? none("the oidc client answered an empty access token")
          : new Lookup(token, null);
    }

    public static Lookup none(String reason) {
      return new Lookup(null, reason);
    }

    public boolean present() {
      return token != null;
    }
  }
}
