package eu.wohlben.qits.publicclaim;

import org.jboss.logging.Logger;

/**
 * Warnings that carry text qits-public wrote (qits-3523): at most one a second, the rest counted,
 * and the text cut to 200 characters with control characters (CR and LF among them) replaced, so
 * qits-public can neither flood the log nor forge lines in it.
 */
final class HostWarnings {

  private static final Logger LOG = Logger.getLogger(PublicClaimClient.class);
  static final int MAX_TEXT = 200;

  private long last;
  private int suppressed;

  /** The text as it may appear in a log line. */
  static String clean(String text) {
    if (text == null) {
      return "null";
    }
    StringBuilder b = new StringBuilder(Math.min(text.length(), MAX_TEXT) + 1);
    for (int i = 0; i < text.length() && b.length() < MAX_TEXT; i++) {
      char c = text.charAt(i);
      b.append(c < 0x20 || c == 0x7f || (c >= 0x80 && c < 0xa0) || c == 0x2028 || c == 0x2029 ? '?' : c);
    }
    if (text.length() > MAX_TEXT) {
      b.append('…');
    }
    return b.toString();
  }

  /** Logs format with the cleaned text, unless a warning was logged less than a second ago. */
  synchronized void warn(String format, String text) {
    long now = System.nanoTime();
    if (last != 0 && now - last < 1_000_000_000L) {
      suppressed++;
      return;
    }
    String held = suppressed == 0 ? "" : " (" + suppressed + " more held back)";
    LOG.warnf(format + "%s", clean(text), held);
    last = now;
    suppressed = 0;
  }
}
