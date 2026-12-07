package eu.wohlben.qits.ingress.tls;

import eu.wohlben.qits.ingress.DirectIngress;
import io.quarkus.arc.DefaultBean;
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
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

/**
 * The key store of the TLS configuration {@value #NAME}, built from the {@link CertificateSource}.
 *
 * <p>The bean always exists; whether it holds a key store is decided at run time, by {@link
 * DirectIngress#active}. Off (no certificate handed over, or {@code QITS_INGRESS_TLS_ENABLED=false}):
 * no key store, the configuration {@value #NAME} holds nothing and no listener uses it, and the
 * certificate source is never asked. On: the pair from the {@link CertificateSource}, and {@link
 * DirectIngress} points the HTTP server at {@value #NAME} on 443.
 *
 * <p>There is no build-time condition on purpose. A bean switched by a build property would demand
 * the certificate at every start of an image built with it on, and a test profile that set it
 * would also be seen at build time.
 *
 * <p>A {@link DefaultBean}: a service that still registers its own {@code KeyStoreProvider} named
 * {@value #NAME} (qits-mirror-service up to 2026.1207.72920, {@code DirectTls}) keeps it, and this
 * bean is dropped. Without that, Quarkus finds two providers for one TLS configuration and the
 * service does not start, even with TLS off.
 *
 * <p>A change in the source reloads the configuration and fires {@link CertificateUpdatedEvent},
 * on which the HTTP server swaps the certificate in place. Open connections keep the old one.
 */
@DefaultBean
@ApplicationScoped
@Identifier(WildcardTls.NAME)
public class WildcardTls implements KeyStoreProvider {

  private static final Logger LOG = Logger.getLogger(WildcardTls.class);

  /** The TLS configuration's name, as {@code quarkus.http.tls-configuration-name} reads it. */
  public static final String NAME = "qits-wildcard";

  /** Looked up only when on: the file source fails without its files. */
  @Inject Instance<CertificateSource> source;

  @Inject Config config;

  /** Looked up late: the registry is built from the key stores, this one included. */
  @Inject Instance<TlsConfigurationRegistry> registry;

  @Inject Event<CertificateUpdatedEvent> updated;

  @Override
  public KeyStoreAndKeyCertOptions getKeyStore(Vertx vertx) {
    if (!active()) {
      return null;
    }
    PemPair pair = source.get().current();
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
    if (!active()) {
      return;
    }
    CertificateSource active = source.get();
    active.onChange(this::reload);
    LOG.infof("TLS on 443: configuration %s follows %s", NAME, active.getClass().getSimpleName());
  }

  /** Whether direct ingress is on, from the same run-time values {@link DirectIngress} read. */
  boolean active() {
    return DirectIngress.active(name -> config.getOptionalValue(name, String.class).orElse(null));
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
