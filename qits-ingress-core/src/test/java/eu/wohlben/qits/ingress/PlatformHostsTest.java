package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** qits-3523: qits-public's host is never one of the platform's pages. */
class PlatformHostsTest {

  @Test
  void thePublicHostIsKnown() {
    assertEquals("public.qits.example.com", PlatformHosts.publicHost("example.com"));
    assertTrue(PlatformHosts.isPublic("public.qits.example.com", "example.com"));
    assertTrue(PlatformHosts.isPublic("PUBLIC.qits.example.com.", "example.com"));
    assertTrue(PlatformHosts.isPublic("a.public.qits.example.com", "example.com"));
    assertFalse(PlatformHosts.isPublic("xpublic.qits.example.com", "example.com"));
    assertTrue(PlatformHosts.isPublic("public.example.com", "example.com"), "qits-5005");
    assertFalse(PlatformHosts.isPublic("public.qits.", ""));
    assertFalse(PlatformHosts.isPublic(null, "example.com"));
  }

  @Test
  void aPrivatePageIsTheApexTheDoorOrOneApplication() {
    assertFalse(PlatformHosts.isPrivatePage("example.com", "example.com"), "the apex");
    assertFalse(PlatformHosts.isPrivatePage("node.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("x.node.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("qits.example.com.evil.tld", "example.com"));
    assertTrue(PlatformHosts.isPrivatePage("qits.example.com", "example.com"));
    assertTrue(PlatformHosts.isPrivatePage("ci.qits.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("public.qits.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("public.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("ci.public.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("a.b.qits.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("ci.acme.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("ci-.qits.example.com", "example.com"));
    assertFalse(PlatformHosts.isPrivatePage("ci.qits.example.com", ""));
  }
}
