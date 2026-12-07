package eu.wohlben.qits.ingress;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.nio.file.Files;
import java.util.Map;

/**
 * The deployer's variables for {@code tls: wildcard} (serial 1), the service's own certificate for
 * its own TLS port (serial {@value #OWN_SERIAL}), and the separate listener on a free port.
 */
public class SeparateListenerResource implements QuarkusTestResourceLifecycleManager {

  static final long OWN_SERIAL = 7777;

  private TlsFiles files;

  @Override
  public Map<String, String> start() {
    TlsFiles own;
    try {
      files = new TlsFiles(Files.createTempDirectory("qits-ingress-separate"));
      files.write(1);
      own = new TlsFiles(Files.createTempDirectory("qits-ingress-own"));
      own.write(OWN_SERIAL);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    String prefix = "quarkus.tls." + SeparateListenerProfile.OWN_TLS + ".key-store.pem.0.";
    return Map.of(
        "QITS_TLS_CERT_FILE", files.cert.toString(),
        "QITS_TLS_KEY_FILE", files.key.toString(),
        "QITS_SERVED_HOSTS", TlsProfile.HOST,
        "QITS_DOMAIN", TlsProfile.DOMAIN,
        "qits.ingress.tls.separate-port", "0",
        prefix + "cert", own.cert.toString(),
        prefix + "key", own.key.toString(),
        // Read only where the own port asks for a client certificate (SeparateListenerIsolationTest).
        "quarkus.tls." + SeparateListenerProfile.OWN_TLS + ".trust-store.pem.certs", own.cert.toString());
  }

  @Override
  public void inject(TestInjector testInjector) {
    testInjector.injectIntoFields(files, new TestInjector.MatchesType(TlsFiles.class));
  }

  @Override
  public void stop() {}
}
