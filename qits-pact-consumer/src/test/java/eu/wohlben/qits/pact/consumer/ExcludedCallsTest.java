package eu.wohlben.qits.pact.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExcludedCallsTest {

  @TempDir Path root;

  /** The guard's view of qits-demo-service: one of each kind and a stale exclusion. */
  private ExcludedCalls demo() {
    return ExcludedCalls.forRepository(root, "qits-demo-service")
        .libraryExempt(
            "qits-telemetry-core", "OTLP telemetry no pact describes", List.of("pom.xml"), 1)
        .callSite(
            "Probe.ping",
            "a health probe of <any> URL the operator configures",
            List.of("src/main/java/Probe.java:10", "src/main/java/Probe.java:9",
                "src/main/java/Probe.java:10"),
            3)
        .stale(ExcludedCalls.LIBRARY, "qits-auth-core", "not used any more")
        .callSite("Gone.call", "it was removed", List.of(), 0);
  }

  private static final String DEMO =
      """
      {
        "formatVersion": 1,
        "repository": "qits-demo-service",
        "guard": "java",
        "excluded": [
          {
            "kind": "call-site",
            "name": "Gone.call",
            "reason": "it was removed",
            "where": [],
            "count": 0,
            "stale": true
          },
          {
            "kind": "call-site",
            "name": "Probe.ping",
            "reason": "a health probe of <any> URL the operator configures",
            "where": [
              "src/main/java/Probe.java:9",
              "src/main/java/Probe.java:10"
            ],
            "count": 3,
            "stale": false
          },
          {
            "kind": "library",
            "name": "qits-auth-core",
            "reason": "not used any more",
            "where": [],
            "count": 0,
            "stale": true
          },
          {
            "kind": "library-exempt",
            "name": "qits-telemetry-core",
            "reason": "OTLP telemetry no pact describes",
            "where": [
              "pom.xml"
            ],
            "count": 1,
            "stale": false
          }
        ]
      }
      """;

  @Test
  void rendersSortedByKindThenNameWithStaleEntries() {
    assertEquals(DEMO, demo().render());
  }

  @Test
  void rendersAnEmptyReport() {
    assertEquals(
        "{\n  \"formatVersion\": 1,\n  \"repository\": \"x\",\n  \"guard\": \"java\",\n"
            + "  \"excluded\": []\n}\n",
        ExcludedCalls.forRepository(root, "x").render());
  }

  /** Expected text produced by Go's encoding/json (SetEscapeHTML(false), indent "  "), go1.27. */
  @Test
  void escapesExactlyAsGoDoes() {
    String reason = "a \"quoted\" <any> & C:\\path\ttab\nline \u0001\u2028 é 😀";
    String rendered =
        ExcludedCalls.forRepository(root, "qits-demo-service")
            .callSite("Probe.ping", reason, List.of("src/A.java:10", "src\\A.java:9"), 3)
            .render();
    assertTrue(
        rendered.contains(
            "      \"reason\": \"a \\\"quoted\\\" <any> & C:\\\\path\\ttab\\nline"
                + " \\u0001\\u2028 é 😀\",\n"),
        rendered);
    assertTrue(rendered.contains("\"src/A.java:9\",\n        \"src/A.java:10\"\n"), rendered);
    assertEquals("\"\\b\\f\\r\\u001f\u007f\"", ExcludedCalls.quote("\b\f\r\u001f\u007f"));
    assertEquals("\"\uFFFDx\"", ExcludedCalls.quote("\uD800x"));
  }

  @Test
  void sortsPositionsByFileThenNumericLine() {
    List<String> where =
        ExcludedCalls.forRepository(root, "x")
            .callSite("A", "r", List.of("b/B.java:2", "a/A.java:100", "a/A.java:20", "a/A.java"), 4)
            .entries()
            .get(0)
            .where();
    assertEquals(List.of("a/A.java", "a/A.java:20", "a/A.java:100", "b/B.java:2"), where);
  }

  @Test
  void refusesWhatTheReportCannotHold() {
    ExcludedCalls calls = ExcludedCalls.forRepository(root, "x").callSite("A", "r", List.of(), 0);
    assertThrows(IllegalArgumentException.class, () -> calls.callSite("A", "again", List.of(), 0));
    assertThrows(
        IllegalArgumentException.class, () -> calls.exclude("method", "B", "r", List.of(), 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> calls.callSite("C", "r", List.of("a.java:1", "a.java:2"), 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> calls.callSite("D", "r", List.of("/abs/a.java:1"), 1));
    assertThrows(
        IllegalArgumentException.class, () -> calls.callSite("E", "r", List.of("../a.java:1"), 1));
  }

  @Test
  void verifyFailsNamingTheSwitchWhenNothingIsCommitted() {
    AssertionError failure = assertThrows(AssertionError.class, () -> demo().verify(false));
    assertTrue(failure.getMessage().contains("QITS_GOLDEN_UPDATE"), failure.getMessage());
    assertTrue(failure.getMessage().contains(ExcludedCalls.COMMITTED), failure.getMessage());
    assertFalse(Files.exists(root.resolve(ExcludedCalls.COMMITTED)));
  }

  @Test
  void updateWritesTheCommittedFileAndThenVerifyPasses() throws Exception {
    demo().verify(true);
    assertEquals(DEMO, Files.readString(root.resolve(ExcludedCalls.COMMITTED)));
    demo().verify(false);
  }

  @Test
  void verifyFailsWithADiffWhenTheCommittedFileDiffers() throws Exception {
    demo().verify(true);
    ExcludedCalls changed =
        demo().callSite("New.call", "a new exclusion", List.of("src/New.java:1"), 1);
    AssertionError failure = assertThrows(AssertionError.class, () -> changed.verify(false));
    assertTrue(failure.getMessage().contains("QITS_GOLDEN_UPDATE"), failure.getMessage());
    assertTrue(
        failure.getMessage().contains("+      \"name\": \"New.call\","), failure.getMessage());
    assertEquals(DEMO, Files.readString(root.resolve(ExcludedCalls.COMMITTED)));
  }

  @Test
  void everyRunWritesTheReportCopy() throws Exception {
    assertThrows(AssertionError.class, () -> demo().verify(false));
    assertEquals(DEMO, Files.readString(root.resolve(ExcludedCalls.REPORT_COPY)));
  }
}
