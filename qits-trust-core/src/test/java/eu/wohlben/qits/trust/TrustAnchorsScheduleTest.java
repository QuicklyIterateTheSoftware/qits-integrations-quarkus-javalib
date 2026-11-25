package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.http.RetryPolicy;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The schedule, on a hand-built bean against {@link FakeCertificates} with short durations: {@code
 * qits.trust.initial-retry} while nothing is held, {@code qits.trust.poll} once a bundle is.
 */
class TrustAnchorsScheduleTest {

  private final FakeCertificates door = new FakeCertificates();
  private final TrustAnchors anchors = new TrustAnchors();

  @AfterEach
  void close() {
    anchors.stop(null);
    door.close();
  }

  @Test
  void theDelayIsTheRetryUntilABundleIsHeldThenThePoll() {
    TrustSettings settings = settings(Duration.ofMinutes(10), Duration.ofSeconds(30));
    assertEquals(Duration.ofSeconds(30), TrustAnchors.nextDelay(false, settings));
    assertEquals(Duration.ofMinutes(10), TrustAnchors.nextDelay(true, settings));
  }

  @Test
  void retriesQuicklyWhileNothingIsHeldThenWaitsTheFullPoll() throws InterruptedException {
    door.fail(503);
    start(settings(Duration.ofHours(1), Duration.ofMillis(100)));

    assertTrue(
        await(() -> door.requests.size() >= 3, Duration.ofSeconds(5)),
        "retried at the initial-retry pace while empty: " + door.requests.size());
    assertEquals(Optional.empty(), anchors.pem());

    door.serve(Fixtures.CA_ONE, "\"v1\"");
    assertTrue(await(() -> anchors.pem().isPresent(), Duration.ofSeconds(5)), "never took it");

    int afterHeld = door.requests.size();
    Thread.sleep(800);
    assertEquals(afterHeld, door.requests.size(), "a held bundle waits the hour-long poll");
    assertEquals(Optional.of(Fixtures.CA_ONE), anchors.pem());
  }

  @Test
  void aFailureAfterABundleIsHeldKeepsItAndWaitsThePollNotTheRetry()
      throws InterruptedException {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    start(settings(Duration.ofMillis(500), Duration.ofMillis(20)));
    assertTrue(await(() -> anchors.pem().isPresent(), Duration.ofSeconds(5)), "never took it");

    door.fail(503);
    int before = door.requests.size();
    Thread.sleep(1200);
    int during = door.requests.size() - before;
    // At the 500 ms poll that is two or three fetches; at the 20 ms retry it would be ~60.
    assertTrue(during >= 1 && during <= 4, "fetches during the outage: " + during);
    assertEquals(Optional.of(Fixtures.CA_ONE), anchors.pem());
  }

  private void start(TrustSettings settings) {
    anchors.clients = QitsHttpClients.of(OpenTelemetry.noop(), null, RetryPolicy.none());
    anchors.start(settings);
  }

  private TrustSettings settings(Duration poll, Duration initialRetry) {
    return new TrustSettings(
        true,
        Optional.of(door.url()),
        null,
        poll,
        initialRetry,
        Duration.ofSeconds(5),
        false,
        "qits",
        Duration.ofSeconds(5));
  }

  private static boolean await(BooleanSupplier condition, Duration within)
      throws InterruptedException {
    long deadline = System.nanoTime() + within.toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return true;
      }
      Thread.sleep(20);
    }
    return condition.getAsBoolean();
  }
}
