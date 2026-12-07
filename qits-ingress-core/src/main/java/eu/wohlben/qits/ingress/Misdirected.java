package eu.wohlben.qits.ingress;

import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.jboss.logging.Logger;

/**
 * 421 Misdirected Request for a TLS request whose Host is not one of this service's names, ported
 * from the edge's {@code MisdirectedConnections}.
 *
 * <p>The wildcard certificate covers every service, so an HTTP/2 client may reuse one connection
 * for two names that resolve to the same address (RFC 9113 §9.1.1). A request for another name on
 * this connection is answered 421, which tells the client to retry on a new connection. On HTTP/2
 * the connection then gets a GOAWAY, so pooled clients stop reusing it; open streams finish.
 *
 * <p>Only TLS is checked. The plain port serves the deployer's health check on {@code localhost}
 * and an edge that still hands requests over, neither of which is misdirected. With a separate
 * wildcard listener ({@code qits.ingress.tls.separate-listener}) only that listener is checked: the
 * service's own TLS port answers its own names, such as a wire alias.
 */
final class Misdirected {

  private static final Logger LOG = Logger.getLogger(Misdirected.class);

  static final int STATUS = 421;

  /** How long a GOAWAY'd connection may keep serving its open streams. */
  static final long DRAIN_MINUTES = 10;

  /** Connections already shutting down. Weak, so a closed connection is not held here. */
  private final Set<HttpConnection> shuttingDown =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  private final List<String> hosts;

  /** Which requests are checked: every TLS request, or those on the separate wildcard listener. */
  private final Predicate<HttpServerRequest> checked;

  Misdirected(List<String> hosts) {
    this(hosts, HttpServerRequest::isSSL);
  }

  Misdirected(List<String> hosts, Predicate<HttpServerRequest> checked) {
    this.hosts = hosts.stream().map(host -> host.strip().toLowerCase(Locale.ROOT)).toList();
    this.checked = checked;
  }

  boolean enabled() {
    return !hosts.isEmpty();
  }

  /** Whether this request must be answered 421. */
  boolean misdirected(HttpServerRequest request) {
    if (hosts.isEmpty() || !checked.test(request)) {
      return false;
    }
    return !ownName(hostOf(request), hosts);
  }

  /** The requested host, lower case, without a port. */
  static String hostOf(HttpServerRequest request) {
    String host =
        request.authority() != null
            ? request.authority().host()
            : request.getHeader(HttpHeaders.HOST);
    if (host == null) {
      return null;
    }
    String authority = Sessions.authority(host);
    return authority == null ? null : Sessions.bare(authority);
  }

  static boolean ownName(String host, List<String> hosts) {
    return host != null && hosts.contains(host.toLowerCase(Locale.ROOT));
  }

  /** Answer 421, and GOAWAY an HTTP/2 connection once. */
  void answer(HttpServerRequest request) {
    request
        .response()
        .setStatusCode(STATUS)
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end("This connection does not serve that name. Retry on a new connection.\n");
    HttpConnection connection = request.connection();
    if (request.version() == HttpVersion.HTTP_2
        && connection != null
        && shuttingDown.add(connection)) {
      connection.shutdown(DRAIN_MINUTES, TimeUnit.MINUTES);
      LOG.infof("answered 421 for %s and sent GOAWAY", clean(hostOf(request)));
    } else {
      LOG.debugf("answered 421 for %s", clean(hostOf(request)));
    }
  }

  /** A caller-supplied value fit for a log line. */
  static String clean(String value) {
    if (value == null) {
      return "-";
    }
    StringBuilder out = new StringBuilder(Math.min(value.length(), 200));
    for (int i = 0; i < value.length() && out.length() < 200; i++) {
      char c = value.charAt(i);
      out.append(c < 0x20 || c > 0x7e || c == '"' || c == '\\' ? '?' : c);
    }
    return out.toString();
  }
}
