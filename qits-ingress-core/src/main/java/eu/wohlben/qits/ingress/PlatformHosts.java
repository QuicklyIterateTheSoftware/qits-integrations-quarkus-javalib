package eu.wohlben.qits.ingress;

import java.util.Locale;

/**
 * Which host names are the platform's own private pages (qits-3523).
 *
 * <p>{@code public.<domain>} with every name under it (approved public endpoints, qits-5005) and
 * qits-public's {@code public.qits.<domain>} serve the public internet and may be hostile: their
 * pages are never the platform's, whatever the domain says. A private page is the platform's
 * door {@code qits.<domain>}, or one application of it, {@code <app>.qits.<domain>} with one label
 * that is not {@code public}; never the apex or {@code node.<domain>} (both resolve to the public
 * address, ninth review), a deeper name or another project's host. It is also the only kind of
 * host a login returns to.
 */
public final class PlatformHosts {

  /** qits-public's label; its host is {@code public.qits.<domain>}. The one place it is named. */
  public static final String PUBLIC_LABEL = "public";

  private PlatformHosts() {}

  /** qits-public's host for this domain. */
  public static String publicHost(String domain) {
    return PUBLIC_LABEL + ".qits." + domain;
  }

  /**
   * Whether {@code host} (no port) serves the public internet: {@code public.<domain>}, {@code
   * public.qits.<domain>} or a name under either. A name outside ASCII counts as one.
   */
  public static boolean isPublic(String host, String domain) {
    return PublicHosts.isPublic(host, domain);
  }

  /** Whether {@code host} (no port) is a private page of the platform, as above. */
  public static boolean isPrivatePage(String host, String domain) {
    if (host == null || domain == null || domain.isEmpty() || isPublic(host, domain)) {
      return false;
    }
    String h = host.toLowerCase(Locale.ROOT);
    String d = domain.toLowerCase(Locale.ROOT);
    String door = "qits." + d;
    if (h.equals(door)) {
      return true;
    }
    if (!h.endsWith("." + door)) {
      return false;
    }
    String app = h.substring(0, h.length() - door.length() - 1);
    return !app.equals(PUBLIC_LABEL) && label(app);
  }

  /** One DNS label: [a-z0-9] with inner '-'. */
  static boolean label(String s) {
    if (s.isEmpty() || s.length() > 63 || s.startsWith("-") || s.endsWith("-")) {
      return false;
    }
    return s.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-');
  }
}
