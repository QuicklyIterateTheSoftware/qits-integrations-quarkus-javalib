package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** qits-5005: a public host gets no credential and no sign-in, by the table both libraries test. */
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
        url -> PublicHosts.isPublicAddress(url, PublicHostTable.DOMAIN) ? "refused" : "sent");
    assertTrue(PublicHosts.isPublicAddress("https://public%2Eexample.org/", PublicHostTable.DOMAIN));
    assertTrue(PublicHosts.isPublicAddress("not an address", PublicHostTable.DOMAIN));
    assertFalse(PublicHosts.isPublicAddress("http://dev_qits_idp:8080/", PublicHostTable.DOMAIN));
    assertFalse(PublicHosts.isPublicAddress("https://public.example.org/", ""));
  }

  @Test
  void theTableOfOrigins() throws Exception {
    PublicHostTable.check(
        "origin",
        origin -> Sessions.admitsOrigin(origin, PublicHostTable.DOMAIN) ? "admitted" : "refused");
  }

  @Test
  void theTableOfReturnHosts() throws Exception {
    PublicHostTable.check(
        "return",
        host -> {
          String location =
              Sessions.loginLocation(
                  "https://idp.qits.example.org", "/idp/login", PublicHostTable.DOMAIN, host, "/x");
          String from = location.substring(location.indexOf("?return_host=") + 13);
          return URLDecoder.decode(from.substring(0, from.indexOf('&')), StandardCharsets.UTF_8);
        });
  }

  @Test
  void theCopiesAreEqual() throws Exception {
    String here = null;
    for (String module : List.of("ingress", "telemetry", "trust")) {
      String copy =
          Files.readString(
              Path.of(
                  "../qits-%1$s-core/src/main/java/eu/wohlben/qits/%1$s/PublicHosts.java"
                      .formatted(module)));
      copy = copy.substring(copy.indexOf('\n'));
      here = here == null ? copy : here;
      assertEquals(here, copy, module);
    }
    assertEquals(PlatformHosts.PUBLIC_LABEL, PublicHosts.LABEL);
  }
}
