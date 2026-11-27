package eu.wohlben.qits.trust;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.Signature;
import java.util.Base64;

/**
 * A PKCS#10 certificate request over an EC key, DER-encoded by hand so that no consumer needs
 * Bouncy Castle (qits-2758). The CA takes only the key from it (qits-2756), so it names nothing: an
 * empty subject and no attributes. Signed {@code SHA256withECDSA} with a {@link Signature} made per
 * call; nothing here is static state.
 */
final class WorkloadCsr {

  /** ecdsa-with-SHA256, 1.2.840.10045.4.3.2, with absent parameters (RFC 5758). */
  private static final byte[] ECDSA_WITH_SHA256 = {
    0x30, 0x0a, 0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02
  };

  private WorkloadCsr() {}

  /** The request as one {@code CERTIFICATE REQUEST} PEM block. */
  static String pem(KeyPair keys) throws GeneralSecurityException {
    String base64 = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der(keys));
    return "-----BEGIN CERTIFICATE REQUEST-----\n" + base64 + "\n-----END CERTIFICATE REQUEST-----\n";
  }

  static byte[] der(KeyPair keys) throws GeneralSecurityException {
    byte[] info =
        tlv(
            0x30,
            concat(
                new byte[] {0x02, 0x01, 0x00}, // version v1
                new byte[] {0x30, 0x00}, // subject: the empty Name
                keys.getPublic().getEncoded(), // SubjectPublicKeyInfo
                new byte[] {(byte) 0xa0, 0x00})); // attributes [0]: none
    Signature signer = Signature.getInstance("SHA256withECDSA");
    signer.initSign(keys.getPrivate());
    signer.update(info);
    byte[] signature = signer.sign();
    byte[] bits = new byte[signature.length + 1]; // no unused bits
    System.arraycopy(signature, 0, bits, 1, signature.length);
    return tlv(0x30, concat(info, ECDSA_WITH_SHA256, tlv(0x03, bits)));
  }

  private static byte[] tlv(int tag, byte[] value) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(value.length + 4);
    out.write(tag);
    int length = value.length;
    if (length < 0x80) {
      out.write(length);
    } else if (length < 0x100) {
      out.write(0x81);
      out.write(length);
    } else {
      out.write(0x82);
      out.write(length >> 8);
      out.write(length & 0xff);
    }
    out.writeBytes(value);
    return out.toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }
}
