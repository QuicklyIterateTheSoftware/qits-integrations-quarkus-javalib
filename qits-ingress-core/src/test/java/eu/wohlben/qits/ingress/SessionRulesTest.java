package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.http.HttpMethod;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The session gate's and the origin rules without an application, ported from the edge. */
class SessionRulesTest {

  private static final String DOMAIN = "example.com";

  @Test
  void theSessionCookieIsReadOutOfEverythingABrowserSends() {
    assertEquals("abc", Sessions.cookieValue("qits-session=abc", "qits-session"));
    assertEquals("abc", Sessions.cookieValue("theme=dark; qits-session=abc; tz=CET", "qits-session"));
    assertEquals("abc", Sessions.cookieValue("qits-session=\"abc\"", "qits-session"));
    assertNull(Sessions.cookieValue("theme=dark", "qits-session"));
    assertNull(Sessions.cookieValue("qits-session=", "qits-session"));
    assertNull(Sessions.cookieValue((String) null, "qits-session"));
    assertNull(Sessions.cookieValue("QITS-SESSION=abc", "qits-session"), "names are case-sensitive");
  }

  /**
   * Tenth review: one strict reader. The name more than once, in any spelling a lenient reader
   * accepts, means no session: Chrome sends a longer-Path cookie first, so "first wins" lets a
   * cookie planted for the domain win.
   */
  @Test
  void theSessionCookieIsReadStrictly() {
    String n = "qits-session";
    assertEquals("V", Sessions.cookieValue(List.of("qits-session=V"), n));
    assertEquals("V", Sessions.cookieValue(List.of("x=1; qits-session=V; tz=CET"), n));
    assertEquals("V", Sessions.cookieValue(List.of("qits-session=\"V\""), n));
    for (List<String> lines :
        List.of(
            // The reviewer's headers.
            List.of("qits-session=V; ,qits-session=A"),
            List.of("qits-session=V; x=1,qits-session=A"),
            List.of("qits-session=V, qits-session=A"),
            List.of("qits-session=A; qits-session=V"),
            // Other spellings and places.
            List.of("qits-session=V; QITS-SESSION=A"),
            List.of("qits-session=V;qits-session=A"),
            List.of("qits-session=V; qits-session =A"),
            List.of("qits-session=V", "qits-session=A"),
            List.of("qits-session=V; \"qits-session=A\""),
            List.of("QITS-SESSION=V"),
            List.of(" ,qits-session=V"),
            List.of("qits-session=V,x"),
            List.of("qits-session=V x"),
            List.of("qits-session="),
            List.of("my-qits-session=V"),
            List.<String>of())) {
      assertNull(Sessions.cookieValue(lines, n), lines.toString());
    }
  }

  @Test
  void returnHostsAreAuthoritiesAndNothingElse() {
    assertEquals("example.com", Sessions.authority("EXAMPLE.com"));
    assertEquals("ci.dev.acme.example.com:8443", Sessions.authority("ci.dev.acme.example.com:8443"));
    assertNull(Sessions.authority("https://evil.example"));
    assertNull(Sessions.authority("evil.example/path"));
    assertNull(Sessions.authority("user@evil.example"));
    assertNull(Sessions.authority("evil.example?not-an-authority"));
  }

