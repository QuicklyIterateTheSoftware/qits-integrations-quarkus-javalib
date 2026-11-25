package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The two ways the bean stays empty without ever making a request, on a hand-built instance: off,
 * and no URL (a blank {@code QITS_DOMAIN}). Neither touches the HTTP client or the oidc client,
 * which this instance does not even have.
 */
class TrustAnchorsStartTest {

  @Test
  void aBlankDomainStaysEmptyWithOneInfo() {
    TrustAnchors anchors = new TrustAnchors();
    try (LogCapture log = new LogCapture(TrustAnchors.class)) {
      anchors.start(settings(true, Optional.empty(), "qits.trust.anchors-url cannot be resolved (is QITS_DOMAIN blank?)"));
      assertEquals(1, log.infos().size(), log.records.toString());
      assertTrue(log.infos().getFirst().contains("QITS_DOMAIN"), log.infos().getFirst());
      assertEquals(List.of(), log.warns());
    }
    assertEquals(Optional.empty(), anchors.pem());
    assertEquals(Optional.empty(), anchors.envEntry());
  }

  @Test
  void disabledDoesNothingAtAll() {
    TrustAnchors anchors = new TrustAnchors();
    try (LogCapture log = new LogCapture(TrustAnchors.class)) {
      anchors.start(
          settings(false, Optional.of(URI.create("http://127.0.0.1:1/anchors")), null));
      assertEquals(List.of(), log.infos());
      assertEquals(List.of(), log.warns());
    }
    assertEquals(Optional.empty(), anchors.pem());
    assertEquals(Optional.empty(), anchors.envEntry());
  }

  private static TrustSettings settings(boolean enabled, Optional<URI> url, String unresolved) {
    return new TrustSettings(
        enabled,
        url,
        unresolved,
        Duration.ofMinutes(10),
        Duration.ofSeconds(30),
        Duration.ofSeconds(10),
        true,
        "qits",
        Duration.ofSeconds(5));
  }
}
