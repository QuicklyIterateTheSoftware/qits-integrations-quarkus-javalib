package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayInputStream;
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
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link WorkloadKeeper} with a clock of the test's own and {@link TestCa} as the door (qits-2758):
 * renewal timing and jitter, the backoff, a held certificate kept through an outage until its
 * notAfter, a new key per renewal, the log lines, and a real mutual-TLS handshake that presents the
 * certificate held now.
 */
class WorkloadKeeperTest {

  static final Instant T0 = Instant.parse("2026-11-27T12:00:00Z");

  /** A clock the test moves. */
  static final class MovingClock extends Clock {
    volatile Instant now = T0;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** The door as the keeper sees it: signs with the CA, or fails while {@link #down} is set. */
  final class Door implements WorkloadKeeper.Issuer {
    final List<KeyPair> keys = new ArrayList<>();
    volatile String down;

    @Override
    public WorkloadKeeper.Held issue(KeyPair pair) throws WorkloadKeeper.Refused {
      keys.add(pair);
      if (down != null) {
        throw new WorkloadKeeper.Refused(down);
      }
      try {
        X509Certificate certificate =
            ca.sign(WorkloadCsr.pem(pair), "qits-edge", clock.now.minus(Duration.ofMinutes(5)), Duration.ofHours(24).plus(Duration.ofMinutes(5)));
        return WorkloadClient.held(pair, ca.answer(certificate, "qits-edge"));
      } catch (WorkloadKeeper.Refused e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }

  final TestCa ca;
  final MovingClock clock = new MovingClock();
  final Door door = new Door();
  double random = 0.5;
  final WorkloadKeeper keeper;
  HttpsServer server;

  WorkloadKeeperTest() throws Exception {
    ca = new TestCa();
    keeper =
        new WorkloadKeeper(
            door, clock, () -> random, Duration.ofSeconds(30), Duration.ofMinutes(10), "the door");
  }

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void anIssueIsHeldAndRenewedAtTwoThirdsOfItsLife() {
    assertEquals(Optional.empty(), keeper.current());
    Duration next = keeper.attempt();
    WorkloadKeeper.Held held = keeper.current().orElseThrow();
    assertEquals("application:qits-edge", held.principal);
    assertEquals(T0.plus(Duration.ofHours(24)), held.notAfter);
    assertEquals(Duration.ofHours(16), next, "2/3 of 24 h, with the jitter at its middle");
    assertEquals(2, held.chain.length, "the certificate, then the anchor");
  }

  @Test
  void theJitterIsTenPercentEitherWay() {
    keeper.attempt();
    WorkloadKeeper.Held held = keeper.current().orElseThrow();
    random = 0.0;
    assertEquals(Duration.ofMinutes(16 * 60 * 9 / 10), keeper.renewal(held));
    random = 0.999999;
    Duration late = keeper.renewal(held);
    assertTrue(late.compareTo(Duration.ofMinutes(16 * 60 * 11 / 10)) <= 0, late.toString());
    assertTrue(late.compareTo(Duration.ofMinutes(16 * 60 * 11 / 10 - 1)) > 0, late.toString());
  }

  @Test
  void everyRenewalMakesANewKey() {
    keeper.attempt();
    WorkloadKeeper.Held first = keeper.current().orElseThrow();
    clock.now = T0.plus(Duration.ofHours(16));
    keeper.attempt();
    WorkloadKeeper.Held second = keeper.current().orElseThrow();
    assertNotEquals(first.serial, second.serial);
    assertFalse(
        java.util.Arrays.equals(first.key.getEncoded(), second.key.getEncoded()), "a new key");
    assertEquals(2, door.keys.size());
    assertNotEquals(door.keys.get(0).getPublic(), door.keys.get(1).getPublic());
  }

  @Test
  void theBackoffDoublesFromThirtySecondsToTenMinutes() {
    door.down = "HTTP 503";
    List<Duration> pauses = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      pauses.add(keeper.attempt());
    }
    assertEquals(
        List.of(
            Duration.ofSeconds(30),
            Duration.ofSeconds(60),
            Duration.ofSeconds(120),
            Duration.ofSeconds(240),
            Duration.ofSeconds(480),
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            Duration.ofMinutes(10)),
        pauses);
    door.down = null;
    assertEquals(Duration.ofHours(16), keeper.attempt(), "a success resets it");
    door.down = "HTTP 503";
    assertEquals(Duration.ofSeconds(30), keeper.attempt());
  }

  @Test
  void anOutageKeepsTheCertificateUntilItsNotAfter() {
    keeper.attempt();
    WorkloadKeeper.Held held = keeper.current().orElseThrow();
    door.down = "java.net.ConnectException";
    clock.now = T0.plus(Duration.ofHours(16));
    keeper.attempt();
    assertSame(held, keeper.current().orElseThrow(), "still held after a failed renewal");
    clock.now = T0.plus(Duration.ofHours(24)).minusSeconds(1);
    keeper.attempt();
    assertSame(held, keeper.current().orElseThrow());
    clock.now = T0.plus(Duration.ofHours(24));
    assertEquals(Optional.empty(), keeper.current(), "dropped at its notAfter");
    assertNull(keeper.keyManager().chooseClientAlias(new String[] {"EC"}, null, null));
  }

  @Test
  void oneInfoPerIssueAndOneWarnPerFailureStreakAndNeverTheKey() throws Exception {
    try (LogCapture log = new LogCapture(WorkloadKeeper.class)) {
      keeper.attempt();
      door.down = "HTTP 403: a person's token";
      keeper.attempt();
      keeper.attempt();
      keeper.attempt();
      door.down = null;
      keeper.attempt();

      assertEquals(1, log.warns().size(), log.warns().toString());
      String warn = log.warns().get(0);
      assertTrue(warn.contains("HTTP 403: a person's token"), warn);
      assertTrue(warn.contains("Keeping the one held until"), warn);
      List<String> infos = log.infos();
      assertEquals(3, infos.size(), infos.toString());
      assertTrue(infos.get(0).startsWith("Workload certificate issued for application:qits-edge"), infos.get(0));
      assertTrue(infos.get(1).contains("issued again"), infos.get(1));

      List<String> secrets = new ArrayList<>();
      for (KeyPair pair : door.keys) {
        secrets.add(Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
      }
      for (var record : log.records) {
        String line = String.valueOf(record.getMessage()) + " " + java.util.Arrays.toString(record.getParameters());
        assertFalse(line.contains("PRIVATE KEY"), line);
        assertFalse(line.contains("CERTIFICATE REQUEST"), line);
        for (String secret : secrets) {
          assertFalse(line.contains(secret), "a log line carries a key: " + line);
        }
      }
      assertFalse(keeper.current().orElseThrow().toString().contains("private"));
    }
  }

  @Test
  void aKeyThatIsNotOursIsRefused() throws Exception {
    KeyPair ours = TestCa.ec();
    X509Certificate other =
        ca.sign(WorkloadCsr.pem(TestCa.ec()), "qits-edge", T0, Duration.ofHours(24));
    WorkloadKeeper.Refused refused =
        assertThrows(
            WorkloadKeeper.Refused.class,
            () -> WorkloadClient.held(ours, ca.answer(other, "qits-edge")));
    assertEquals("the certificate is not for the key this request sent", refused.getMessage());
  }

  // --- mutual TLS -------------------------------------------------------------------------------

  @Test
  void theKeyManagerPresentsTheCertificateHeldNowInARealHandshake() throws Exception {
    AtomicReference<X509Certificate> seen = new AtomicReference<>();
    URI url = serveRequiringClientCertificates(seen);
    // The keeper is valid now, not at T0: the server checks the dates against the real clock.
    clock.now = Instant.now();
    PlatformTrust trust = new PlatformTrust(() -> Optional.of(read("ca-a.pem")), Optional::empty);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(
        new KeyManager[] {keeper.keyManager()}, new TrustManager[] {trust.trustManager()}, null);

    assertThrows(IOException.class, () -> get(url, context), "no certificate held: refused");

    keeper.attempt();
    assertEquals(200, get(url, context));
    assertEquals(keeper.current().orElseThrow().chain[0], seen.get());

    keeper.attempt();
    WorkloadKeeper.Held renewed = keeper.current().orElseThrow();
    // The same key manager in a context with no session to resume: a resumed session would carry
    // the identity it was made with (WorkloadCertificate.sslContext bounds that to an hour).
    SSLContext fresh = SSLContext.getInstance("TLS");
    fresh.init(
        new KeyManager[] {keeper.keyManager()}, new TrustManager[] {trust.trustManager()}, null);
    assertEquals(200, get(url, fresh), "the renewed pair on the next full handshake");
    assertEquals(renewed.chain[0], seen.get());
    assertArrayEquals(renewed.chain, keeper.keyManager().getCertificateChain(WorkloadKeeper.ALIAS));
  }

  private static int get(URI url, SSLContext context) throws IOException, InterruptedException {
    try (HttpClient client =
        HttpClient.newBuilder().sslContext(context).connectTimeout(Duration.ofSeconds(5)).build()) {
      return client
          .send(
              HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(5)).build(),
              HttpResponse.BodyHandlers.discarding())
          .statusCode();
    }
  }

  /** server-a (a localhost server of test CA A) that needs a client certificate of {@link #ca}. */
  private URI serveRequiringClientCertificates(AtomicReference<X509Certificate> seen)
      throws Exception {
    KeyStore store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    X509Certificate certificate =
        (X509Certificate)
            CertificateFactory.getInstance("X.509")
                .generateCertificate(
                    new ByteArrayInputStream(read("server-a.pem").getBytes(StandardCharsets.US_ASCII)));
    store.setKeyEntry(
        "server", key(read("server-a.key")), new char[0], new X509Certificate[] {certificate});
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, new char[0]);
    String caPem = ca.pem();
    PlatformTrust clients = new PlatformTrust(() -> Optional.of(caPem), Optional::empty);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keys.getKeyManagers(), new TrustManager[] {clients.anchorsOnly()}, null);
    server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setHttpsConfigurator(
        new HttpsConfigurator(context) {
          @Override
          public void configure(HttpsParameters params) {
            SSLParameters parameters = context.getDefaultSSLParameters();
            parameters.setNeedClientAuth(true);
            params.setSSLParameters(parameters);
          }
        });
    server.createContext(
        "/",
        exchange -> {
          try {
            seen.set(
                (X509Certificate)
                    ((HttpsExchange) exchange).getSSLSession().getPeerCertificates()[0]);
          } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            seen.set(null);
          }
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

  private static String read(String name) {
    try (InputStream in = WorkloadKeeperTest.class.getResourceAsStream("/platform-trust/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
