package eu.wohlben.qits.publicclaim;

import java.net.InetAddress;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The local sockets that carry a public request to this service's own HTTP port (qits-3523). The
 * service's route ({@link PublicRequestRoute}) tells a public request by the socket it arrived
 * on, never by a header: a header could be sent by anyone, the socket's address is held by this
 * process alone while it is open.
 */
final class PublicSockets implements PublicExchange.Sockets {

  static final PublicSockets INSTANCE = new PublicSockets();

  private final Set<String> open = ConcurrentHashMap.newKeySet();

  @Override
  public void opened(Socket local) {
    open.add(key(local.getLocalAddress(), local.getLocalPort()));
  }

  @Override
  public void closed(Socket local) {
    open.remove(key(local.getLocalAddress(), local.getLocalPort()));
  }

  /** Whether a request from host:port came over a public request's socket. */
  boolean isPublic(String host, int port) {
    if (host == null) {
      return false;
    }
    try {
      return open.contains(key(InetAddress.getByName(host), port));
    } catch (java.net.UnknownHostException e) {
      return false;
    }
  }

  private static String key(InetAddress address, int port) {
    return address.getHostAddress() + "|" + port;
  }
}
