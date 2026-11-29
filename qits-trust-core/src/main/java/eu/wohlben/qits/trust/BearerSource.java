package eu.wohlben.qits.trust;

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
