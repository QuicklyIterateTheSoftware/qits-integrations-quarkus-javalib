package eu.wohlben.qits.ingress;

import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The WebSocket bearer subprotocol, ported from the edge's {@code EdgeWebSocketBearer}.
 *
 * <p>A browser WebSocket cannot send {@code Authorization}, so a page offers {@code
 * Sec-WebSocket-Protocol: qits.bearer, <token>}. The token moves into {@code Authorization: Bearer
 * <token>} and leaves the offer; the marker stays. The service's endpoint must list {@code
 * qits.bearer} among its subprotocols, so the handshake answers one the browser offered.
 */
final class WebSocketBearer {

  static final String MARKER = "qits.bearer";

  static final String PROTOCOL = "Sec-WebSocket-Protocol";

  private WebSocketBearer() {}

  /** Whether the request asks to become a WebSocket. */
  static boolean isUpgrade(HttpServerRequest request) {
    if (request.method() != HttpMethod.GET) {
      return false;
    }
    String upgrade = request.getHeader(HttpHeaders.UPGRADE);
    String connection = request.getHeader(HttpHeaders.CONNECTION);
    return upgrade != null
        && upgrade.equalsIgnoreCase("websocket")
        && connection != null
        && connection.toLowerCase(Locale.ROOT).contains("upgrade");
  }

  /** Every offered subprotocol, across header lines and commas, in order. */
  static List<String> offered(MultiMap headers) {
    List<String> offered = new ArrayList<>();
    for (String value : headers.getAll(PROTOCOL)) {
      for (String entry : value.split(",")) {
        String name = entry.strip();
        if (!name.isEmpty()) {
          offered.add(name);
        }
      }
    }
    return offered;
  }

  static boolean offersBearer(MultiMap headers) {
    return offered(headers).contains(MARKER);
  }

  /**
   * Move the token after the marker into {@code Authorization}.
   *
   * @return false when there is no token after the marker; nothing is changed then
   */
  static boolean moveToAuthorization(MultiMap headers) {
    List<String> offered = offered(headers);
    int marker = offered.indexOf(MARKER);
    if (marker < 0 || marker + 1 >= offered.size()) {
      return false;
    }
    String token = offered.get(marker + 1);
    if (token.equals(MARKER)) {
      return false;
    }
    List<String> rest = new ArrayList<>(offered);
    rest.remove(marker + 1);
    headers.set(PROTOCOL, String.join(", ", rest));
    headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    return true;
  }
}
