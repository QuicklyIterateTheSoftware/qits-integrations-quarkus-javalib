package eu.wohlben.qits.trust;

import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;

/**
 * A stand-in for qits-certificates' workload door (qits-2756), made at run time with Bouncy Castle:
 * a CA that takes the key from a CSR, checks its signature and signs a client certificate for the
 * principal the TEST says, as the real door does from the bearer.
 */
final class TestCa {

  final KeyPair keys;
  final X509Certificate certificate;
  private final AtomicLong serials = new AtomicLong(1);

  TestCa() throws Exception {
    keys = ec();
    Instant now = Instant.now();
    X500Name name = new X500Name("CN=qits test workload CA");
    X509v3CertificateBuilder builder =
        new JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(1000),
                Date.from(now.minus(Duration.ofDays(1))),
                Date.from(now.plus(Duration.ofDays(30))),
                name,
                keys.getPublic())
            .addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
            .addExtension(
                Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    certificate =
        new JcaX509CertificateConverter()
            .getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
  }

  static KeyPair ec() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
    return generator.generateKeyPair();
  }

  /** The CSR, parsed and its signature verified; the test fails when it does not. */
  static PKCS10CertificationRequest parse(String pem) throws Exception {
    try (PEMParser parser = new PEMParser(new StringReader(pem))) {
      PKCS10CertificationRequest csr = (PKCS10CertificationRequest) parser.readObject();
      if (!csr.isSignatureValid(
          new JcaContentVerifierProviderBuilder().build(csr.getSubjectPublicKeyInfo()))) {
        throw new IllegalStateException("the csr's signature does not verify");
      }
      return csr;
    }
  }

  /** A client certificate over the CSR's key for {@code application:<app>}, valid from now on. */
  X509Certificate sign(String csrPem, String application, Instant notBefore, Duration life)
      throws Exception {
    PKCS10CertificationRequest csr = parse(csrPem);
    X509v3CertificateBuilder builder =
        new X509v3CertificateBuilder(
                new X500Name(certificate.getSubjectX500Principal().getName()),
                BigInteger.valueOf(serials.incrementAndGet()),
                Date.from(notBefore),
                Date.from(notBefore.plus(life)),
                new X500Name("CN=application:" + application),
                csr.getSubjectPublicKeyInfo())
            .addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
            .addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature))
            .addExtension(
                Extension.extendedKeyUsage,
                false,
                new ExtendedKeyUsage(
                    new KeyPurposeId[] {KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth}))
            .addExtension(
                Extension.subjectAlternativeName,
                false,
                new GeneralNames(
                    new GeneralName[] {
                      new GeneralName(
                          GeneralName.uniformResourceIdentifier,
                          "urn:qits:principal:application:" + application),
                      new GeneralName(GeneralName.dNSName, "dev-" + application)
                    }));
    return new JcaX509CertificateConverter()
        .getCertificate(
            builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
  }

  /** The door's 201 body for {@code issued}. */
  String answer(X509Certificate issued, String application) throws Exception {
    String certificatePem = pem(issued);
    return new io.vertx.core.json.JsonObject()
        .put("certificate", certificatePem)
        .put("chain", certificatePem + pem(certificate))
        .put("serial", issued.getSerialNumber().toString(16))
        .put("notAfter", issued.getNotAfter().toInstant().toString())
        .put("anchorId", "test-anchor")
        .put("principal", "application:" + application)
        .encode();
  }

  String pem() throws Exception {
    return pem(certificate);
  }

  static String pem(Object object) throws Exception {
    StringWriter out = new StringWriter();
    try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
      writer.writeObject(object);
    }
    return out.toString().replace("\r\n", "\n");
  }
}
