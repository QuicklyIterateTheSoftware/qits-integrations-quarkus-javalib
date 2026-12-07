package eu.wohlben.qits.ingress;

import eu.wohlben.qits.ingress.tls.WildcardTls;
import io.quarkus.arc.profile.IfBuildProfile;
import io.quarkus.tls.KeyStoreAndKeyCertOptions;
import io.quarkus.tls.KeyStoreProvider;
import io.smallrye.common.annotation.Identifier;
import io.vertx.core.Vertx;
import io.vertx.core.net.PemKeyCertOptions;
import jakarta.enterprise.context.ApplicationScoped;
import java.math.BigInteger;
import java.nio.file.Files;

/**
 * A service's own key store provider for {@value WildcardTls#NAME}, as qits-mirror-service up to
 * 2026.1207.72920 registers it ({@code DirectTls}): serves its own certificate, serial {@value
 * #SERIAL}, and nothing while its own switch is off. Exists only in the {@value #PROFILE} build
 * profile, so the other suites never see it.
 */
@ApplicationScoped
@Identifier(WildcardTls.NAME)
@IfBuildProfile(OwnKeyStore.PROFILE)
public class OwnKeyStore implements KeyStoreProvider {

  static final String PROFILE = "own-key-store";

  static final long SERIAL = 4242;

  static final String SWITCH = "test.own-key-store.enabled";

  @Override
  public KeyStoreAndKeyCertOptions getKeyStore(Vertx vertx) {
    boolean enabled =
        org.eclipse.microprofile.config.ConfigProvider.getConfig()
            .getOptionalValue(SWITCH, Boolean.class)
            .orElse(false);
    if (!enabled) {
      return null;
    }
    try {
      TlsFiles files = new TlsFiles(Files.createTempDirectory("own-key-store"));
      BigInteger written = files.write(SERIAL);
      if (written.longValue() != SERIAL) {
        throw new IllegalStateException("unexpected serial " + written);
      }
      PemKeyCertOptions options =
          new PemKeyCertOptions().setCertPath(files.cert.toString()).setKeyPath(files.key.toString());
      return new KeyStoreAndKeyCertOptions(options.loadKeyStore(vertx), options);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
