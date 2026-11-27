package eu.wohlben.qits.trust;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import org.jboss.logging.Logger;

/**
 * The held workload certificate and its renewal, without CDI or threads, so a test drives it with a
 * clock of its own (qits-2758). {@link WorkloadCertificate} runs {@link #attempt()} on its thread
 * and sleeps for what it answers.
 *
 * <ul>
 *   <li><b>Each attempt makes a new EC P-256 key</b>, in memory, with a {@link SecureRandom} made for
 *       it, and sends only its CSR.
 *   <li><b>After an issue</b> the next attempt is at 2/3 of the certificate's remaining life, give
 *       or take 10% (the jitter), so a fleet that booted together does not renew together.
 *   <li><b>After a failure</b> it is {@code retry} (30s), doubling per failure in a row up to {@code
 *       retryMax} (10m). The certificate held is kept until its {@code notAfter}, then dropped.
 *   <li><b>Logging</b>: one INFO per issue (principal, serial, notAfter), one WARN per failure
 *       streak. Neither ever carries the key, the CSR or the bearer.
 * </ul>
 */
final class WorkloadKeeper {

  private static final Logger LOG = Logger.getLogger(WorkloadKeeper.class);

  /** The fraction of its life after which a certificate is renewed. */
  static final double RENEW_AT = 2.0 / 3.0;

  /** The jitter on the renewal, as a fraction of the pause either way. */
  static final double JITTER = 0.1;

  /** The alias the key manager presents the one pair under. */
  static final String ALIAS = "qits-workload";

  /** One issuance: a certificate for {@code keys}, or why not. */
  @FunctionalInterface
  interface Issuer {
    Held issue(KeyPair keys) throws Refused;
  }

  /** Why an issuance failed: a short reason for the WARN, never a secret. */
  static final class Refused extends Exception {
    Refused(String reason) {
      super(reason, null, false, false);
    }
  }

  /**
   * A certificate held, with its key. Deliberately not a record: its {@code toString} must not
   * print the key.
   */
  static final class Held {
    final PrivateKey key;
    final X509Certificate[] chain;
    final String serial;
    final String principal;
    final Instant notBefore;
    final Instant notAfter;

    Held(
        PrivateKey key,
        X509Certificate[] chain,
        String serial,
        String principal,
        Instant notBefore,
        Instant notAfter) {
      this.key = key;
      this.chain = chain;
      this.serial = serial;
      this.principal = principal;
      this.notBefore = notBefore;
      this.notAfter = notAfter;
    }

    @Override
    public String toString() {
      return "workload certificate " + principal + " serial=" + serial + " notAfter=" + notAfter;
    }
  }

  private final Issuer issuer;
  private final Clock clock;
  private final DoubleSupplier random;
  private final Duration retry;
  private final Duration retryMax;
  private final String where;

  private volatile Held held;

  private int failures;

  /**
   * @param random a value in [0, 1) per renewal, for the jitter
   * @param where the door, for the log lines
   */
  WorkloadKeeper(
      Issuer issuer,
      Clock clock,
      DoubleSupplier random,
      Duration retry,
      Duration retryMax,
      String where) {
    this.issuer = issuer;
    this.clock = clock;
    this.random = random;
    this.retry = retry;
    this.retryMax = retryMax;
    this.where = where;
  }

  /** The certificate held, while it is still valid. */
  Optional<Held> current() {
    Held current = held;
    if (current == null || !current.notAfter.isAfter(clock.instant())) {
      return Optional.empty();
    }
    return Optional.of(current);
  }

  /** One issuance, and the pause before the next. Serialized; never throws. */
  synchronized Duration attempt() {
    String failure;
    try {
      Held issued = issuer.issue(keys());
      held = issued;
      if (failures > 0) {
        LOG.infof("Workload certificates from %s are issued again", where);
      }
      failures = 0;
      LOG.infof(
          "Workload certificate issued for %s: serial %s, notAfter %s",
          issued.principal, issued.serial, issued.notAfter);
      return renewal(issued);
    } catch (Refused e) {
      failure = e.getMessage();
    } catch (GeneralSecurityException | RuntimeException e) {
      failure = e.toString();
    }
    failures++;
    if (failures == 1) {
      Held kept = held;
      LOG.warnf(
          "A workload certificate could not be had from %s: %s. %s Said once; the next line is the"
              + " INFO when one is issued again.",
          where,
          failure,
          kept != null && kept.notAfter.isAfter(clock.instant())
              ? "Keeping the one held until " + kept.notAfter + "."
              : "None is held, so the service goes without one.");
    } else {
      LOG.debugf("Workload certificates from %s still failing: %s", where, failure);
    }
    return backoff(failures);
  }

  /** 2/3 of the remaining life, with the jitter; at least a second. */
  Duration renewal(Held issued) {
    long life = Duration.between(clock.instant(), issued.notAfter).toMillis();
    double factor = 1 + JITTER * (2 * random.getAsDouble() - 1);
    long pause = (long) (life * RENEW_AT * factor);
    return Duration.ofMillis(Math.max(pause, 1000));
  }

  /** {@code retry} doubled for each failure after the first, at most {@code retryMax}. */
  Duration backoff(int failuresInARow) {
    Duration pause = retry;
    for (int i = 1; i < failuresInARow && pause.compareTo(retryMax) < 0; i++) {
      pause = pause.multipliedBy(2);
    }
    return pause.compareTo(retryMax) > 0 ? retryMax : pause;
  }

  /** A fresh pair for every request: a renewal never reuses a key. */
  private static KeyPair keys() throws GeneralSecurityException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
    return generator.generateKeyPair();
  }

  /** A key manager that always presents the pair held now, or none. */
  X509ExtendedKeyManager keyManager() {
    return new Rotating(this::current);
  }

  /**
   * The one alias, {@value #ALIAS}, while a certificate is held. JSSE asks on every full handshake,
   * so a renewal is presented from the next one on.
   */
  static final class Rotating extends X509ExtendedKeyManager {

    private final Supplier<Optional<Held>> source;

    /** @param source the pair held now, or empty */
    Rotating(Supplier<Optional<Held>> source) {
      this.source = source;
    }

    private String alias(String[] keyTypes) {
      Optional<Held> current = source.get();
      if (current.isEmpty()) {
        return null;
      }
      String type = current.get().key.getAlgorithm();
      return keyTypes == null || Arrays.asList(keyTypes).contains(type) ? ALIAS : null;
    }

    private String alias(String keyType) {
      return alias(keyType == null ? null : new String[] {keyType});
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
      String alias = alias(keyType);
      return alias == null ? null : new String[] {alias};
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
      return alias(keyType);
    }

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
      return alias(keyType);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
      return getClientAliases(keyType, issuers);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
      return alias(keyType);
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
      return alias(keyType);
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      if (!ALIAS.equals(alias)) {
        return null;
      }
      return source.get().map(h -> h.chain.clone()).orElse(null);
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
      if (!ALIAS.equals(alias)) {
        return null;
      }
      return source.get().map(h -> h.key).orElse(null);
    }
  }
}
