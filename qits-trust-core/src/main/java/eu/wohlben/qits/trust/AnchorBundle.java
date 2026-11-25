package eu.wohlben.qits.trust;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Optional;

/**
 * The gate a fetched body passes before it can become the bundle: at least one X.509 certificate,
 * and every certificate a CA ({@code basicConstraints} CA:true). The JDK's {@link
 * CertificateFactory} parses the PEM; nothing else is needed.
 *
 * <p>A leaf, a body with no certificate in it (an HTML error page answered 200, an empty string)
 * and anything unparsable is refused: what is handed to containers as trust must be nothing but
 * trust anchors.
 */
public final class AnchorBundle {

  private AnchorBundle() {}

  /** Why {@code pem} is refused, or empty when it is an acceptable bundle. */
  public static Optional<String> refusal(String pem) {
    if (pem == null || pem.isBlank()) {
      return Optional.of("the body is empty");
    }
    if (!pem.contains("-----BEGIN CERTIFICATE-----")) {
      return Optional.of("the body holds no PEM certificate");
    }
    Collection<? extends Certificate> certificates;
    try {
      // A fresh factory per call: nothing is created at build time or shared across threads.
      certificates =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(
                  new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    } catch (CertificateException | RuntimeException e) {
      return Optional.of("the body does not parse as X.509: " + e.getMessage());
    }
    if (certificates.isEmpty()) {
      return Optional.of("the body holds no X.509 certificate");
    }
    int index = 0;
    for (Certificate certificate : certificates) {
      if (!(certificate instanceof X509Certificate x509)) {
        return Optional.of("certificate " + index + " is not X.509");
      }
      if (x509.getBasicConstraints() < 0) {
        return Optional.of(
            "certificate "
                + index
                + " ("
                + x509.getSubjectX500Principal().getName()
                + ") is not a CA (basicConstraints CA:true missing)");
      }
      index++;
    }
    return Optional.empty();
  }
}
