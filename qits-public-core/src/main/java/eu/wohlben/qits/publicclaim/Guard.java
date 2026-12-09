package eu.wohlben.qits.publicclaim;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What the client lets through from qits-public, which sees public traffic in plain text and is
 * treated as hostile (qits-3523). The same rules as Go's {@code publicclaim/guard.go}.
 *
 * @param publicHost the {@code Host} and {@code X-Forwarded-Host} the service sees
 * @param extraHeaders request headers, by exact name, that pass on top of {@link #ALLOWED}
 * @param maxHeaderBytes the request line and headers of one request
 * @param maxBodyBytes one request body
 * @param headerTimeout the wait for the request line and headers
 * @param bodyTimeout the wait for the body, after the headers
 * @param idleTimeout a stream on which no byte moved either way for this long is cut
 * @param maxStreams streams served at a time, over every session
 * @param maxRequestDuration every request ends this long after it came, the answer included (event
 *     streams too); qits-public's {@code QITS_PUBLIC_MAX_REQUEST_DURATION} default
 */
public record Guard(
    String publicHost,
    List<String> extraHeaders,
    int maxHeaderBytes,
    long maxBodyBytes,
    Duration headerTimeout,
    Duration bodyTimeout,
    Duration idleTimeout,
    int maxStreams,
    Duration maxRequestDuration) {

  public static final int DEFAULT_MAX_HEADER_BYTES = 16 * 1024;
  public static final long DEFAULT_MAX_BODY_BYTES = 10L * 1024 * 1024;
  public static final Duration DEFAULT_HEADER_TIMEOUT = Duration.ofSeconds(10);
  public static final Duration DEFAULT_BODY_TIMEOUT = Duration.ofSeconds(60);
  public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(60);
  public static final int DEFAULT_MAX_STREAMS = 64;
  public static final Duration DEFAULT_MAX_REQUEST_DURATION = Duration.ofMinutes(5);

  /** The claimed prefix the request matched; set by the client on every public request. */
  public static final String PREFIX_HEADER = "X-Qits-Public-Prefix";

  /**
   * The end-to-end request headers that reach the service, lower case. Every other header is
   * dropped. traceparent and tracestate are not here: a public caller does not join the platform's
   * traces. Authorization is not here, and {@code cookie} loses the {@link #PLATFORM_COOKIES}: a
   * public request is anonymous, whatever it carries.
   */
  public static final Set<String> ALLOWED =
      Set.of(
          "accept", "accept-charset", "accept-encoding", "accept-language",
          "cache-control", "pragma",
          "content-type", "content-encoding", "content-language",
          "cookie", "user-agent", "origin", "referer",
          "if-match", "if-none-match", "if-modified-since", "if-unmodified-since", "if-range",
          "range", "dnt", "upgrade-insecure-requests",
          "sec-fetch-dest", "sec-fetch-mode", "sec-fetch-site", "sec-fetch-user");

  /**
   * The platform's own cookies, never passed on with a public request. They are qits-ingress-core's
   * {@code Sessions.SESSION_COOKIE} and {@code Sessions.DEVICE_COOKIE}; this module does not
   * depend on that one, so {@code PlatformCookiesTest} reads them from its source.
   */
  static final List<String> PLATFORM_COOKIES = List.of("qits-session", "qits-device");

  /** The client hints, Sec-CH-UA and the like. */
  static final String ALLOWED_PREFIX = "sec-ch-";

  static final Set<String> HOP_BY_HOP =
      Set.of(
          "connection", "keep-alive", "proxy-connection", "te", "trailer", "transfer-encoding",
          "upgrade", "proxy-authorization", "proxy-authenticate");

  /** qits-public's prefix grammar. */
  static final Pattern PREFIX = Pattern.compile("(/[a-z0-9][a-z0-9._-]*)+");

  /**
   * Null or zero means the default; a negative value is refused, so no bound can be turned off.
   */
  public Guard {
    extraHeaders = extraHeaders == null ? List.of() : List.copyOf(extraHeaders);
    for (String name : extraHeaders) {
      String lower = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
      if (lower.isEmpty()
          || !lower.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')
          || lower.startsWith("x-qits-")
          || lower.startsWith("x-forwarded-")
          || lower.equals("forwarded")
          || lower.equals("host")
          || lower.equals("authorization")
          || lower.equals("content-length")
          || HOP_BY_HOP.contains(lower)) {
        throw new IllegalArgumentException(
            "extra header '" + name + "': name one header exactly; never a wildcard, '_',"
                + " X-Qits-*, X-Forwarded-*, Forwarded, Host, Authorization or a hop-by-hop header");
      }
    }
    extraHeaders = extraHeaders.stream().map(n -> n.strip().toLowerCase(Locale.ROOT)).toList();
    maxHeaderBytes = positive("max-header-bytes", maxHeaderBytes, DEFAULT_MAX_HEADER_BYTES);
    maxBodyBytes = maxBodyBytes < 0 ? fail("max-body-bytes") : maxBodyBytes == 0 ? DEFAULT_MAX_BODY_BYTES : maxBodyBytes;
    headerTimeout = duration("header-timeout", headerTimeout, DEFAULT_HEADER_TIMEOUT);
    bodyTimeout = duration("body-timeout", bodyTimeout, DEFAULT_BODY_TIMEOUT);
    idleTimeout = duration("idle-timeout", idleTimeout, DEFAULT_IDLE_TIMEOUT);
    maxStreams = positive("max-streams", maxStreams, DEFAULT_MAX_STREAMS);
    maxRequestDuration =
        duration("max-request-duration", maxRequestDuration, DEFAULT_MAX_REQUEST_DURATION);
  }

  /** The same bounds, with this public host. */
  public Guard withPublicHost(String host) {
    return new Guard(host, extraHeaders, maxHeaderBytes, maxBodyBytes, headerTimeout, bodyTimeout,
        idleTimeout, maxStreams, maxRequestDuration);
  }

  /** Every bound at its default. */
  public static Guard defaults(String publicHost) {
    return new Guard(publicHost, null, 0, 0, null, null, null, 0, null);
  }

  private static int positive(String name, int v, int def) {
    if (v < 0) {
      fail(name);
    }
    return v == 0 ? def : v;
  }

  private static Duration duration(String name, Duration d, Duration def) {
    if (d != null && d.isNegative()) {
      fail(name);
    }
    return d == null || d.isZero() ? def : d;
  }

  private static long fail(String name) {
    throw new IllegalArgumentException(name + " is negative; no bound can be turned off");
  }

  /**
   * The cookies of these Cookie header values without the ones named in {@code drop} (matched
   * without case, as some readers do), joined into one value; null when none is left.
   */
  static String withoutCookies(List<String> values, List<String> drop) {
    StringBuilder out = new StringBuilder();
    for (String value : values) {
      for (String pair : value.split(";")) {
        String p = pair.strip();
        if (p.isEmpty()) {
          continue;
        }
        int eq = p.indexOf('=');
        String name = (eq < 0 ? p : p.substring(0, eq)).strip();
        if (drop.stream().anyMatch(name::equalsIgnoreCase)) {
          continue;
        }
        if (out.length() > 0) {
          out.append("; ");
        }
        out.append(p);
      }
    }
    return out.length() == 0 ? null : out.toString();
  }

  /** Whether a header from qits-public reaches the service. A name with '_' never does. */
  boolean allows(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    if (lower.indexOf('_') >= 0) {
      return false;
    }
    return ALLOWED.contains(lower) || extraHeaders.contains(lower) || lower.startsWith(ALLOWED_PREFIX);
  }

  /**
   * The raw request path decoded, or null when it could mean another path to some reader: ';'
   * parameters, an encoded '/', '\' or ';', a '\', control bytes, empty segments, dot segments
   * (also encoded), or a malformed escape.
   */
  static String canonicalPath(String raw) {
    if (raw == null || raw.isEmpty() || raw.charAt(0) != '/') {
      return null;
    }
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == ';' || c == '\\' || c == '#' || c <= 0x20 || c >= 0x7f) {
        return null;
      }
    }
    String lower = raw.toLowerCase(Locale.ROOT);
    if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%3b")) {
      return null;
    }
    byte[] out = new byte[raw.length()];
    int n = 0;
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == '%') {
        if (i + 2 >= raw.length()) {
          return null;
        }
        int hi = Character.digit(raw.charAt(i + 1), 16);
        int lo = Character.digit(raw.charAt(i + 2), 16);
        if (hi < 0 || lo < 0) {
          return null;
        }
        int b = hi * 16 + lo;
        if (b < 0x20 || b == 0x7f) {
          return null;
        }
        out[n++] = (byte) b;
        i += 2;
      } else {
        out[n++] = (byte) c;
      }
    }
    String decoded;
    try {
      // Strict: bytes that are not valid UTF-8, overlong forms such as %c0%ae among them, refuse.
      decoded =
          java.nio.charset.StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
              .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
              .decode(java.nio.ByteBuffer.wrap(out, 0, n))
              .toString();
    } catch (java.nio.charset.CharacterCodingException e) {
      return null;
    }
    if (decoded.indexOf('%') >= 0) {
      return null; // a double encoding such as %252e or %252f
    }
    String trimmed = decoded.endsWith("/") ? decoded.substring(0, decoded.length() - 1) : decoded;
    if (trimmed.isEmpty()) {
      return decoded;
    }
    for (String segment : trimmed.substring(1).split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        return null;
      }
    }
    return decoded;
  }

  /** The longest prefix that covers the path on a segment boundary, or null. */
  static String match(String path, List<String> prefixes) {
    String best = null;
    for (String p : prefixes) {
      if ((path.equals(p) || path.startsWith(p + "/")) && (best == null || p.length() > best.length())) {
        best = p;
      }
    }
    return best;
  }

  /** Whether two prefixes are equal or one lies under the other. */
  static boolean overlaps(String a, String b) {
    return a.equals(b) || a.startsWith(b.endsWith("/") ? b : b + "/") || b.startsWith(a.endsWith("/") ? a : a + "/");
  }
}
