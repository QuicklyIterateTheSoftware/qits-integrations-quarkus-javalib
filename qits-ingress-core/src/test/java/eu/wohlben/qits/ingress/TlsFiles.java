package eu.wohlben.qits.ingress;

import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/** The certificate files the TLS suite serves, and a way to replace them while it runs. */
public final class TlsFiles {

  final Path cert;
  final Path key;

  TlsFiles(Path directory) {
    this.cert = directory.resolve("lets-encrypt.crt");
    this.key = directory.resolve("lets-encrypt.key");
  }

  /** Write a fresh self-signed wildcard pair with this serial; returns the serial. */
  BigInteger write(long serial) throws Exception {
    KeyPairGenerator generator =
        KeyPairGenerator.getInstance("EC", new org.bouncycastle.jce.provider.BouncyCastleProvider());
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair keys = generator.generateKeyPair();
    Instant now = Instant.now();
    X500Name name = new X500Name("CN=*.qits.example.test");
    BigInteger number = BigInteger.valueOf(serial);
    X509Certificate certificate =
        new JcaX509CertificateConverter()
            .getCertificate(
                new JcaX509v3CertificateBuilder(
                        name,
                        number,
                        Date.from(now.minus(Duration.ofDays(1))),
                        Date.from(now.plus(Duration.ofDays(30))),
                        name,
                        keys.getPublic())
                    .addExtension(
                        Extension.subjectAlternativeName,
                        false,
                        new GeneralNames(new GeneralName(GeneralName.dNSName, "*.qits.example.test")))
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
    // Key first, then the certificate: the source must survive reading a half-renewed pair.
    // As acme4j writes it for the deployer: a BC key pair as "EC PRIVATE KEY". Vert.x reads that
    // only from a BC key; a SunEC key in the same envelope fails to parse.
    Files.writeString(key, pem(keys));
    Files.writeString(cert, pem(certificate));
    return number;
  }

  private static String pem(Object object) throws Exception {
    StringWriter out = new StringWriter();
    try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
      writer.writeObject(object);
    }
    return out.toString();
  }
}
