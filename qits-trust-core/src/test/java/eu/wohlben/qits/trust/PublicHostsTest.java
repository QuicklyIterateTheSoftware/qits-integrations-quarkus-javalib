package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** qits-5005: neither client sends a token to a public host, though the configuration names it. */
class PublicHostsTest {

  private static final BearerSource HELD = () -> BearerSource.Lookup.of("tok-1");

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
        url -> {
          BearerSource source = HELD.to(URI.create(url), PublicHostTable.DOMAIN);
          assertEquals(source.lookup().present(), source.refresh().present(), url);
          return source.lookup().present() ? "sent" : "refused";
        });
  }

  /** The clients ask the source themselves, with the domain of the configuration. */
  @Test
  void aWorkloadCertificateIsNotAskedForAtAPublicHost() {
    String before = System.getProperty("QITS_DOMAIN");
    System.setProperty("QITS_DOMAIN", PublicHostTable.DOMAIN);
    try {
      URI url = URI.create("https://acme.public.example.org:8443/x");
      WorkloadClient client =
          new WorkloadClient(HttpClient.newHttpClient(), url, HELD, Duration.ofSeconds(5));
      WorkloadKeeper.Refused refused =
          assertThrows(WorkloadKeeper.Refused.class, () -> client.issue(TestCa.ec()));
      assertTrue(refused.getMessage().contains("public host"), refused.getMessage());
    } finally {
      if (before == null) {
        System.clearProperty("QITS_DOMAIN");
      } else {
        System.setProperty("QITS_DOMAIN", before);
      }
    }
  }
}
