package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class AnchorBundleTest {

  @Test
  void oneCaIsABundle() {
    assertEquals(Optional.empty(), AnchorBundle.refusal(Fixtures.CA_ONE));
  }

  @Test
  void severalCasAreABundle() {
    assertEquals(Optional.empty(), AnchorBundle.refusal(Fixtures.CA_ONE + Fixtures.CA_TWO));
  }

  @Test
  void aLeafIsRefused() {
    String why = AnchorBundle.refusal(Fixtures.LEAF).orElseThrow();
    assertTrue(why.contains("not a CA"), why);
  }

  @Test
  void oneLeafAmongCasRefusesTheWholeBundle() {
    String why = AnchorBundle.refusal(Fixtures.CA_ONE + Fixtures.LEAF).orElseThrow();
    assertTrue(why.contains("certificate 1") && why.contains("not a CA"), why);
  }

  @Test
  void anythingButCertificatesIsRefused() {
    assertTrue(AnchorBundle.refusal(null).isPresent());
    assertTrue(AnchorBundle.refusal("").isPresent());
    assertTrue(AnchorBundle.refusal("<html>gateway</html>").isPresent());
    assertTrue(
        AnchorBundle.refusal("-----BEGIN CERTIFICATE-----\nnot base64\n-----END CERTIFICATE-----\n")
            .isPresent());
  }
}