  @Test
  void corsAndTheSubprotocolAdmitOnlyThePlatformsPrivatePages() {
    assertTrue(Sessions.admitsOrigin("https://landing.qits.example.com", DOMAIN));
    assertTrue(Sessions.admitsOrigin("https://qits.example.com", DOMAIN));
    assertTrue(Sessions.admitsOrigin("https://CI.Qits.Example.com", DOMAIN));
    // Ninth review: no platform page lives at the apex; it resolves to the public address.
    assertFalse(Sessions.admitsOrigin("https://example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://node.example.com", DOMAIN));
    // qits-3523: qits-public may be hostile; deeper names and other projects are no platform page.
    assertFalse(Sessions.admitsOrigin("https://public.qits.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://PUBLIC.qits.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://public.qits.example.com:443", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://x.public.qits.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://a.b.c.d.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://a.b.qits.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://app.acme.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://-x.qits.example.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://null", DOMAIN));
    // Eighth review: no explicit port, as in the Go library.
    assertFalse(Sessions.admitsOrigin("https://landing.qits.example.com:8443", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://landing.qits.example.com:443", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://qits.example.com:1", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://qits.example.com:", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://landing.qits.example.com.", DOMAIN));
    assertFalse(Sessions.admitsOrigin("http://landing.qits.example.com", DOMAIN), "https only");
    assertFalse(Sessions.admitsOrigin("https://example.com.evil.example", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://evilexample.com", DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://landing.qits.example.com/path", DOMAIN));
    assertFalse(Sessions.admitsOrigin("null", DOMAIN));
    assertFalse(Sessions.admitsOrigin(null, DOMAIN));
    assertFalse(Sessions.admitsOrigin("https://landing.qits.example.com", ""), "no domain, no page");
  }

  @Test
  void onlyARequestThatCouldRenderALoginPageIsRedirected() {
    assertTrue(Sessions.isNavigation(HttpMethod.GET, "navigate", "text/html"));
    assertTrue(Sessions.isNavigation(HttpMethod.POST, "navigate", null), "a form post is one");
    assertFalse(Sessions.isNavigation(HttpMethod.GET, "cors", "text/html"));
    assertFalse(Sessions.isNavigation(HttpMethod.GET, "websocket", "text/html"));
    assertTrue(Sessions.isNavigation(HttpMethod.GET, null, "text/html,application/xhtml+xml;q=0.9"));
    assertFalse(Sessions.isNavigation(HttpMethod.GET, null, "application/json"));
    assertFalse(Sessions.isNavigation(HttpMethod.POST, null, "text/html"));
    assertFalse(Sessions.isNavigation(HttpMethod.GET, null, null));
  }

  @Test
  void theRedirectTargetCanOnlyEverBeAPathOnThisHost() {
    assertEquals("/projects/7?tab=runs", Sessions.redirectTarget("/projects/7?tab=runs"));
    assertEquals("/", Sessions.redirectTarget("//evil.example.com/steal"));
    assertEquals("/", Sessions.redirectTarget("https://evil.example.com/steal"));
    assertEquals("/", Sessions.redirectTarget("/\\evil.example.com"));
    assertEquals("/", Sessions.redirectTarget("\\\\evil.example.com"));
    assertEquals("/", Sessions.redirectTarget("/ok\r\nLocation: http://evil.example.com"));
    assertEquals("/", Sessions.redirectTarget(null));
    assertEquals("/", Sessions.redirectTarget(""));
  }

  @Test
  void theLoginPageReturnsToTheRequestedNameOnlyWhenItIsOurs() {
    assertEquals(
        "https://idp.qits.example.com/idp/login?return_host=docs.qits.example.com&return_path=%2Fguide%3Fa%3D1",
        Sessions.loginLocation(
            "https://idp.qits.example.com", "/idp/login", DOMAIN, "docs.qits.example.com", "/guide?a=1"));
    assertEquals(
        "https://idp.qits.example.com/idp/login?return_host=qits.example.com&return_path=%2F",
        Sessions.loginLocation(
            "https://idp.qits.example.com", "/idp/login", DOMAIN, "evil.example", "//evil.example"),
        "a foreign name falls back to the platform door, a foreign path to /");
    assertEquals(
        "https://idp.qits.example.com/idp/login?return_host=qits.example.com&return_path=%2Fx",
        Sessions.loginLocation(
            "https://idp.qits.example.com", "/idp/login", DOMAIN, "public.qits.example.com", "/x"),
        "qits-3523: never back to qits-public's host");
    assertEquals(
        "https://idp.qits.example.com/idp/login?return_host=qits.example.com&return_path=%2Fx",
        Sessions.loginLocation(
            "https://idp.qits.example.com", "/idp/login", DOMAIN, "a.public.qits.example.com:443", "/x"));
  }

  /**
   * Ninth review: a login returns only to a private application host, qits.<domain> or
   * <app>.qits.<domain>; everything else returns to the door.
   */
  @Test
  void aLoginReturnsOnlyToAPrivateApplicationHost() {
    for (String host : List.of("qits.example.com", "ci.qits.example.com", "CI.Qits.example.com")) {
      assertEquals(
          "https://idp.qits.example.com/idp/login?return_host="
              + host.toLowerCase(java.util.Locale.ROOT)
              + "&return_path=%2Fx",
          Sessions.loginLocation("https://idp.qits.example.com", "/idp/login", DOMAIN, host, "/x"),
          host);
    }
    for (String host :
        List.of(
            "example.com",
            "node.example.com",
            "x.node.example.com",
            "public.qits.example.com",
            "projects.dev.qits.example.com",
            "ci.acme.example.com",
            "qits.example.com.evil.tld",
            "ci.qits.example.com:8443",
            "qits.example.com:443",
            "ci.qits.example.com.")) {
      assertEquals(
          "https://idp.qits.example.com/idp/login?return_host=qits.example.com&return_path=%2Fx",
          Sessions.loginLocation("https://idp.qits.example.com", "/idp/login", DOMAIN, host, "/x"),
          host);
    }
  }

  @Test
  void aSessionNeedsAUserAndMayLackAReadableExpiry() {
    assertNotNull(Sessions.read("{\"userId\":\"an-id\",\"username\":\"operator\"}"));
    assertNull(Sessions.read("{\"username\":\"operator\"}"));
    assertNull(Sessions.read("not json at all"));
    assertEquals(Long.MAX_VALUE, Sessions.read("{\"userId\":\"an-id\"}").expiresAtMillis());
    assertEquals(
        Instant.parse("2030-01-01T00:00:00Z").toEpochMilli(),
        Sessions.read("{\"userId\":\"an-id\",\"expiresAt\":\"2030-01-01T00:00:00Z\"}")
            .expiresAtMillis());
  }
}
