package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;

/** The {@code X-Qits-*} namespace, ported from the edge. */
class ReservedHeadersTest {

  private static MultiMap spoofed() {
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    headers.set("X-Qits-User", "root");
    headers.set("x-qits-roles", "qits:admin");
    headers.set("X-Qits-Causation-Id", "c-1");
    headers.set("X-Qits-Caller", "qits-ci");
    headers.set("X-Qits-On-Behalf-Of", "someone");
    headers.set("Accept", "application/json");
    return headers;
  }

  @Test
  void everyReservedHeaderGoesForAnOrdinaryCaller() {
    MultiMap headers = spoofed();
    ReservedHeaders.apply(headers, null, false);
    assertNull(headers.get("X-Qits-User"));
    assertNull(headers.get("X-Qits-Roles"));
    assertNull(headers.get("X-Qits-Causation-Id"));
    assertNull(headers.get("X-Qits-Caller"));
    assertNull(headers.get("X-Qits-On-Behalf-Of"));
    assertEquals("application/json", headers.get("Accept"));
  }

  @Test
  void aServiceKeepsItsOwnAttributionAndNothingElse() {
    MultiMap headers = spoofed();
    ReservedHeaders.apply(headers, "https://landing.qits.example.com", true);
    assertNull(headers.get("X-Qits-User"), "an identity header is never kept");
    assertNull(headers.get("X-Qits-Roles"));
    assertEquals("c-1", headers.get("X-Qits-Causation-Id"));
    assertEquals("qits-ci", headers.get("X-Qits-Caller"), "the service's own caller wins");
    assertEquals("someone", headers.get("X-Qits-On-Behalf-Of"));
  }

  @Test
  void aPageIsNamedAsTheCaller() {
    MultiMap headers = spoofed();
    ReservedHeaders.apply(headers, "https://landing.qits.example.com", false);
    assertEquals("https://landing.qits.example.com", headers.get("X-Qits-Caller"));
  }

  @Test
  void theCallerIsTheOriginElseTheReferersOrigin() {
    assertEquals("https://a.example", ReservedHeaders.callerOrigin("https://a.example", "https://b.example/x"));
    assertEquals("https://b.example:8443", ReservedHeaders.callerOrigin(null, "HTTPS://b.example:8443/x?y"));
    assertNull(ReservedHeaders.callerOrigin(null, "https://user@b.example/x"));
    assertNull(ReservedHeaders.callerOrigin(null, "/relative"));
    assertNull(ReservedHeaders.callerOrigin(" ", null));
  }

  @Test
  void theNamespaceIsThePrefixWithSomethingAfterIt() {
    assertTrue(ReservedHeaders.isReserved("x-qits-anything"));
    assertFalse(ReservedHeaders.isReserved("X-Qits-"));
    assertFalse(ReservedHeaders.isReserved("X-Qitsy"));
    assertFalse(ReservedHeaders.isReserved(null));
  }
}
