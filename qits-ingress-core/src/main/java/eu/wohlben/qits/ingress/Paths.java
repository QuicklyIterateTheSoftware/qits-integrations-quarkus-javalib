package eu.wohlben.qits.ingress;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Path rules for the anonymous carve-outs.
 *
 * <p>A carve-out (health, {@code qits.ingress.anonymous-paths}, the session paths) matches only a
 * {@link #canonical} spelling. Vert.x routes on the normalised path, so {@code //q/metrics}, {@code
 * /%71/metrics} or {@code /x/../q/metrics} would pass a prefix test on {@code /q/health/} and still
 * reach {@code /q/metrics} (qits-2229 on the edge). A spelling a normaliser could rewrite is simply
 * not exempt; it meets the credential check.
 */
final class Paths {

  /**
   * One npm scoped package name as a single path segment, {@code @scope%2fname}. npm, pnpm and yarn
   * ask for a scoped packument that way: the registry protocol writes the slash escaped (qits-3325).
   */
  private static final Pattern NPM_SCOPED =
      Pattern.compile("@[A-Za-z0-9][A-Za-z0-9._~-]*%2[Ff][A-Za-z0-9][A-Za-z0-9._~-]*");

  private Paths() {}

  /**
   * Whether {@code raw} is spelled the one way every normaliser agrees on, so that a prefix
   * compared against it means the same thing here and upstream. True only when all of these hold:
   *
   * <ul>
   *   <li>it starts with {@code /};
   *   <li>it holds no {@code //} — Vert.x collapses one, so {@code //q/health} is {@code /q/health}
   *       to the router;
   *   <li>it holds no {@code \} — a slash to more than one parser, whatever RFC 3986 says;
   *   <li>no segment is {@code .} or {@code ..}, literally or percent-encoded ({@code %2e}, {@code
   *       .%2E}, …) — {@code /idp/../q/health} starts with the {@code /idp/} prefix and IS {@code
   *       /q/health} upstream;
   *   <li>no {@code %XX} decodes to an unreserved character ({@code A-Za-z0-9-._~}), which a
   *       normaliser is entitled to decode in place ({@code /%71/health} is {@code /q/health}), nor
   *       to {@code /} or {@code \}, which some decode into a separator;
   *   <li>every {@code %} is followed by two hex digits — a malformed escape is read differently by
   *       every parser that meets it, which is reason enough to trust none of them.
   * </ul>
   *
   * Any other escape — {@code %20}, {@code %3A}, a UTF-8 byte — is canonical: no normaliser changes
   * what it means, so a prefix check against it is sound.
   */
  static boolean canonical(String raw) {
    if (raw == null || !raw.startsWith("/") || raw.contains("//") || raw.indexOf('\\') >= 0) {
      return false;
    }
    for (int i = 0; i < raw.length(); i++) {
      if (raw.charAt(i) != '%') {
        continue;
      }
      if (i + 2 >= raw.length()) {
        return false;
      }
      int high = Character.digit(raw.charAt(i + 1), 16);
      int low = Character.digit(raw.charAt(i + 2), 16);
      if (high < 0 || low < 0) {
        return false;
      }
      char decoded = (char) (high * 16 + low);
      if (unreserved(decoded) || decoded == '/' || decoded == '\\') {
        return false;
      }
      i += 2;
    }
    for (String segment : raw.split("/", -1)) {
      // The escape rule above already refuses %2e, so this reads the literal dots; it decodes them
      // anyway so the rule stands on its own if that one is ever relaxed.
      String dots = segment.replace("%2e", ".").replace("%2E", ".");
      if (dots.equals(".") || dots.equals("..")) {
        return false;
      }
    }
    return true;
  }

  /** RFC 3986 §2.3's unreserved set: the characters an escape may be decoded to in place. */
  private static boolean unreserved(char c) {
    return (c >= 'A' && c <= 'Z')
        || (c >= 'a' && c <= 'z')
        || (c >= '0' && c <= '9')
        || c == '-'
        || c == '.'
        || c == '_'
        || c == '~';
  }

  /**
   * Read configured path entries: blanks dropped, each stripped. An entry is an exact path, or a
   * prefix written {@code /prefix/*}, which matches {@code /prefix} and everything under it.
   */
  static List<String> entries(Optional<List<String>> configured) {
    List<String> read = new ArrayList<>();
    for (String entry : configured.orElse(List.of())) {
      if (entry != null && !entry.isBlank()) {
        read.add(entry.strip());
      }
    }
    return List.copyOf(read);
  }

  /** Whether a canonical {@code path} matches one of the {@link #entries}. */
  static boolean matches(String path, List<String> entries) {
    if (!canonical(path)) {
      return false;
    }
    for (String entry : entries) {
      if (entry.endsWith("/*")) {
        String base = entry.substring(0, entry.length() - 2);
        if (path.equals(base) || path.startsWith(base + "/")) {
          return true;
        }
      } else if (path.equals(entry)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The health entries under Quarkus' non-application root: {@code /q/health} and everything under
   * it. A relative root ({@code q}) is read as Quarkus reads it, under {@code /}.
   */
  static List<String> health(String nonApplicationRoot) {
    String root = nonApplicationRoot == null || nonApplicationRoot.isBlank() ? "/q" : nonApplicationRoot.strip();
    if (!root.startsWith("/")) {
      root = "/" + root;
    }
    while (root.length() > 1 && root.endsWith("/")) {
      root = root.substring(0, root.length() - 1);
    }
    return List.of((root.equals("/") ? "" : root) + "/health/*");
  }

  /**
   * Whether a raw path holds a dot segment (literal or escaped) or an escaped slash or backslash.
   * The gate refuses such a path with 400 before any matching, so the matcher and the router can
   * never read two different paths out of one request.
   *
   * <p>One escaped slash is not ambiguous: a path segment that is exactly one npm scoped name,
   * {@code @scope%2fname}, because that is how the registry protocol asks for a scoped packument
   * and refusing it broke every scoped package (qits-3325). It stays sound because {@link
   * #canonical} still refuses every {@code %2f}, so such a path can never match an anonymous or
   * session carve-out and always meets the credential check. A {@code %5c} or a backslash is
   * refused even inside a segment that looks scoped.
   */
  static boolean ambiguous(String raw) {
    if (raw == null) {
      return false;
    }
    String lower = raw.toLowerCase(java.util.Locale.ROOT);
    if (lower.contains("%5c") || raw.indexOf('\\') >= 0) {
      return true;
    }
    for (String segment : raw.split("/", -1)) {
      if (segment.toLowerCase(java.util.Locale.ROOT).contains("%2f")
          && !NPM_SCOPED.matcher(segment).matches()) {
        return true;
      }
    }
    for (String segment : lower.split("/", -1)) {
      String dots = segment.replace("%2e", ".");
      if (dots.equals(".") || dots.equals("..")) {
        return true;
      }
    }
    return false;
  }
}
