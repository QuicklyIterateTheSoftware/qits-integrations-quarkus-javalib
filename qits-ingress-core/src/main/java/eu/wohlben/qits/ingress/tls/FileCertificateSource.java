package eu.wohlben.qits.ingress.tls;

import eu.wohlben.qits.ingress.DirectIngress;
import eu.wohlben.qits.ingress.IngressConfig;
import io.quarkus.arc.DefaultBean;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The default {@link CertificateSource}: the two PEM files the deployer names in {@code
 * QITS_TLS_CERT_FILE} and {@code QITS_TLS_KEY_FILE}. Those two variables are the only place the
 * paths come from.
 *
 * <p>Every {@code qits.ingress.tls.reload-period} it reads both files again and, when either
 * changed, tells its listeners. An unreadable file during a reload keeps the pair in service and
 * logs a WARN: a half-written renewal must not take the listener down.
 */
@DefaultBean
@ApplicationScoped
public class FileCertificateSource implements CertificateSource {

  private static final Logger LOG = Logger.getLogger(FileCertificateSource.class);

  @Inject IngressConfig config;

  @ConfigProperty(name = DirectIngress.CERT_FILE)
  Optional<String> certFile;

  @ConfigProperty(name = DirectIngress.KEY_FILE)
  Optional<String> keyFile;

  /** Looked up late: the key store is read while Vert.x itself is still being built. */
  @Inject Instance<Vertx> vertx;

  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

  private volatile PemPair served;

  private long timer = -1;

  @Override
  public synchronized PemPair current() {
    PemPair read = read(path(certFile, DirectIngress.CERT_FILE), path(keyFile, DirectIngress.KEY_FILE));
    served = read;
    return read;
  }

  @Override
  public synchronized void onChange(Runnable listener) {
    listeners.add(listener);
    if (timer < 0) {
      long period = Math.max(1000, config.tls().reloadPeriod().toMillis());
      Vertx running = vertx.get();
      timer =
          running.setPeriodic(
              period,
              id ->
                  running.executeBlocking(
                      () -> {
                        poll();
                        return null;
                      },
                      false));
    }
  }

  /** Read both files; tell the listeners when the pair differs from the one served. */
  void poll() {
    PemPair read;
    try {
      read =
          read(path(certFile, DirectIngress.CERT_FILE), path(keyFile, DirectIngress.KEY_FILE));
    } catch (RuntimeException unreadable) {
      LOG.warnf(
          "the TLS certificate files cannot be read (%s); the served pair stays",
          unreadable.getMessage());
      return;
    }
    if (Objects.equals(read, served)) {
      return;
    }
    LOG.info("the TLS certificate files changed; reloading the listener");
    for (Runnable listener : listeners) {
      listener.run();
    }
  }

  @PreDestroy
  void close() {
    if (timer >= 0) {
      vertx.get().cancelTimer(timer);
    }
  }

  private static Path path(Optional<String> configured, String variable) {
    String value = configured.orElse("").strip();
    if (value.isEmpty()) {
      throw new IllegalStateException(
          variable
              + " names no file. The deployer sets QITS_TLS_CERT_FILE and QITS_TLS_KEY_FILE for"
              + " `tls: wildcard` in deployments.yml.");
    }
    return Path.of(value);
  }

  static PemPair read(Path certFile, Path keyFile) {
    try {
      return new PemPair(
          Files.readString(certFile, StandardCharsets.US_ASCII),
          Files.readString(keyFile, StandardCharsets.US_ASCII));
    } catch (IOException | IllegalArgumentException e) {
      throw new IllegalStateException(
          "cannot read the TLS certificate " + certFile + " and key " + keyFile + ": " + e, e);
    }
  }
}
