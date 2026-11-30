package eu.wohlben.qits.id;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * The platform's new ids: RFC 9562 version 7 UUIDs (qits-2910). A v7 id leads with its creation
 * millisecond, so ids minted later sort later — a B-tree index appends instead of scattering inserts
 * across its pages, and an id says roughly when it was made. A v4 id ({@link UUID#randomUUID()})
 * does neither; qits-arch-rules' {@code IdRules} keeps it out of new code unless a method declares
 * {@link RandomUuid}.
 *
 * <p>Layout, most significant bit first (RFC 9562 §5.7):
 *
 * <pre>
 *   0-47   unix_ts_ms   milliseconds since the epoch
 *  48-51   ver          0111
 *  52-63   rand_a       a counter within the millisecond (§6.2, method 1)
 *  64-65   var          10
 *  66-127  rand_b       62 random bits, fresh on every id
 * </pre>
 *
 * <p><b>Monotonic within the JVM.</b> On a new millisecond the counter is seeded at random in {@code
 * 0..0x7FF}, which leaves at least half the 12-bit space for increments. The same millisecond, or a
 * clock that stepped back, increments it instead and keeps the last timestamp; a counter past {@code
 * 0xFFF} moves the timestamp one millisecond ahead of the clock and reseeds. So any two ids from one
 * JVM compare {@code a < b} in the order they were minted, both by {@link UUID#compareTo} and as
 * strings. Across JVMs the order is only as good as the clocks.
 *
 * <p><b>Randomness</b> comes from a {@link SecureRandom}, the source {@link UUID#randomUUID()} uses,
 * one per thread, created on the thread's first id. Several consumers build native images, GraalVM
 * refuses a {@code SecureRandom} in the image heap, and Quarkus initialises application classes at
 * image build time — so no static field may hold one, not even in a lazy holder class (qits-2910:
 * qits-maintenance-service's native build failed on exactly that). A {@link ThreadLocal} is safe:
 * the image holds the empty {@code ThreadLocal}, never a value.
 */
public final class Ids {

  private static final long TIMESTAMP_MASK = 0xFFFF_FFFF_FFFFL;
  private static final long VERSION_7 = 0x7000L;
  private static final int COUNTER_MAX = 0xFFF;
  private static final int COUNTER_SEED_BOUND = 0x800;
  private static final long RAND_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL;
  private static final long VARIANT_10 = 0x8000_0000_0000_0000L;

  private static final Ids SHARED = new Ids(System::currentTimeMillis, new LazySecureRandom());

  private final LongSupplier clock;
  private final RandomGenerator random;

  // Guarded by `this`. MIN_VALUE so the first id always takes the new-millisecond branch.
  private long lastMs = Long.MIN_VALUE;
  private int counter;

  /** For tests: a clock and a random source the test controls. */
  Ids(LongSupplier clock, RandomGenerator random) {
    this.clock = clock;
    this.random = random;
  }

  /** A new id: an RFC 9562 version 7 UUID, time-ordered, monotonic within this JVM. */
  public static UUID newId() {
    return SHARED.next();
  }

  UUID next() {
    long now = clock.getAsLong();
    long ms;
    int count;
    synchronized (this) {
      if (now > lastMs) {
        lastMs = now;
        counter = seed();
      } else if (++counter > COUNTER_MAX) {
        lastMs++;
        counter = seed();
      }
      ms = lastMs;
      count = counter;
    }
    long msb = ((ms & TIMESTAMP_MASK) << 16) | VERSION_7 | count;
    long lsb = (random.nextLong() & RAND_B_MASK) | VARIANT_10;
    return new UUID(msb, lsb);
  }

  private int seed() {
    return random.nextInt(COUNTER_SEED_BOUND);
  }

  /**
   * The shared instance's random source: a {@link SecureRandom} per thread, made at run time on the
   * thread's first id. Only the empty {@code ThreadLocal} can reach an image heap.
   */
  private static final class LazySecureRandom implements RandomGenerator {
    private static final ThreadLocal<SecureRandom> PER_THREAD =
        ThreadLocal.withInitial(SecureRandom::new);

    @Override
    public long nextLong() {
      return PER_THREAD.get().nextLong();
    }
  }
}
