package eu.wohlben.qits.publicclaim;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the {@code Cookie} header of a public request (eighth review, qits-3523).
 *
 * <p>A filter that compares names after its own split is not enough: a framework that parses the
 * header again more leniently (Netty, so Vert.x {@code getCookie} and RESTEasy {@code @CookieParam})
 * may find a platform cookie the filter did not see, as in {@code ,qits-session=x}. So the header is
 * parsed strictly (RFC 6265 4.2.1) and written anew from the pairs that parse:
 *
 * <ul>
 *   <li>pairs are separated by {@code ;} and at most one space after it; nothing else;
 *   <li>a name is {@code [A-Za-z0-9_-]{1,64}} exactly: narrower than an RFC token, because some
 *       readers percent-decode a name or turn {@code .} or a space into {@code _};
 *   <li>a value is at most {@value #MAX_VALUE} cookie-octets, optionally in double quotes; nothing
 *       is decoded;
 *   <li>a pair that does not parse is dropped, and so is every platform cookie ({@link
 *       Guard#PLATFORM_COOKIES} and the names given), matched without case and with {@code _}
 *       read as {@code -};
 *   <li>a comma outside a quoted value, more than {@value #MAX_PAIRS} pairs or more than {@value
 *       #MAX_BYTES} bytes in all yields no cookies at all.
 * </ul>
 *
 * The result is {@code name=value; name=value}, or null when no pair is left.
 */
final class PublicCookies {

  static final int MAX_PAIRS = 50;
  static final int MAX_BYTES = 8192;
  static final int MAX_NAME = 64;
  static final int MAX_VALUE = 4096;

  private PublicCookies() {}

  static String build(List<String> values, List<String> drop) {
    int bytes = 0;
    for (String v : values) {
      bytes += v.length();
    }
    if (bytes > MAX_BYTES) {
      return null;
    }
    List<String> kept = new ArrayList<>();
    int pairs = 0;
    for (String value : values) {
      if (hasBareComma(value)) {
        return null;
      }
      String[] parts = value.split(";", -1);
      for (int i = 0; i < parts.length; i++) {
        String p = parts[i];
        if (i > 0 && p.startsWith(" ")) {
          p = p.substring(1);
        }
        if (++pairs > MAX_PAIRS) {
          return null;
        }
        int eq = p.indexOf('=');
        if (eq <= 0) {
          continue;
        }
        String name = p.substring(0, eq);
        String v = p.substring(eq + 1);
        if (!name(name) || v.length() > MAX_VALUE || !cookieValue(v)) {
          continue;
        }
        String key = fold(name);
        if (drop.stream().anyMatch(d -> fold(d).equals(key))
            || Guard.PLATFORM_COOKIES.stream().anyMatch(d -> fold(d).equals(key))) {
          continue;
        }
        kept.add(name + "=" + v);
      }
    }
    return kept.isEmpty() ? null : String.join("; ", kept);
  }

  /** A comma outside double quotes. */
  static boolean hasBareComma(String s) {
    boolean quoted = false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"') {
        quoted = !quoted;
      } else if (c == ',' && !quoted) {
        return true;
      }
    }
    return false;
  }

  /** {@code [A-Za-z0-9_-]{1,MAX_NAME}}. */
  static boolean name(String s) {
    if (s.isEmpty() || s.length() > MAX_NAME) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  /** A name as compared with the platform's: lower case, {@code _} read as {@code -}. */
  static String fold(String name) {
    return name.toLowerCase(java.util.Locale.ROOT).replace('_', '-');
  }

  /** {@code *cookie-octet / ( DQUOTE *cookie-octet DQUOTE )}. */
  static boolean cookieValue(String v) {
    if (v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"') {
      v = v.substring(1, v.length() - 1);
    }
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      boolean octet =
          c == 0x21
              || (c >= 0x23 && c <= 0x2B)
              || (c >= 0x2D && c <= 0x3A)
              || (c >= 0x3C && c <= 0x5B)
              || (c >= 0x5D && c <= 0x7E);
      if (!octet) {
        return false;
      }
    }
    return true;
  }
}
