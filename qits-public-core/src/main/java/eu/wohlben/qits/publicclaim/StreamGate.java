package eu.wohlben.qits.publicclaim;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/**
 * Caps the streams being served, over every session of a client (qits-3523): at most {@code max}
 * at a time. A new stream over the cap waits up to {@link #QUEUE_WAIT_MILLIS} for a slot, then is
 * refused (reset) alone. There is no rate cap: one shared by all users would let one anonymous
 * client get everyone's streams refused; qits-public limits each address. Refusals are logged as
 * WARN at most once a second, with counts.
 */
final class StreamGate {

  private static final Logger LOG = Logger.getLogger(PublicClaimClient.class);

  /** How long a new stream waits for a slot before it is refused. */
  static final long QUEUE_WAIT_MILLIS = 500;

  private final int max;
  private final Semaphore slots;
  private int refused;
  private long lastWarn;

  StreamGate(int max) {
    this.max = max;
    this.slots = new Semaphore(max);
    this.lastWarn = System.nanoTime() - 2_000_000_000L;
  }

  /** Takes a slot for a new stream, waiting briefly, or refuses it. */
  boolean admit() {
    try {
      if (slots.tryAcquire(QUEUE_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
        return true;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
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
