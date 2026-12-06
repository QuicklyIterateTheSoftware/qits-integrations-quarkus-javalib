package eu.wohlben.qits.ingress;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * An opaque {@code qits_tok_} value: a row at idp, not a JWT and not a client secret. It is never
 * parsed as a JWT. {@link Credentials} sends it to idp's token introspection and forwards the JWT
 * that comes back. The prefix tells it apart before any other path begins.
 */
final class TokenValue {

  /** The fixed prefix idp puts on every token it issues. */
  static final String PREFIX = "qits_tok_";

  private TokenValue() {}

  /** Whether this presented value is a token: the prefix, and something after it. */
  static boolean isToken(String value) {
    return value != null && value.length() > PREFIX.length() && value.startsWith(PREFIX);
  }

  /**
   * The token an HTTP Basic credential carries as its password, or null when the password is not a
   * token — a client secret, a JWT, nothing at all.
   *
   * <p>Split at the FIRST colon, which is RFC 7617's rule: a user-id cannot contain one, a password
   * can. A value that is not base64 is not a token either, and is left for the existing Basic path
   * to refuse in its own words.
   *
   * @param base64 what follows {@code Basic } in the header, trimmed
   */
  static String fromBasic(String base64) {
    if (base64 == null || base64.isBlank()) {
      return null;
    }
    String decoded;
    try {
      decoded = new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException notBase64) {
      return null;
    }
    int colon = decoded.indexOf(':');
    if (colon < 0) {
      return null;
    }
    String password = decoded.substring(colon + 1);
    return isToken(password) ? password : null;
  }
}
