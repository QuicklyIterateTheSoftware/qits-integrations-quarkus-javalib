package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ingress.tls.WildcardListener;
import eu.wohlben.qits.ingress.tls.WildcardTls;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.http.HttpServerOptions;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * The separate wildcard listener shares nothing of the service's own TLS port: not its client
 * certificate demand, trust store, cipher suites or protocols, and not the PROXY protocol, which
 * would let any direct caller claim another address.
 */
@QuarkusTest
@TestProfile(SeparateListenerIsolationProfile.class)
class SeparateListenerIsolationTest {

  @Inject WildcardListener listener;

  @Inject TlsConfigurationRegistry registry;

  @TestHTTPResource(value = "/", tls = true)
  URL own;

  @Test
  void theOptionsCarryTheWildcardConfigurationAlone() {
    HttpServerOptions options = listener.startedWith();
    assertEquals(ClientAuth.NONE, options.getClientAuth());
    assertNull(options.getTrustOptions());
    var wildcard = registry.get(WildcardTls.NAME).orElseThrow().getSSLOptions();
    assertEquals(wildcard.getEnabledCipherSuites(), options.getEnabledCipherSuites());
    assertEquals(
        wildcard.getEnabledSecureTransportProtocols(), options.getEnabledSecureTransportProtocols());
    assertFalse(
        options.getEnabledCipherSuites().size() == 1
            && options.getEnabledCipherSuites().contains(SeparateListenerIsolationProfile.OWN_SUITE));
  }

  @Test
  void theProxyProtocolIsOffAlthoughThePropertyIsOn() throws Exception {
    assertEquals(
        true,
        ConfigProvider.getConfig().getValue("quarkus.http.proxy.use-proxy-protocol", Boolean.class));
    assertFalse(listener.startedWith().isUseProxyProtocol());
    // A plain TLS handshake, no PROXY header first: accepted, and the request answered.
    assertTrue(ping(listener.port(), null).startsWith("HTTP/1.1 200"));
  }

  @Test
  void noClientCertificateIsAskedAndOtherSuitesAreOffered() throws Exception {
    // A suite the own port refuses, and no client certificate. (The protocols are the wildcard
    // configuration's own: TLS 1.3 only, Quarkus' default.)
    String other = "TLS_AES_256_GCM_SHA384";
    assertTrue(ping(listener.port(), other).startsWith("HTTP/1.1 200"));
    // The own port is as strict as configured: the same client gets nowhere there.
    assertThrows(IOException.class, () -> ping(own.getPort(), other));
  }

  /** One GET /public/ping over raw TLS, offering only {@code suite} when given; the status line. */
  private String ping(int port, String suite) throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(
        null,
        new TrustManager[] {
          new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String type) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String type) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }
          }
        },
        null);
    try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(own.getHost(), port)) {
      socket.setSoTimeout(10_000);
      if (suite != null) {
        socket.setEnabledCipherSuites(new String[] {suite});
        socket.setEnabledProtocols(
            new String[] {suite.startsWith("TLS_AES") ? "TLSv1.3" : "TLSv1.2"});
      }
      socket.startHandshake();
      socket
          .getOutputStream()
          .write(
              ("GET /public/ping HTTP/1.1\r\nHost: " + TlsProfile.HOST + "\r\nConnection: close\r\n\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      StringBuilder line = new StringBuilder();
      int c;
      while ((c = socket.getInputStream().read()) != -1 && c != '\r') {
        line.append((char) c);
      }
      if (line.length() == 0) {
        throw new IOException("no answer");
      }
      return line.toString();
    }
  }
}
