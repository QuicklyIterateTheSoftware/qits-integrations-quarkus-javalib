package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** qits-3523: the host this module claims on is the one qits-ingress-core refuses as a page. */
class PublicLabelTest {

  @Test
  void theLabelIsTheIngressOne() throws Exception {
    String hosts =
        Files.readString(
            Path.of("../qits-ingress-core/src/main/java/eu/wohlben/qits/ingress/PlatformHosts.java"));
    assertTrue(
        hosts.contains("public static final String PUBLIC_LABEL = \"" + PublicClaimSettings.PUBLIC_LABEL + "\";"),
        "PlatformHosts.PUBLIC_LABEL differs from PublicClaimSettings.PUBLIC_LABEL");
  }
}
