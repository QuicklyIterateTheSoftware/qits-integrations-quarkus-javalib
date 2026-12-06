package eu.wohlben.qits.ingress;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.nio.file.Files;
import java.util.Map;

/** Writes a certificate pair before the service starts, as the deployer's mount would. */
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
        "qits.ingress.tls.cert-file", files.cert.toString(),
        "qits.ingress.tls.key-file", files.key.toString());
  }

  @Override
  public void inject(TestInjector testInjector) {
    testInjector.injectIntoFields(files, new TestInjector.MatchesType(TlsFiles.class));
  }

  @Override
  public void stop() {}
}
