package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** One poller against {@link FakeCertificates}: no Quarkus boot, a token that changes on command. */
class AnchorPollerTest {

  private final FakeCertificates door = new FakeCertificates();
  private final AtomicReference<BearerSource.Lookup> token =
      new AtomicReference<>(BearerSource.Lookup.of("token-a"));
  private final AtomicReference<BearerSource.Lookup> refreshed =
      new AtomicReference<>(BearerSource.Lookup.of("token-b"));
  private final AtomicInteger refreshes = new AtomicInteger();
  private final BearerSource source =
      new BearerSource() {
        @Override
        public Lookup lookup() {
          return token.get();
        }

        @Override
        public Lookup refresh() {
          refreshes.incrementAndGet();
          token.set(refreshed.get());
          return token.get();
        }
      };
  private final AnchorPoller poller =
      new AnchorPoller(HttpClient.newHttpClient(), door.url(), source, Duration.ofSeconds(5));
  private final LogCapture log = new LogCapture(AnchorPoller.class);

  @AfterEach
  void close() {
    log.close();
    door.close();
  }

  @Test
  void emptyBeforeTheFirstFetch() {
    assertEquals(Optional.empty(), poller.pem());
  }

  @Test
  void theFirstFetchTakesTheBundleAndSendsAcceptAndBearer() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    poller.poll();
    assertEquals(Optional.of(Fixtures.CA_ONE), poller.pem());
    FakeCertificates.Request request = door.requests.getFirst();
    assertEquals("application/x-pem-file", request.accept());
    assertEquals("Bearer token-a", request.authorization());
    assertNull(request.ifNoneMatch(), "nothing held yet, so nothing to revalidate");
  }

  @Test
  void theNextFetchRevalidatesAndA304KeepsTheBundle() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    poller.poll();
    poller.poll();
    assertEquals(2, door.requests.size());
    assertEquals("\"v1\"", door.requests.get(1).ifNoneMatch());
    assertEquals(Optional.of(Fixtures.CA_ONE), poller.pem());
    assertEquals(List.of(), log.warns());
  }

  @Test
  void aChangedBundleReplacesTheOldOne() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    poller.poll();
    door.serve(Fixtures.CA_ONE + Fixtures.CA_TWO, "\"v2\"");
    poller.poll();
    assertEquals(Optional.of(Fixtures.CA_ONE + Fixtures.CA_TWO), poller.pem());
    door.serve(Fixtures.CA_ONE + Fixtures.CA_TWO, "\"v2\"");
    poller.poll();
    assertEquals("\"v2\"", door.requests.get(2).ifNoneMatch());
  }

  @Test
  void aFailureKeepsTheLastBundleAndWarnsOncePerStreak() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    poller.poll();
    door.fail(503);
    for (int i = 0; i < 5; i++) {
      poller.poll();
    }
    assertEquals(Optional.of(Fixtures.CA_ONE), poller.pem());
    List<String> warns = log.warns();
    assertEquals(1, warns.size(), "one WARN for the outage, not one per poll: " + warns);
    assertTrue(warns.getFirst().contains("HTTP 503"), warns.getFirst());
    assertTrue(warns.getFirst().contains("Keeping the bundle"), warns.getFirst());

    door.serve(Fixtures.CA_ONE, "\"v1\"");
    poller.poll();
    assertTrue(
        log.infos().stream().anyMatch(line -> line.contains("reachable again")), log.infos().toString());

    door.fail(500);
    poller.poll();
    poller.poll();
    assertEquals(2, log.warns().size(), "a second outage warns again: " + log.warns());
  }

  @Test
  void anUnreachableDoorIsAFailureNotAnException() {
    door.close();
    poller.poll();
    poller.poll();
    assertEquals(Optional.empty(), poller.pem());
    assertEquals(1, log.warns().size(), log.warns().toString());
  }

  @Test
  void anInvalidBodyIsRefusedAndTheLastBundleKept() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    poller.poll();
    door.serve("<html>a proxy's error page</html>", "\"v2\"");
    poller.poll();
    assertEquals(Optional.of(Fixtures.CA_ONE), poller.pem());
    assertTrue(log.warns().getFirst().contains("refused"), log.warns().toString());
  }

  @Test
  void aNonCaCertificateIsRefused() {
    door.serve(Fixtures.LEAF, "\"leaf\"");
    poller.poll();
    assertEquals(Optional.empty(), poller.pem());
    door.serve(Fixtures.CA_ONE + Fixtures.LEAF, "\"mixed\"");
    poller.poll();
    assertEquals(Optional.empty(), poller.pem());
    assertEquals(1, log.warns().size(), log.warns().toString());
    assertTrue(log.warns().getFirst().contains("not a CA"), log.warns().toString());
  }

  @Test
  void noTokenSendsNoHeaderAndTheWarnSaysWhy() {
    token.set(BearerSource.Lookup.none("idp unreachable"));
    door.fail(401);
    poller.poll();
    assertNull(door.requests.getFirst().authorization());
    String warn = log.warns().getFirst();
    assertTrue(warn.contains("HTTP 401") && warn.contains("idp unreachable"), warn);
  }

  @Test
  void aThrowingBearerSourceIsNoToken() {
    AnchorPoller throwing =
        new AnchorPoller(
            HttpClient.newHttpClient(),
            door.url(),
            () -> {
              throw new IllegalStateException("boom");
            },
            Duration.ofSeconds(5));
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    throwing.poll();
    assertEquals(Optional.of(Fixtures.CA_ONE), throwing.pem());
    assertNull(door.requests.getFirst().authorization());
  }

  @Test
  void aBundleWithoutAnEtagIsTakenAndFetchedInFullNextTime() {
    door.serve(Fixtures.CA_ONE, null);
    poller.poll();
    poller.poll();
    assertEquals(Optional.of(Fixtures.CA_ONE), poller.pem());
    assertNull(door.requests.get(1).ifNoneMatch());
  }

  @Test
  void aRefusedBearerIsRefreshedAndTheFetchRetriedInTheSamePoll() {
    // qits-2815: the held token sent in its exp second, refused by qits-certificates at exp.
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    door.refused = "Bearer token-a";
    poller.poll();
    assertEquals(Optional.of(Fixtures.CA_ONE), poller.pem());
    assertEquals(1, refreshes.get());
    assertEquals(
        List.of("Bearer token-a", "Bearer token-b"),
        door.requests.stream().map(FakeCertificates.Request::authorization).toList());
    assertEquals(List.of(), log.warns(), "a recovered 401 is not an outage");

    poller.poll();
    assertEquals("Bearer token-b", door.requests.get(2).authorization(), "the fresh one is kept");
    assertEquals(1, refreshes.get());
  }

  @Test
  void aFreshBearerRefusedTooWarnsOnceAndSaysSo() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    door.fail(401);
    poller.poll();
    assertEquals(2, door.requests.size(), "one retry, not a loop");
    assertEquals(Optional.empty(), poller.pem());
    String warn = log.warns().getFirst();
    assertTrue(warn.contains("HTTP 401") && warn.contains("refused too"), warn);
  }

  @Test
  void noFreshBearerIsNoRetryAndTheWarnSaysWhy() {
    door.serve(Fixtures.CA_ONE, "\"v1\"");
    door.refused = "Bearer token-a";
    refreshed.set(BearerSource.Lookup.none("idp unreachable"));
    poller.poll();
    assertEquals(1, door.requests.size());
    String warn = log.warns().getFirst();
    assertTrue(warn.contains("HTTP 401") && warn.contains("idp unreachable"), warn);
  }

  @Test
  void aBareRequestRefusedIsNotRetried() {
    token.set(BearerSource.Lookup.none("no client"));
    door.fail(401);
    poller.poll();
    assertEquals(1, door.requests.size());
    assertEquals(0, refreshes.get());
  }
}
