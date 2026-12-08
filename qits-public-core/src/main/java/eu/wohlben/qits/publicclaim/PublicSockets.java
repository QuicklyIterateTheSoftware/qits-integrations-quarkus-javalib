package eu.wohlben.qits.publicclaim;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;

/**
 * The address public requests come from inside the service (qits-3523). The claim client sends
 * every public request from {@value #SOURCE}, a loopback address of its own; {@link
 * PublicRequestRoute} marks every request from that address as public, for as long as the
 * connection lives, so the mark cannot be lost to a race with the client's own bookkeeping. It
 * fails closed: anything else on this host that connects from {@value #SOURCE} is treated as
 * public too, never the other way round. The address says nothing beyond that; never trust it for
 * anything else.
 */
final class PublicSockets implements PublicExchange.Sockets {

  /** The source of every public request. Linux routes all of 127.0.0.0/8 to loopback. */
  static final String SOURCE = "127.0.0.2";

  static final PublicSockets INSTANCE = new PublicSockets();

  private static final InetAddress SOURCE_ADDRESS;

  static {
    try {
      SOURCE_ADDRESS = InetAddress.getByAddress(new byte[] {127, 0, 0, 2});
    } catch (UnknownHostException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @Override
  public void bind(Socket local) throws IOException {
    local.bind(new InetSocketAddress(SOURCE_ADDRESS, 0));
  }

  /** Whether a request from this remote host came from the claim client. */
  static boolean isPublic(String host) {
    if (SOURCE.equals(host)) {
      return true;
    }
    // A dual-stack listener (Netty's epoll transport among them) may report the source as an
    // IPv4-mapped IPv6 address, ::ffff:127.0.0.2. Only a literal is parsed: no name is resolved.
    if (host == null || host.indexOf(':') < 0 || !host.matches("[0-9A-Fa-f:.]+")) {
      return false;
    }
    try {
      return SOURCE_ADDRESS.equals(InetAddress.getByName(host));
    } catch (UnknownHostException e) {
      return false;
    }
  }

  /** Whether the client can reach a target from {@value #SOURCE}: an IPv4 loopback literal. */
  static boolean reachable(String targetHost) {
    return targetHost != null && targetHost.matches("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");
  }
}
