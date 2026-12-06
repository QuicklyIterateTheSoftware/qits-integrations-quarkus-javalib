package eu.wohlben.qits.ingress.tls;

/**
 * Where the TLS listener's certificate comes from: the seam for qits-3258.
 *
 * <p>The default bean, {@link FileCertificateSource}, reads {@code QITS_TLS_CERT_FILE} and {@code
 * QITS_TLS_KEY_FILE}. A library that fetches the certificate (qits-certificates-client) supplies
 * its own {@code @ApplicationScoped} bean of this type, which replaces the default.
 *
 * <p>{@link #current()} is asked whenever the listener (re)loads. When a source has a new pair, it
 * calls every {@link #onChange} listener; qits-ingress-core then reloads the {@code qits-wildcard}
 * TLS configuration and the HTTP server swaps it in without a restart. Calling {@code
 * TlsConfiguration.reload()} directly has the same effect.
 */
public interface CertificateSource {

  /**
   * The pair to serve now.
   *
   * @throws IllegalStateException when there is none; at startup that stops the service
   */
  PemPair current();

  /** Register a listener for "{@link #current()} has a new pair". */
  void onChange(Runnable listener);
}
