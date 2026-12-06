package eu.wohlben.qits.ingress.tls;

/**
 * A certificate and its key, both PEM.
 *
 * @param certificateChain the leaf first, then its intermediates
 * @param privateKey the leaf's private key (PKCS#8 or PKCS#1)
 */
public record PemPair(String certificateChain, String privateKey) {

  public PemPair {
    if (certificateChain == null || certificateChain.isBlank()) {
      throw new IllegalArgumentException("a certificate pair needs a certificate chain");
    }
    if (privateKey == null || privateKey.isBlank()) {
      throw new IllegalArgumentException("a certificate pair needs a private key");
    }
  }

  /** Never the key. */
  @Override
  public String toString() {
    return "PemPair[" + certificateChain.length() + " chars of chain, key withheld]";
  }
}
