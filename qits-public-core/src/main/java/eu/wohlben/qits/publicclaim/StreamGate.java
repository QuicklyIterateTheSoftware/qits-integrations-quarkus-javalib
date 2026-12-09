package eu.wohlben.qits.publicclaim;

import java.util.concurrent.Semaphore;
import org.jboss.logging.Logger;

/**
 * Caps the streams being served, over every session of a client (qits-3523): at most {@code max}
 * at a time. The session asks it once for each new stream; one over the cap is reset at once,
 * alone, so a burst over the cap delays nobody. There is no rate cap: one shared by all users would
 * let one anonymous client get everyone's streams refused; qits-public limits each address.
 * Refusals are logged as WARN at most once a second, with counts.
 */
final class StreamGate {

  private static final Logger LOG = Logger.getLogger(PublicClaimClient.class);

  private final int max;
  private final Semaphore slots;
  private int refused;
  private long lastWarn;

  StreamGate(int max) {
    this.max = max;
    this.slots = new Semaphore(max);
    this.lastWarn = System.nanoTime() - 2_000_000_000L;
  }

  /**
   * The open streams a session may hold; a stream past them is reset. Above the 32 streams a
   * correct qits-public holds per session, for any cap.
   */
  int maxOpen() {
    return max + 48;
  }

  /** Takes a slot for a new stream, or refuses it at once. Never waits. */
  boolean admit() {
    if (slots.tryAcquire()) {
      return true;
    }
    refusedOne();
    return false;
  }

  private synchronized void refusedOne() {
    refused++;
    long now = System.nanoTime();
    if (now - lastWarn >= 1_000_000_000L) {
      LOG.warnf(
          "refused streams from qits-public over the cap: refused=%d active=%d maxStreams=%d",
          refused, max - slots.availablePermits(), max);
      refused = 0;
      lastWarn = now;
    }
  }

  void done() {
    slots.release();
  }
}
