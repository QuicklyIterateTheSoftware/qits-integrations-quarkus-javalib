package eu.wohlben.qits.telemetry;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * Which hosts serve the public internet (qits-5005): {@code public.<domain>}, where approved public
 * endpoints answer, {@code public.qits.<domain>} (qits-public, qits-3523), and every name under
 * either. Such a host may be hostile: it gets no platform token or client secret, also when the
 * configuration names it.
 *
 * <p>This file is the same in qits-ingress-core, qits-telemetry-core and qits-trust-core (only the
 * package line differs), which do not depend on each other; qits-ingress-core's {@code
 * PublicHostsTest} holds the copies equal. The rule is qits-integrations-golib's {@code
 * isPublicHost}; both libraries test it with the same {@code testdata/public-hosts.tsv}.
 */
final class PublicHosts {

  /** The label of every such host. */
  static final String LABEL = "public";

  private PublicHosts() {}

  /**
   * Whether {@code host} (no port) serves the public internet. A name with a character outside
   * ASCII counts as public: a resolver may map it to ASCII first (a fullwidth p, an ideographic full
   * stop), so it may be one of them. Write such a name in its {@code xn--} form. False without a
   * domain.
   */
  static boolean isPublic(String host, String domain) {
    String d = domain == null ? "" : bare(domain.strip()).toLowerCase(Locale.ROOT);
    if (host == null || d.isEmpty()) {
      return false;
    }
    if (host.chars().anyMatch(c -> c >= 0x80)) {
      return true;
    }
    String h = trailing(host).toLowerCase(Locale.ROOT);
    for (String open : List.of(LABEL + "." + d, LABEL + ".qits." + d)) {
      if (h.equals(open) || h.endsWith("." + open)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the host of {@code url} is public by {@link #isPublic}. An address whose host cannot be
   * read counts as public: no credential goes where nobody can say what it is. False without a
   * domain.
   */
  static boolean isPublicAddress(String url, String domain) {
    if (domain == null || bare(domain.strip()).isEmpty()) {
      return false;
    }
    String host;
    try {
      URI address = URI.create(url.strip());
      host = address.getHost();
      if (host == null && address.getAuthority() != null) {
        // Not a host by RFC 2396: an underscore, two dots, a letter outside ASCII.
        host = address.getAuthority();
        host = host.substring(host.lastIndexOf('@') + 1).replaceFirst(":\\d*$", "");
      }
    } catch (RuntimeException unreadable) {
      return true;
    }
    return host == null || isPublic(host, domain);
  }

  private static String bare(String domain) {
    int start = 0;
    while (start < domain.length() && domain.charAt(start) == '.') {
      start++;
    }
    return trailing(domain.substring(start));
  }

  private static String trailing(String name) {
    int end = name.length();
    while (end > 0 && name.charAt(end - 1) == '.') {
      end--;
    }
    return name.substring(0, end);
  }
}
