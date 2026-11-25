package eu.wohlben.qits.auth;

import io.quarkus.security.identity.SecurityIdentity;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * Reads a validated machine token off a {@link SecurityIdentity}. Static and CDI-free, so a filter,
 * a resource method or a plain unit test can all ask the same questions.
 *
 * <p><b>It validates nothing.</b> By the time an identity reaches here, quarkus-oidc has checked the
 * signature, the issuer and the expiry against qits-idp; this class only reports what the token
 * says. An identity with no {@link JsonWebToken} principal — anonymous, or one some other mechanism
 * built — is simply not a machine, which every method below reports as "no" rather than as an error.
 *
 * <p>Most callers want {@link MachineAuth}, which adds the rollout gate and turns a "no" into a
 * status code. Use these methods directly when the decision is more than an equality check.
 */
public final class MachineIdentity {

  /** True when the identity carries a validated machine token. */
  public static boolean isMachine(SecurityIdentity identity) {
    return token(identity) != null;
  }

  /** The token's {@code aud} values, empty when the identity is not a machine. */
  public static Set<String> audiences(SecurityIdentity identity) {
    JsonWebToken jwt = token(identity);
    if (jwt == null || jwt.getAudience() == null) {
      return Set.of();
    }
    return jwt.getAudience();
  }

  /**
   * True when the token is addressed to the platform — {@code qits.auth.machine.platform-audience}
   * (rulings 2026-09-13: one audience for the whole platform). The platform audience is read here
   * through {@link ConfigProvider} rather than taken as a parameter, so the everyday call site
   * names nothing. Use the two-argument overload to pass a known platform audience instead, such as
   * one already read through CDI.
   */
  public static boolean hasAudience(SecurityIdentity identity) {
    return hasAudience(identity, platformAudienceFromConfig());
  }

  /**
   * The same check as {@link #hasAudience(SecurityIdentity)}, with the platform audience given
   * rather than read from config. Package-private: a consuming service always has the audience
   * fixed by config, so only a test — one that wants to vary it without touching config — needs
   * this overload.
   */
  static boolean hasAudience(SecurityIdentity identity, String platformAudience) {
    return platformAudience != null
        && !platformAudience.isBlank()
        && audiences(identity).contains(platformAudience);
  }

  private static String platformAudienceFromConfig() {
    return ConfigProvider.getConfig()
        .getOptionalValue(MachineAuth.PLATFORM_AUDIENCE_KEY, String.class)
        .orElse(null);
  }

  /**
   * A structured claim's value — one of {@link QitsClaims#NAMES}. Empty when the identity is not a
   * machine, or when the claim was not granted to the client.
   */
  public static Optional<String> claim(SecurityIdentity identity, String name) {
    JsonWebToken jwt = token(identity);
    if (jwt == null) {
      return Optional.empty();
    }
    return jwt.claim(name).map(MachineIdentity::asString).filter(v -> !v.isBlank());
  }

  /**
   * True when the claim is present and covers {@code expected}. An absent claim is a mismatch: a
   * token that was never granted a {@code project} may not act on one.
   *
   * <p>A claim value of {@link QitsClaims#ANY} covers every value. That is how a service that acts
   * across all of them holds its claim — qits-artifacts hosts every project's git repositories, so
   * its token says {@code project=*} rather than naming one. The wildcard is read on the token side
   * only: a caller passing {@code "*"} as {@code expected} is asking about a target named {@code
   * "*"} and gets the same equality answer as for any other name.
   */
  public static boolean claimMatches(SecurityIdentity identity, String name, String expected) {
    if (expected == null) {
      return false;
    }
    return claim(identity, name)
        .filter(value -> QitsClaims.ANY.equals(value) || value.equals(expected))
        .isPresent();
  }

  /**
   * Shorthand for the common check: platform audience and right {@code project}.
   */
  public static boolean matchesProject(SecurityIdentity identity, String project) {
    return hasAudience(identity) && claimMatches(identity, QitsClaims.PROJECT, project);
  }

  /**
   * Shorthand for the common check: platform audience and right {@code workspace}.
   */
  public static boolean matchesWorkspace(SecurityIdentity identity, String workspace) {
    return hasAudience(identity) && claimMatches(identity, QitsClaims.WORKSPACE, workspace);
  }

  /**
   * Shorthand for the common check: platform audience and right {@code branch}.
   */
  public static boolean matchesBranch(SecurityIdentity identity, String branch) {
    return hasAudience(identity) && claimMatches(identity, QitsClaims.BRANCH, branch);
  }

  /**
   * The client a token was exchanged for — the {@code sub} of its {@link QitsClaims#ACT} claim. A
   * target that wants to tell a proxied call from a direct one asks this; every other check reads
   * the token exactly as it reads the subject's own.
   *
   * <p>Empty when the token is {@code null}, carries no {@code act}, or carries one that is not an
   * object with a non-blank string {@code sub}: a malformed actor names nobody.
   */
  public static Optional<String> actor(JsonWebToken jwt) {
    if (jwt == null) {
      return Optional.empty();
    }
    Object act = jwt.getClaim(QitsClaims.ACT);
    Object sub;
    if (act instanceof JsonObject json) {
      sub = json.get("sub");
    } else if (act instanceof Map<?, ?> map) {
      sub = map.get("sub");
    } else {
      return Optional.empty();
    }
    String value;
    if (sub instanceof JsonString json) {
      value = json.getString();
    } else if (sub instanceof String string) {
      value = string;
    } else {
      return Optional.empty();
    }
    return value.isBlank() ? Optional.empty() : Optional.of(value);
  }

  private static JsonWebToken token(SecurityIdentity identity) {
    return identity != null && identity.getPrincipal() instanceof JsonWebToken jwt ? jwt : null;
  }

  // quarkus-oidc hands back a plain String; smallrye-jwt hands back a JSON-P value. Both are legal
  // MP-JWT, so both are read rather than one being assumed.
  private static String asString(Object value) {
    return value instanceof JsonString json ? json.getString() : String.valueOf(value);
  }

  private MachineIdentity() {}
}
