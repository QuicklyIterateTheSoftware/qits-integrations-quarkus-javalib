package eu.wohlben.qits.ingress;

import io.vertx.core.MultiMap;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The reserved {@code X-Qits-*} namespace, ported from the edge's {@code EdgeHeaders}.
 *
 * <p>Every inbound {@code X-Qits-*} header is removed, except the call-chain attribution a platform
 * service states about its own call ({@link #SERVICE_ATTRIBUTION}), and only when that caller
 * presented a {@code qits:system} JWT as its Bearer. Then {@code X-Qits-Caller} is set from the
 * page's {@code Origin} or {@code Referer} when the caller did not state one.
 */
final class ReservedHeaders {

  static final String PREFIX = "X-Qits-";

  static final String CALLER = PREFIX + "Caller";

  /** What a {@code qits:system} caller may state about its own call (qits-auth-core reads them). */
  static final List<String> SERVICE_ATTRIBUTION =
      List.of(
          PREFIX + "Causation-Id",
          CALLER,
          PREFIX + "Environment",
          PREFIX + "Origin-Trace-Id",
          PREFIX + "On-Behalf-Of");

  private ReservedHeaders() {}

  static boolean isReserved(String name) {
    return name != null
        && name.length() > PREFIX.length()
        && name.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
  }

  /** Strip the namespace, keep the attribution of a service bearer, and name the page. */
  static void apply(MultiMap headers, String caller, boolean serviceBearer) {
    Map<String, List<String>> kept = new LinkedHashMap<>();
    if (serviceBearer) {
      for (String name : SERVICE_ATTRIBUTION) {
        List<String> values = headers.getAll(name);
        if (!values.isEmpty()) {
          kept.put(name, List.copyOf(values));
        }
      }
    }
    for (String name : List.copyOf(headers.names())) {
      if (isReserved(name)) {
        headers.remove(name);
      }
    }
    kept.forEach(headers::set);
    if (caller != null && !headers.contains(CALLER)) {
      headers.set(CALLER, caller);
    }
  }

  /** The page that made a browser request: its {@code Origin}, else the origin of its referer. */
  static String callerOrigin(String origin, String referer) {
    if (origin != null && !origin.isBlank()) {
      return origin.strip();
    }
    if (referer == null || referer.isBlank()) {
      return null;
    }
    try {
      URI page = new URI(referer.strip());
      if (page.getScheme() == null
          || page.getRawAuthority() == null
          || page.getRawUserInfo() != null) {
        return null;
      }
      return page.getScheme().toLowerCase(Locale.ROOT) + "://" + page.getRawAuthority();
    } catch (URISyntaxException unreadable) {
      return null;
    }
  }
}
