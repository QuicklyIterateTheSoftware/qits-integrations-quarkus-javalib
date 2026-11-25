package eu.wohlben.qits.trust;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** The PEM fixtures: two self-signed CAs (CA:true) and a leaf (CA:false), made with openssl. */
final class Fixtures {

  static final String CA_ONE = read("ca-one.pem");
  static final String CA_TWO = read("ca-two.pem");
  static final String LEAF = read("leaf.pem");

  private Fixtures() {}

  private static String read(String name) {
    try (InputStream in = Fixtures.class.getResourceAsStream("/anchors/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
