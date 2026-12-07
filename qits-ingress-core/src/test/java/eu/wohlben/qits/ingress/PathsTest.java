package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The carve-outs match canonical paths only, ported from the edge's qits-2229 cases. */
class PathsTest {

  @Test
  void aCanonicalPathIsTheOneSpellingEveryNormaliserAgreesOn() {
    assertTrue(Paths.canonical("/q/health/ready"));
    assertTrue(Paths.canonical("/v2/library/alpine/manifests/3%3A1"));
    assertFalse(Paths.canonical("//q/metrics"));
    assertFalse(Paths.canonical("/%71/metrics"), "an escaped unreserved character");
    assertFalse(Paths.canonical("/q/health/../metrics"));
    assertFalse(Paths.canonical("/q/health/./x"));
    assertFalse(Paths.canonical("/q/health%2F..%2Fmetrics"));
    assertFalse(Paths.canonical("/q\\metrics"));
    assertFalse(Paths.canonical("/%zz"));
    assertFalse(Paths.canonical("q/health"));
    assertFalse(Paths.canonical(null));
  }

  @Test
  void anEntryIsAnExactPathOrAPrefixWithSlashStar() {
    List<String> entries = Paths.entries(Optional.of(List.of(" /public/* ", "/robots.txt", "", " ")));
    assertEquals(List.of("/public/*", "/robots.txt"), entries);
    assertTrue(Paths.matches("/public", entries));
    assertTrue(Paths.matches("/public/a/b", entries));
    assertTrue(Paths.matches("/robots.txt", entries));
    assertFalse(Paths.matches("/publicity", entries), "the slash is part of the prefix");
    assertFalse(Paths.matches("/robots.txt/x", entries));
    assertFalse(Paths.matches("/public/../api", entries), "a dot segment steps out of nothing");
    assertFalse(Paths.matches("/api", List.of()));
  }

  @Test
  void healthIsUnderTheNonApplicationRoot() {
    assertEquals(List.of("/q/health/*"), Paths.health("/q"));
    assertEquals(List.of("/q/health/*"), Paths.health("q"));
    assertEquals(List.of("/manage/health/*"), Paths.health("/manage/"));
    assertTrue(Paths.matches("/q/health/live", Paths.health("/q")));
    assertFalse(Paths.matches("/q/metrics", Paths.health("/q")));
  }

  @Test
  void aDotSegmentOrAnEscapedSlashIsAmbiguousAndRefusedBeforeMatching() {
    for (String refused :
        List.of(
            "/q/health/../metrics",
            "/public/./x",
            "/public/%2e%2e/api",
            "/public/%2E/x",
            "/public%2Fx",
            "/public%2fx",
            "/public%5Cx",
            "/public\\x",
            "/..",
            "/a%2fb",
            "/@a%2fb%2fc",
            "/@a%2f..",
            "/x@a%2fb",
            "/@a%2fb%5c")) {
      assertTrue(Paths.ambiguous(refused), refused);
    }
    for (String fine : List.of("/public/x", "/a.b/c..d", "/v2/x/manifests/3%3A1", "/")) {
      assertFalse(Paths.ambiguous(fine), fine);
    }
  }

  @Test
  void anNpmScopedNameWithAnEscapedSlashIsNotAmbiguous() {
    for (String scoped :
        List.of(
            "/npm/npmjs/@cyclonedx%2fcdxgen",
            "/npm/npmjs/@cyclonedx%2Fcdxgen",
            "/artifacts/npm/npm/@qits%2fangular")) {
      assertFalse(Paths.ambiguous(scoped), scoped);
    }
  }

  @Test
  void anNpmScopedNameIsNeverCanonicalAndNeverMatchesACarveOut() {
    assertFalse(Paths.canonical("/npm/npmjs/@cyclonedx%2fcdxgen"));
    assertFalse(Paths.matches("/public/@a%2fb", List.of("/public/*")));
  }

  @Test
  void neitherContainsNorEndsWithEverMatches() {
    List<String> entries = List.of("/public/*", "/robots.txt");
    assertFalse(Paths.matches("/api/public/x", entries));
    assertFalse(Paths.matches("/x/robots.txt", entries));
    assertFalse(Paths.matches("/robots.txt.bak", entries));
    assertFalse(Paths.matches("/api/q/health/ready", Paths.health("/q")));
  }
}
