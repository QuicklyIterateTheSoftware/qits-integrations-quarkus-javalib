package eu.wohlben.qits.trust;

import io.vertx.core.net.TrustOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.jboss.logging.Logger;

/**
 * <b>Trust in the platform CA, in process</b> (epic qits-2626, qits-2757). A Quarkus native binary
 * embeds the JDK's {@code cacerts} at build time and ignores {@code /etc/ssl}, so the anchors
 * {@code qits-trust-init} writes into a container's stores never reach it. This bean gives such a
 * service a trust manager that accepts what the JDK default accepts, or a chain to any anchor in the
 * platform bundle.
 *
 * <pre>{@code
 * @Inject PlatformTrust trust;
 *
 * HttpClient.newBuilder().sslContext(trust.sslContext())...      // JDK / QitsHttpClients
 * new HttpClientOptions().setSsl(true).setTrustOptions(trust.trustOptions())   // Vert.x
 * }</pre>
 *
 * <ul>
 *   <li><b>The anchors</b> are {@link TrustAnchors}' live bundle once it holds one, and until then
 *       {@code QITS_TRUST_ANCHORS}, which every creator puts in the container's environment. A
 *       rotated bundle is used on the next full handshake, with no restart. (A resumed TLS session
 *       is not checked again, as with any JSSE trust manager.)
 *   <li><b>The JDK default is left alone.</b> This never calls {@code SSLContext.setDefault} and
 *       never sets {@code javax.net.ssl.trustStore}: a service hands this context only to the
 *       clients that dial platform-CA endpoints.
 *   <li><b>Hostnames</b> are still checked. The trust manager is a plain {@link X509TrustManager},
 *       which JSSE wraps with endpoint identification whenever the client asks for it (the JDK
 *       {@code HttpClient} always does, Vert.x with {@code setVerifyHost(true)}).
 *   <li><b>Native-safe</b>: nothing is static. The default trust manager, the certificate factory
 *       and the contexts are built at runtime, on first use.
 * </ul>
 *
 * <p>{@link #anchorsOnly()} is the same live bundle without the public CAs, for a server that
 * accepts client certificates from platform workloads only.
 */
@ApplicationScoped
public class PlatformTrust {

  private static final Logger LOG = Logger.getLogger(PlatformTrust.class);

  private final Supplier<Optional<String>> live;

  private final Supplier<Optional<String>> seed;

  private volatile Held held;

  private volatile X509TrustManager jdk;

  /** The anchors in force, built from one PEM; rebuilt only when the PEM changes. */
  private record Held(String pem, X509TrustManager anchors, List<X509Certificate> certificates) {}

  @Inject
  PlatformTrust(TrustAnchors anchors) {
    this(anchors::pem, () -> Optional.ofNullable(System.getenv(TrustAnchors.ENV)));
  }

  /**
   * @param live the bundle fetched at runtime; empty until a fetch succeeds
   * @param seed the bundle the container was created with ({@code QITS_TRUST_ANCHORS})
   */
  PlatformTrust(Supplier<Optional<String>> live, Supplier<Optional<String>> seed) {
    this.live = live;
    this.seed = seed;
  }

  /** The JDK default trust, or the platform anchors. Hostname checks stay the client's. */
  public X509TrustManager trustManager() {
    return new Merged(true);
  }

  /** The platform anchors alone, live: no public CA is trusted. */
  public X509TrustManager anchorsOnly() {
    return new Merged(false);
  }

  /** A TLS context of {@link #trustManager()} and no key: for a client that proves nothing. */
  public SSLContext sslContext() {
    return context(trustManager());
  }

  /** {@link #trustManager()} for a Vert.x client or server. */
  public TrustOptions trustOptions() {
    return TrustOptions.wrap(trustManager());
  }

  /** The anchors in force right now: the live bundle, else the seed, else none. */
  public List<X509Certificate> anchors() {
    Held current = current();
    return current == null ? List.of() : current.certificates();
  }

  static SSLContext context(TrustManager trust) {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {trust}, null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("a TLS context cannot be built in this JVM", e);
    }
  }

  // --- the anchors in force ---------------------------------------------------------------------

  private Held current() {
    String pem = live.get().filter(p -> !p.isBlank()).orElse(null);
    if (pem == null) {
      pem = seed.get().filter(p -> !p.isBlank()).orElse(null);
    }
    if (pem == null) {
      return null;
    }
    Held known = held;
    if (known != null && known.pem().equals(pem)) {
      return known;
    }
    Held built = build(pem);
    if (built != null) {
      held = built;
      return built;
    }
    // A bundle that does not parse (only the seed can be one: the live one is validated before it
    // is taken) keeps the anchors held before it.
    return known;
  }

  private static Held build(String pem) {
    try {
      Collection<? extends Certificate> parsed =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
      KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
      store.load(null, null);
      List<X509Certificate> certificates = new ArrayList<>();
      for (Certificate certificate : parsed) {
        if (certificate instanceof X509Certificate x509 && x509.getBasicConstraints() >= 0) {
          store.setCertificateEntry("qits-anchor-" + certificates.size(), x509);
          certificates.add(x509);
        }
      }
      if (certificates.isEmpty()) {
        LOG.warn("The platform trust anchors hold no CA certificate; they are not trusted");
        return null;
      }
      return new Held(pem, x509(store), List.copyOf(certificates));
    } catch (GeneralSecurityException | java.io.IOException e) {
      LOG.warnf("The platform trust anchors cannot be read: %s", e.toString());
      return null;
    }
  }

  private X509TrustManager jdk() {
    X509TrustManager current = jdk;
    if (current == null) {
      try {
        current = x509(null);
      } catch (GeneralSecurityException e) {
        throw new IllegalStateException("the JDK default trust cannot be read", e);
      }
      jdk = current;
    }
    return current;
  }

  private static X509TrustManager x509(KeyStore store) throws GeneralSecurityException {
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(store);
    for (TrustManager manager : factory.getTrustManagers()) {
      if (manager instanceof X509TrustManager x509) {
        return x509;
      }
    }
    throw new GeneralSecurityException("no X509TrustManager in " + Arrays.toString(factory.getTrustManagers()));
  }

  /** One check: the JDK default first (when public trust is wanted), then the anchors in force. */
  private final class Merged implements X509TrustManager {

    private final boolean withPublic;

    Merged(boolean withPublic) {
      this.withPublic = withPublic;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      check(chain, authType, true);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      check(chain, authType, false);
    }

    private void check(X509Certificate[] chain, String authType, boolean server)
        throws CertificateException {
      CertificateException refused = null;
      if (withPublic) {
        try {
          if (server) {
            jdk().checkServerTrusted(chain, authType);
          } else {
            jdk().checkClientTrusted(chain, authType);
          }
          return;
        } catch (CertificateException e) {
          refused = e;
        }
      }
      Held anchors = current();
      if (anchors == null) {
        throw refused != null
            ? refused
            : new CertificateException("no platform trust anchor is held");
      }
      try {
        if (server) {
          anchors.anchors().checkServerTrusted(chain, authType);
        } else {
          anchors.anchors().checkClientTrusted(chain, authType);
        }
      } catch (CertificateException e) {
        if (refused != null) {
          e.addSuppressed(refused);
        }
        throw e;
      }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      List<X509Certificate> issuers = new ArrayList<>();
      if (withPublic) {
        issuers.addAll(Arrays.asList(jdk().getAcceptedIssuers()));
      }
      issuers.addAll(anchors());
      return issuers.toArray(new X509Certificate[0]);
    }
  }
}
