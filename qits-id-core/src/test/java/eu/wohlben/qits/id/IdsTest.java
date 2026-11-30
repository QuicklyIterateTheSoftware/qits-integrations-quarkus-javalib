package eu.wohlben.qits.id;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/**
 * The layout bit for bit, and the ordering promise under the three clocks that threaten it: a
 * moving one, a frozen one (which forces the counter past {@code 0xFFF}) and one that steps back.
 * Every ordering check is made twice, by {@link UUID#compareTo} and as strings, because consumers
 * sort by both.
 */
class IdsTest {

  private static final long NOW = 1_764_460_800_000L; // 2025-11-30T00:00:00Z

  @Test
  void anIdIsVersionSevenOfTheRfcVariant() {
    UUID id = Ids.newId();
    assertEquals(7, id.version(), id.toString());
    assertEquals(2, id.variant(), id.toString());
  }

  @Test
  void theTimestampBitsAreTheClock() {
    Ids ids = new Ids(() -> NOW, RandomGenerator.of("L64X128MixRandom"));
    UUID id = ids.next();
    assertEquals(NOW, id.getMostSignificantBits() >>> 16, id.toString());
    assertEquals(7, id.version());
    assertEquals(2, id.variant());
  }

  @Test
  void theSharedInstanceStampsTheSystemClock() {
    long before = System.currentTimeMillis();
    long stamped = Ids.newId().getMostSignificantBits() >>> 16;
    long after = System.currentTimeMillis();
    // `after + 1`: a counter overflow from an earlier test may carry the stamp one ms ahead.
    assertTrue(stamped >= before && stamped <= after + 1, before + " <= " + stamped + " <= " + after);
  }

  @Test
  void oneHundredThousandIdsFromOneThreadAreStrictlyIncreasing() {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < 100_000; i++) {
      ids.add(Ids.newId());
    }
    assertStrictlyIncreasing(ids);
    assertEquals(ids.size(), new HashSet<>(ids).size());
  }

  @Test
  void idsFromEightThreadsAreAllDistinct() throws Exception {
    Set<UUID> seen = ConcurrentHashMap.newKeySet();
    CountDownLatch start = new CountDownLatch(1);
    List<Future<List<UUID>>> minted = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
      for (int t = 0; t < 8; t++) {
        minted.add(
            pool.submit(
                () -> {
                  start.await();
                  List<UUID> mine = new ArrayList<>();
                  for (int i = 0; i < 10_000; i++) {
                    mine.add(Ids.newId());
                  }
                  return mine;
                }));
      }
      start.countDown();
      for (Future<List<UUID>> thread : minted) {
        List<UUID> mine = thread.get();
        // Each thread's own ids are ordered too: the lock is one sequence for the whole JVM.
        assertStrictlyIncreasing(mine);
        seen.addAll(mine);
      }
    }
    assertEquals(80_000, seen.size());
  }

  @Test
  void aFrozenClockStillIncreasesByOverflowingIntoTheNextMillisecond() {
    Ids ids = new Ids(() -> NOW, RandomGenerator.of("L64X128MixRandom"));
    List<UUID> minted = new ArrayList<>();
    for (int i = 0; i < 5_000; i++) {
      minted.add(ids.next());
    }
    assertStrictlyIncreasing(minted);
    // A millisecond holds at most 0x1000 ids (a seed of 0), so 5 000 ids overflow at least once.
    long last = minted.getLast().getMostSignificantBits() >>> 16;
    assertTrue(last > NOW, "the counter never overflowed: last stamp " + last);
  }

  @Test
  void aClockThatStepsBackStillIncreases() {
    AtomicLong clock = new AtomicLong(NOW);
    Ids ids = new Ids(clock::get, RandomGenerator.of("L64X128MixRandom"));
    List<UUID> minted = new ArrayList<>();
    for (int i = 0; i < 1_000; i++) {
      minted.add(ids.next());
      // Forward two, back three: the clock drifts backwards over the run.
      clock.addAndGet(i % 2 == 0 ? 2 : -3);
    }
    assertStrictlyIncreasing(minted);
  }

  private static void assertStrictlyIncreasing(List<UUID> ids) {
    for (int i = 1; i < ids.size(); i++) {
      UUID before = ids.get(i - 1);
      UUID after = ids.get(i);
      assertTrue(before.compareTo(after) < 0, i + ": " + before + " !< " + after);
      assertTrue(
          before.toString().compareTo(after.toString()) < 0,
          i + ": " + before + " !< " + after + " as strings");
    }
  }
}
