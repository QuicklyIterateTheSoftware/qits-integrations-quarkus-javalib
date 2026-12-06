package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ShutdownLingerTest {

  @Test
  void zeroReturnsAtOnce() {
    long start = System.nanoTime();
    ShutdownLinger.linger(Duration.ZERO);
    assertTrue(System.nanoTime() - start < Duration.ofMillis(100).toNanos());
  }

  @Test
  void aPositiveLingerSleepsAtLeastThatLong() {
    long start = System.nanoTime();
    ShutdownLinger.linger(Duration.ofMillis(150));
    assertTrue(System.nanoTime() - start >= Duration.ofMillis(150).toNanos());
  }
}
