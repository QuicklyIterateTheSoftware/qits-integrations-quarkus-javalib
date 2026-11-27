package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link PlatformTrust} (qits-2757) against a real TLS server. The fixtures under {@code
 * /platform-trust/} were made with openssl: two test CAs (A, B) and servers for {@code localhost}
 * signed by each, plus one for {@code other.example} signed by A.
 */
class PlatformTrustTest {

  private static final String CA_A = read("ca-a.pem");
  private static final String CA_B = read("ca-b.pem");

  private HttpsServer server;

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void aServerSignedByTheAnchorIsTrusted() throws Exception {
    URI url = serve("server-a");
    PlatformTrust trust = trust(Optional.of(CA_A), Optional.empty());
    assertEquals(200, get(url, trust.sslContext()));
  }

  @Test
  void withoutAnAnchorTheServerIsRefused() throws Exception {
    URI url = serve("server-a");
    PlatformTrust trust = trust(Optional.empty(), Optional.empty());
    assertThrows(SSLHandshakeException.class, () -> get(url, trust.sslContext()));
  }

  @Test
  void theSeedIsUsedUntilTheLiveBundleArrives() throws Exception {
    URI url = serve("server-a");
    AtomicReference<String> live = new AtomicReference<>();
    PlatformTrust trust = new PlatformTrust(() -> Optional.ofNullable(live.get()), () -> Optional.of(CA_A));
    assertEquals(200, get(url, trust.sslContext()), "QITS_TRUST_ANCHORS seeds the trust");
    live.set(CA_B);
    // A new context: the first one would resume its TLS session, which skips the trust check.
    assertThrows(
        SSLHandshakeException.class,
        () -> get(url, trust.sslContext()),
        "the live bundle replaces the seed");
  }

  @Test
  void aRotatedAnchorIsTrustedWithoutARestart() throws Exception {
    URI url = serve("server-b");
    AtomicReference<String> live = new AtomicReference<>(CA_A);
    PlatformTrust trust = new PlatformTrust(() -> Optional.of(live.get()), Optional::empty);
    SSLContext context = trust.sslContext();
    assertThrows(SSLHandshakeException.class, () -> get(url, context));
    live.set(CA_A + CA_B);
    assertEquals(200, get(url, context), "the same context trusts the new bundle");
    assertEquals(2, trust.anchors().size());
  }

  @Test
  void theHostnameIsStillChecked() throws Exception {
    URI url = serve("server-a-other-host");
    PlatformTrust trust = trust(Optional.of(CA_A), Optional.empty());
    assertThrows(SSLHandshakeException.class, () -> get(url, trust.sslContext()));
  }

  @Test
  void aBundleThatDoesNotParseKeepsTheAnchorsHeld() throws Exception {
    AtomicReference<String> seed = new AtomicReference<>(CA_A);
    PlatformTrust trust = new PlatformTrust(Optional::empty, () -> Optional.of(seed.get()));
    assertEquals(1, trust.anchors().size());
    seed.set("-----BEGIN CERTIFICATE-----\nnot base64\n-----END CERTIFICATE-----\n");
    assertEquals(1, trust.anchors().size());
    assertEquals(List.of(), trust(Optional.empty(), Optional.of("garbage")).anchors());
  }

  @Test
  void publicCertificatesAreStillTrusted() throws Exception {
    X509TrustManager jdk = jdkDefault();
    X509Certificate root =
        Arrays.stream(jdk.getAcceptedIssuers())
            .filter(c -> "RSA".equals(c.getPublicKey().getAlgorithm()))
            .findFirst()
            .orElseThrow();
    PlatformTrust trust = trust(Optional.of(CA_A), Optional.empty());
    trust.trustManager().checkServerTrusted(new X509Certificate[] {root}, "RSA");
    List<X509Certificate> issuers = Arrays.asList(trust.trustManager().getAcceptedIssuers());
    assertTrue(issuers.containsAll(Arrays.asList(jdk.getAcceptedIssuers())));
    assertTrue(issuers.containsAll(trust.anchors()));
  }

  @Test
  void anchorsOnlyRefusesPublicCertificates() throws Exception {
    X509Certificate root =
        Arrays.stream(jdkDefault().getAcceptedIssuers())
            .filter(c -> "RSA".equals(c.getPublicKey().getAlgorithm()))
            .findFirst()
            .orElseThrow();
    PlatformTrust trust = trust(Optional.of(CA_A), Optional.empty());
    assertThrows(
        CertificateException.class,
        () -> trust.anchorsOnly().checkClientTrusted(new X509Certificate[] {root}, "RSA"));
    assertEquals(trust.anchors(), Arrays.asList(trust.anchorsOnly().getAcceptedIssuers()));
  }

  @Test
  void theJvmDefaultTrustIsLeftUnchanged() throws Exception {
    SSLContext before = SSLContext.getDefault();
    URI url = serve("server-a");
    PlatformTrust trust = trust(Optional.of(CA_A), Optional.empty());
    assertEquals(200, get(url, trust.sslContext()));
    assertSame(before, SSLContext.getDefault());
    assertNull(System.getProperty("javax.net.ssl.trustStore"));
    assertThrows(SSLHandshakeException.class, () -> get(url, SSLContext.getDefault()));
  }

  @Test
  void vertxOptionsWrapTheSameTrust() {
    PlatformTrust trust = trust(Optional.of(CA_A), Optional.empty());
    assertTrue(trust.trustOptions() != null);
  }

  // --- helpers ----------------------------------------------------------------------------------

  private static PlatformTrust trust(Optional<String> live, Optional<String> seed) {
    return new PlatformTrust(() -> live, () -> seed);
  }

  private static int get(URI url, SSLContext context) throws IOException, InterruptedException {
    // A fresh client per call, so no pooled connection hides a new handshake.
    try (HttpClient client =
        HttpClient.newBuilder().sslContext(context).connectTimeout(Duration.ofSeconds(5)).build()) {
      return client
          .send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding())
          .statusCode();
    }
  }

  private URI serve(String name) throws Exception {
    KeyStore store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    X509Certificate certificate =
        (X509Certificate)
            CertificateFactory.getInstance("X.509")
                .generateCertificate(
                    new java.io.ByteArrayInputStream(read(name + ".pem").getBytes(StandardCharsets.US_ASCII)));
    store.setKeyEntry("server", key(read(name + ".key")), new char[0], new X509Certificate[] {certificate});
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, new char[0]);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keys.getKeyManagers(), null, null);
    server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(context));
    server.createContext(
        "/",
        exchange -> {
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    return URI.create("https://localhost:" + server.getAddress().getPort() + "/");
  }

  private static PrivateKey key(String pem) throws Exception {
    String body =
        pem.replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replaceAll("\\s", "");
    return KeyFactory.getInstance("EC")
        .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
  }

  private static X509TrustManager jdkDefault() throws Exception {
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init((KeyStore) null);
    return (X509TrustManager) factory.getTrustManagers()[0];
  }

  private static String read(String name) {
    try (InputStream in = PlatformTrustTest.class.getResourceAsStream("/platform-trust/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
