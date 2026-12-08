package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The claim file, with the deployer's rules (PublicDeclarationParser). */
class ClaimFileTest {

  @Test
  void theDeclaredPrefixesAreReadInOrder() {
    assertEquals(
        List.of("/onboarding/api/redeem", "/onboarding/hooks"),
        ClaimFile.parse(
            "version: 1   # the format\nclaims:\n  - prefix: /onboarding/api/redeem\n  - prefix: \"/onboarding/hooks\"\n",
            "public.yml"));
    assertEquals(List.of(), ClaimFile.parse("version: 1\nclaims: []\n", "public.yml"));
  }

  @Test
  void everyRuleRefusesTheWholeFile() {
    for (String bad :
        List.of(
            "claims: []\n",
            "version: 2\nclaims: []\n",
            "version: 1\n",
            "version: 1\nclaims: []\nextra: x\n",
            "version: 1\nversion: 1\nclaims: []\n",
            "version: 1\nclaims:\n  - prefix: /a/\n",
            "version: 1\nclaims:\n  - prefix: /A\n",
            "version: 1\nclaims:\n  - prefix: /a\n  - prefix: /a\n",
            "version: 1\nclaims:\n  - prefix: /q/health\n",
            "version: 1\nclaims:\n  - prefix: /.well-known/acme\n",
            "version: 1\nclaims:\n  - path: /a\n",
            "version: 1\nclaims:\n\t- prefix: /a\n")) {
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> ClaimFile.parse(bad, "public.yml"), bad);
      assertTrue(e.getMessage().startsWith("public.yml"), e.getMessage());
    }
  }

  @Test
  void aVariantReadsItsOwnFile() {
    assertEquals("public.yml", ClaimFile.name(null));
    assertEquals("public.yml", ClaimFile.name(" "));
    assertEquals("public.canary.yml", ClaimFile.name("canary"));
  }
}
