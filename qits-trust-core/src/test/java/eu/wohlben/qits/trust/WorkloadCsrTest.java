package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.junit.jupiter.api.Test;

/** The hand-encoded CSR is a PKCS#10 request Bouncy Castle (and so qits-certificates) takes. */
class WorkloadCsrTest {

  @Test
  void theCsrParsesVerifiesAndCarriesTheKeyAndNothingElse() throws Exception {
    KeyPair keys = TestCa.ec();
    String pem = WorkloadCsr.pem(keys);
    assertTrue(pem.startsWith("-----BEGIN CERTIFICATE REQUEST-----\n"), pem);
    assertTrue(pem.endsWith("\n-----END CERTIFICATE REQUEST-----\n"), pem);
    assertTrue(!pem.contains("PRIVATE KEY"));

    PKCS10CertificationRequest csr = TestCa.parse(pem);
    assertArrayEquals(keys.getPublic().getEncoded(), csr.getSubjectPublicKeyInfo().getEncoded());
    assertEquals(0, csr.getSubject().getRDNs().length, "an empty subject: the CA names it");
    assertEquals(0, csr.getAttributes().length, "no extensionRequest: the CA ignores names anyway");
    assertEquals("1.2.840.10045.4.3.2", csr.getSignatureAlgorithm().getAlgorithm().getId());
  }

  @Test
  void everyCallSignsAfresh() throws Exception {
    KeyPair keys = TestCa.ec();
    // ECDSA signatures are randomized: two requests over one key differ, and both verify.
    String one = WorkloadCsr.pem(keys);
    String two = WorkloadCsr.pem(keys);
    TestCa.parse(one);
    TestCa.parse(two);
    assertTrue(!one.equals(two));
  }
}
