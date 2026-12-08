package eu.wohlben.qits.publicclaim;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;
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
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/** Test CAs: the platform's anchors (workload certificates) and a public CA (qits-public's name). */
final class TestPki {

  /** One certificate and its key. */
  record Pair(PrivateKey key, X509Certificate certificate) {
    X509KeyManager keyManager() {
      try {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("k", key, new char[0], new Certificate[] {certificate});
        KeyManagerFactory f = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        f.init(store, new char[0]);
        return (X509KeyManager) f.getKeyManagers()[0];
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private static final AtomicLong SERIALS = new AtomicLong(100);

  final Pair ca;
  private final X500Name name;

  TestPki(String cn) {
    try {
      KeyPair keys = ec();
      name = new X500Name("CN=" + cn);
      Instant now = Instant.now();
      X509v3CertificateBuilder b =
          new JcaX509v3CertificateBuilder(
                  name, BigInteger.valueOf(SERIALS.incrementAndGet()),
                  Date.from(now.minus(Duration.ofDays(1))), Date.from(now.plus(Duration.ofDays(30))),
                  name, keys.getPublic())
              .addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
              .addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      ca = new Pair(keys.getPrivate(), sign(b, keys.getPrivate()));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  X509TrustManager trust() {
    try {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      store.setCertificateEntry("ca", ca.certificate());
      TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      f.init(store);
      return (X509TrustManager) f.getTrustManagers()[0];
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** A server certificate for a DNS name. */
  Pair server(String dns) {
    return leaf(new GeneralName(GeneralName.dNSName, dns), KeyPurposeId.id_kp_serverAuth);
  }

  /** A workload certificate as qits-certificates issues it: application principal, clientAuth. */
  Pair workload(String application) {
    return leaf(
        new GeneralName(GeneralName.uniformResourceIdentifier, "urn:qits:principal:application:" + application),
        KeyPurposeId.id_kp_clientAuth);
  }

  private Pair leaf(GeneralName san, KeyPurposeId purpose) {
    try {
      KeyPair keys = ec();
      Instant now = Instant.now();
      X509v3CertificateBuilder b =
          new JcaX509v3CertificateBuilder(
                  name, BigInteger.valueOf(SERIALS.incrementAndGet()),
                  Date.from(now.minus(Duration.ofMinutes(5))), Date.from(now.plus(Duration.ofHours(24))),
                  new X500Name("CN=leaf"), keys.getPublic())
              .addExtension(Extension.subjectAlternativeName, false, new GeneralNames(san))
              .addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(purpose))
              .addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
      return new Pair(keys.getPrivate(), sign(b, ca.key()));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static X509Certificate sign(X509v3CertificateBuilder b, PrivateKey key) throws Exception {
    return new JcaX509CertificateConverter()
        .getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(key)));
  }

  private static KeyPair ec() throws Exception {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
    return g.generateKeyPair();
  }
}
