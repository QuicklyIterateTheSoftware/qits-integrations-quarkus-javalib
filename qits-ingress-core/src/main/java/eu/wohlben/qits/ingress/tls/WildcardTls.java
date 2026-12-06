package eu.wohlben.qits.ingress.tls;

import io.quarkus.arc.properties.IfBuildProperty;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.tls.CertificateUpdatedEvent;
import io.quarkus.tls.KeyStoreAndKeyCertOptions;
import io.quarkus.tls.KeyStoreProvider;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.smallrye.common.annotation.Identifier;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.PemKeyCertOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.security.KeyStore;
import org.jboss.logging.Logger;

/**
 * The key store of the TLS configuration {@value #NAME}, built from the {@link CertificateSource}.
 *
 * <p>The bean exists only when {@code qits.ingress.tls.enabled=true} at build time. Quarkus checks
 * every key store provider at startup, so an unconditional bean would demand certificate files
 * from every service that merely adds the jar. {@link TlsSwitch} points the HTTP server at {@value
 * #NAME} under the same switch.
 *
 * <p>A change in the source reloads the configuration and fires {@link CertificateUpdatedEvent},
 * on which the HTTP server swaps the certificate in place. Open connections keep the old one.
 */
@ApplicationScoped
@Identifier(WildcardTls.NAME)
@IfBuildProperty(name = "qits.ingress.tls.enabled", stringValue = "true")
public class WildcardTls implements KeyStoreProvider {

  private static final Logger LOG = Logger.getLogger(WildcardTls.class);

  /** The TLS configuration's name, as {@code quarkus.http.tls-configuration-name} reads it. */
  public static final String NAME = "qits-wildcard";

  @Inject CertificateSource source;

  /** Looked up late: the registry is built from the key stores, this one included. */
  @Inject Instance<TlsConfigurationRegistry> registry;

  @Inject Event<CertificateUpdatedEvent> updated;

  @Override
  public KeyStoreAndKeyCertOptions getKeyStore(Vertx vertx) {
    PemPair pair = source.current();
    PemKeyCertOptions options =
        new PemKeyCertOptions()
            .addCertValue(Buffer.buffer(pair.certificateChain()))
            .addKeyValue(Buffer.buffer(pair.privateKey()));
    try {
      KeyStore keyStore = options.loadKeyStore(vertx);
      return new KeyStoreAndKeyCertOptions(keyStore, options);
    } catch (Exception unusable) {
      throw new IllegalStateException("the TLS certificate and key are not a usable pair", unusable);
    }
  }

  void follow(@Observes StartupEvent ignored) {
    source.onChange(this::reload);
    LOG.infof("TLS configuration %s follows %s", NAME, source.getClass().getSimpleName());
  }

  /**
   * Reload {@value #NAME} from the source and hand it to the HTTP server. Blocks until the server
   * took it, so call it off the event loop.
   */
  public void reload() {
    TlsConfiguration configuration = registry.get().get(NAME).orElse(null);
    if (configuration == null) {
      LOG.warnf("no TLS configuration %s is registered; nothing to reload", NAME);
      return;
    }
    if (configuration.reload()) {
      updated.fire(new CertificateUpdatedEvent(NAME, configuration));
      LOG.infof("TLS configuration %s reloaded", NAME);
    } else {
      LOG.warnf("TLS configuration %s could not be reloaded; the served certificate stays", NAME);
    }
  }
}
