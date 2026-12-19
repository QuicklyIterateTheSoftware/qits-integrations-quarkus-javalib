package eu.wohlben.qits.ingress;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.nio.file.Files;
import java.util.Map;

/**
 * What the deployer hands a {@code tls: wildcard} service: a certificate pair written before the
 * service starts, the two variables that name it, the names it serves and the domain.
 *
 * <p>Values from a test resource reach the running service only, never the build. That makes this
 * the run-time-only hand-over a deployed image gets.
 */
public class TlsResource implements QuarkusTestResourceLifecycleManager {

  private TlsFiles files;

  @Override
  public Map<String, String> start() {
    try {
      files = new TlsFiles(Files.createTempDirectory("qits-ingress-tls"));
      files.write(1);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return Map.of(
        "QITS_TLS_CERT_FILE", files.cert.toString(),
        "QITS_TLS_KEY_FILE", files.key.toString(),
        // Comma-separated full names, as the deployer writes them; a second name checks the list.
        "QITS_SERVED_HOSTS", TlsProfile.HOST + ",registry.dev.qits." + TlsProfile.DOMAIN,
        "QITS_DOMAIN", TlsProfile.DOMAIN);
  }

  @Override
  public void inject(TestInjector testInjector) {
    testInjector.injectIntoFields(files, new TestInjector.MatchesType(TlsFiles.class));
  }

  @Override
  public void stop() {}
}
