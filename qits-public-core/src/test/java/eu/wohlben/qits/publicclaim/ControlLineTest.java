package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Fourth review (qits-3523): no control line from qits-public stops the claim client. */
class ControlLineTest {

  /** Every malformed line is refused with IllegalArgumentException, nothing else. */
  @Test
  void theParserRefusesEveryBadLineCleanly() {
    List<String> bad =
        new ArrayList<>(
            List.of(
                "{\"op\":\"\\",
                "{\"op\":\"\\u",
                "{\"op\":\"\\u12",
                "{\"op\":\"\\u+1a2\"}",
                "{\"op\":\"\\u-001\"}",
                "{\"op\":\"\\uzzzz\"}",
                "{\"op\":\"\\x\"}",
                "{\"op\":",
                "{\"op\"",
                "{\"",
                "{",
                "",
                "[]",
                "{\"op\":1e999999999}",
                "{\"op\":123456789012345678901234567890}",
                "{\"op\":{\"a\":{\"b\":[[[[]]]]}}}",
                "{\"prefixes\":[\"a\",}",
                "{\"prefixes\":[",
                "{\"op\":\"claimed\"}}",
                "{\"op\":nul}",
                "{\"op\":\"a\",,}"));
    Random r = new Random(3523);
    String alphabet = "{}[]\":,\\un0123456789abcdefxyz \t\r\n\u0000\u2028é";
    String good = "{\"op\":\"revoked\",\"prefixes\":[\"/a\",\"/b\\u0041\"],\"reason\":\"x\\n\"}";
    for (int n = 0; n < 20_000; n++) {
      StringBuilder b = new StringBuilder();
      if (r.nextBoolean()) {
        b.append(good, 0, r.nextInt(good.length() + 1));
      }
      for (int k = r.nextInt(12); k > 0; k--) {
        b.append(alphabet.charAt(r.nextInt(alphabet.length())));
      }
      bad.add(b.toString());
    }
    for (String line : bad) {
      try {
        Message.parse(line);
      } catch (IllegalArgumentException expected) {
        // refused cleanly
      } catch (RuntimeException e) {
        fail("line " + HostWarnings.clean(line) + " threw " + e);
      }
    }
    assertEquals("/bA", Message.parse(good).prefixes().get(1));
  }

  /** A line that broke the parser killed the claim thread for good; now the client dials again. */
  @Test
  void aBadControlLineNeverStopsTheClient() throws Exception {
    TestPki anchors = new TestPki("a");
    TestPki publicCa = new TestPki("p");
    try (FakePublic fake = new FakePublic(publicCa, anchors, 0)) {
      fake.rawAfterClaim.set("{\"op\":\"\\");
      PublicClaimClient c =
          new PublicClaimClient(
              new PublicClaimClient.Options(
                  List.of("/svc/api/public"), "127.0.0.1", fake.port(), FakePublic.NAME,
                  anchors.workload("svc").keyManager(), publicCa.trust(), "svc", "1", "svc-host",
                  null, () -> 1, Duration.ofMillis(50), Duration.ofSeconds(1),
                  Duration.ofSeconds(2), Duration.ofMillis(50), Duration.ofMillis(400), null, null));
      c.start();
      try {
        PublicClaimClientTest.eventually("claimed", () -> fake.claimed.size() == 1);
        fake.rawAfterClaim.set("{\"op\":\"\\u12");
        Thread.sleep(300);
        fake.dropSessions();
        PublicClaimClientTest.eventually("claimed again", () -> fake.claimed.size() >= 2);
        fake.dropSessions();
        PublicClaimClientTest.eventually("and again", () -> fake.claimed.size() >= 3);
      } finally {
        c.stop();
      }
    }
  }

  @Test
  void hostTextIsCleanedForTheLog() {
    String cleaned = HostWarnings.clean("a\r\nWARN forged\u2028line" + "x".repeat(500));
    assertFalse(cleaned.contains("\n") || cleaned.contains("\r") || cleaned.contains("\u2028"));
    assertTrue(cleaned.length() <= HostWarnings.MAX_TEXT + 1, cleaned);
  }
}
