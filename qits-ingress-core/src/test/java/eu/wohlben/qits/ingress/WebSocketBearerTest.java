package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.MultiMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The subprotocol rules, ported from the edge. */
class WebSocketBearerTest {

  private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln-_";

  private static MultiMap offering(String... lines) {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    for (String line : lines) {
      headers.add("sec-websocket-protocol", line);
    }
    return headers;
  }

  @Test
  void theOfferIsReadAcrossLinesAndCommasInOrder() {
    assertEquals(
        List.of("a", "qits.bearer", JWT, "b"),
        WebSocketBearer.offered(offering("a, qits.bearer", " " + JWT + " ,b,")));
    assertEquals(List.of(), WebSocketBearer.offered(MultiMap.caseInsensitiveMultiMap()));
  }

  @Test
  void theTokenAfterTheMarkerMovesIntoAuthorizationAndTheMarkerStays() {
    MultiMap headers = offering("tty, qits.bearer, " + JWT + ", chat");
    headers.set("Authorization", "Basic c29tZTpvbmU=");

    assertTrue(WebSocketBearer.moveToAuthorization(headers));

    assertEquals("Bearer " + JWT, headers.get("Authorization"));
    assertEquals("tty, qits.bearer, chat", headers.get("Sec-WebSocket-Protocol"));
    assertTrue(WebSocketBearer.offersBearer(headers), "the endpoint selects the marker");
  }

  @Test
  void aMarkerWithNothingAfterItMovesNothing() {
    for (MultiMap headers :
        List.of(offering("qits.bearer"), offering("tty, qits.bearer"), offering("qits.bearer, qits.bearer"))) {
      String before = headers.get("Sec-WebSocket-Protocol");
      assertFalse(WebSocketBearer.moveToAuthorization(headers), before);
      assertNull(headers.get("Authorization"));
      assertEquals(before, headers.get("Sec-WebSocket-Protocol"));
    }
  }
}
