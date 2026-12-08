package eu.wohlben.qits.publicclaim;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The service's {@code .config/qits/public.yml} (qits-3262 C1), read with the deployer's rules
 * ({@code PublicDeclarationParser} in qits-deployments-service), so the service claims exactly what
 * the deployer handed qits-public:
 *
 * <pre>
 * version: 1
 * claims:
 *   - prefix: /onboarding/api/redeem
 * </pre>
 *
 * Every rule refuses the whole file: version 1, known keys only, no key or prefix twice, prefixes
 * {@code /seg(/seg)*} with segments {@code [a-z0-9][a-z0-9._-]*}, none of qits-public's own.
 */
public final class ClaimFile {

  /** qits-public's own prefixes: none of them, nor anything below, may be claimed. */
  static final List<String> RESERVED = List.of("/q", "/.well-known");

  private static final Pattern PREFIX = Pattern.compile("(/[a-z0-9][a-z0-9._-]*)+");
  private static final Set<String> TOP_KEYS = Set.of("version", "claims");

  private ClaimFile() {}

  /** The file a deployment reads: {@code public.<variant>.yml} for a variant, else public.yml. */
  public static String name(String variant) {
    return variant == null || variant.isBlank() ? "public.yml" : "public." + variant.strip() + ".yml";
  }

  /**
   * The prefixes in file order.
   *
   * @param source how the file is named in a refusal
   * @throws IllegalArgumentException naming the file and the line
   */
  public static List<String> parse(String yaml, String source) {
    String version = null;
    boolean claimsSeen = false;
    boolean inClaims = false;
    Set<String> seen = new HashSet<>();
    List<String> prefixes = new ArrayList<>();
    String[] lines = yaml == null ? new String[0] : yaml.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      int n = i + 1;
      String raw = stripComment(lines[i]);
      if (raw.isBlank()) {
        continue;
      }
      if (raw.indexOf('\t') >= 0) {
        throw error(source, n, "tabs are not allowed");
      }
      String line = raw.strip();
      if (raw.charAt(0) != ' ') {
        inClaims = false;
        int colon = line.indexOf(':');
        if (colon < 1) {
          throw error(source, n, "expected `key: value`");
        }
        String key = line.substring(0, colon).strip();
        String value = unquote(line.substring(colon + 1).strip());
        if (!TOP_KEYS.contains(key)) {
          throw error(source, n, "unknown key `" + key + "` — only version and claims");
        }
        if (!seen.add(key)) {
          throw error(source, n, "duplicate key `" + key + "`");
        }
        if (key.equals("version")) {
          version = value;
        } else {
          claimsSeen = true;
          if (value.equals("[]")) {
            continue;
          }
          if (!value.isEmpty()) {
            throw error(source, n, "`claims` is a list of `- prefix: /…` lines, or []");
          }
          inClaims = true;
        }
        continue;
      }
      if (!inClaims) {
        throw error(source, n, "an indented line belongs under `claims:`");
      }
      if (!line.startsWith("- ")) {
        throw error(source, n, "each claim is one `- prefix: /…` line");
      }
      String entry = line.substring(2).strip();
      int colon = entry.indexOf(':');
      if (colon < 1) {
        throw error(source, n, "each claim is one `- prefix: /…` line");
      }
      String key = entry.substring(0, colon).strip();
      if (!key.equals("prefix")) {
        throw error(source, n, "unknown claim key `" + key + "` — only prefix");
      }
      String prefix = unquote(entry.substring(colon + 1).strip());
      if (!PREFIX.matcher(prefix).matches()) {
        throw error(source, n, "`" + prefix + "` is not a prefix: /seg(/seg)*, no trailing slash");
      }
      for (String reserved : RESERVED) {
        if (prefix.equals(reserved) || prefix.startsWith(reserved + "/")) {
          throw error(source, n, "`" + prefix + "` is reserved for qits-public");
        }
      }
      if (prefixes.contains(prefix)) {
        throw error(source, n, "`" + prefix + "` is claimed twice");
      }
      prefixes.add(prefix);
    }
    if (version == null) {
      throw new IllegalArgumentException(source + ": `version: 1` is required");
    }
    if (!version.equals("1")) {
      throw new IllegalArgumentException(source + ": `version: " + version + "` — only version 1 is known");
    }
    if (!claimsSeen) {
      throw new IllegalArgumentException(source + ": `claims` is required (write `claims: []` for none)");
    }
    return List.copyOf(prefixes);
  }

  private static String stripComment(String line) {
    int hash = line.indexOf(" #");
    String kept = line.startsWith("#") ? "" : hash >= 0 ? line.substring(0, hash) : line;
    return kept.stripTrailing();
  }

  private static String unquote(String value) {
    if (value.length() >= 2
        && ((value.startsWith("\"") && value.endsWith("\""))
            || (value.startsWith("'") && value.endsWith("'")))) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }

  private static IllegalArgumentException error(String source, int line, String message) {
    return new IllegalArgumentException(source + " line " + line + ": " + message);
  }
}
