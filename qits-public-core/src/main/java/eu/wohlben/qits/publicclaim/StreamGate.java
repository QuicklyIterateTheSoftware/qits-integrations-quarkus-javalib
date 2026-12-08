package eu.wohlben.qits.publicclaim;

import org.jboss.logging.Logger;

/**
 * Caps the streams of one session (qits-3523): at most {@code max} at a time, and a bucket of
 * {@code perSecond} opens refilled continuously. A refused stream is reset at once; refusals are
 * logged as WARN at most once a second, with counts.
 */
final class StreamGate {

  private static final Logger LOG = Logger.getLogger(PublicClaimClient.class);

  private final int max;
  private final double perSecond;
  private int active;
  private double tokens;
  private long last = System.nanoTime();
  private int refused;
  private long lastWarn;

  StreamGate(int max, int perSecond) {
    this.max = max;
    this.perSecond = perSecond;
    this.tokens = perSecond;
    this.lastWarn = System.nanoTime() - 2_000_000_000L;
  }

  /** Takes a slot for a new stream, or refuses it. */
  synchronized boolean admit() {
    long now = System.nanoTime();
    tokens = Math.min(perSecond, tokens + (now - last) / 1e9 * perSecond);
    last = now;
    String why = active >= max ? "concurrent" : tokens < 1 ? "rate" : null;
    if (why == null) {
      tokens--;
      active++;
      return true;
    }
    refused++;
    if (now - lastWarn >= 1_000_000_000L) {
      LOG.warnf(
          "refused streams from qits-public over the cap: cap=%s refused=%d active=%d maxStreams=%d"
              + " streamsPerSecond=%d",
          why, refused, active, max, (int) perSecond);
      refused = 0;
      lastWarn = now;
    }
    return false;
  }

  synchronized void done() {
    active--;
  }
}
