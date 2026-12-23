package eu.wohlben.qits.telemetry;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

/** qits-5005: an export to a public host carries no token, though the configuration names it. */
class PublicHostsTest {

  @Test
  void theTableOfHosts() throws Exception {
    PublicHostTable.check(
        "host", host -> PublicHosts.isPublic(host, " .Example.ORG. ") ? "public" : "other");
    assertFalse(PublicHosts.isPublic("public.example.org", ""));
    assertFalse(PublicHosts.isPublic("public.example.org", null));
    assertFalse(PublicHosts.isPublic(null, PublicHostTable.DOMAIN));
  }

  @Test
  void theTableOfAddresses() throws Exception {
    PublicHostTable.check(
        "bearer",
        url ->
            OidcBearerSource.publicHost(url, PublicHostTable.DOMAIN).isPresent()
                ? "refused"
                : "sent");
  }
}
