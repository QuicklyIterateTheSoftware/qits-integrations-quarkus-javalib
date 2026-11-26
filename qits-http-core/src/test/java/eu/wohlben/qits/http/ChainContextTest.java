package eu.wohlben.qits.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import java.lang.reflect.Proxy;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The scope, the parsing that keeps malformed values from travelling, and the REST-client filter. */
class ChainContextTest {

  private static final String ORIGIN = "4bf92f3577b34da6a3ce929d0e0e4736";

  @Test
  void anOriginIsThirtyTwoLowercaseHexAndNothingElse() {
    assertEquals(ORIGIN, ChainContext.parseOrigin(ORIGIN));
    assertNull(ChainContext.parseOrigin(null));
    assertNull(ChainContext.parseOrigin(ORIGIN.toUpperCase()));
    assertNull(ChainContext.parseOrigin(ORIGIN.substring(1)));
    assertNull(ChainContext.parseOrigin(ORIGIN + "0"));
    assertNull(ChainContext.parseOrigin(" " + ORIGIN));
    assertNull(ChainContext.parseOrigin("0".repeat(32)), "the invalid trace id is no origin");
    assertNull(ChainContext.parseOrigin("g".repeat(32)));
  }

  @Test
  void anOnBehalfOfIsDroppedWhenBlankOverlongOrCarryingControls() {
    assertEquals("tok-agent-1", ChainContext.parseOnBehalfOf("tok-agent-1"));
    assertEquals("x".repeat(255), ChainContext.parseOnBehalfOf("x".repeat(255)));
    assertNull(ChainContext.parseOnBehalfOf(null));
    assertNull(ChainContext.parseOnBehalfOf("   "));
    assertNull(ChainContext.parseOnBehalfOf("x".repeat(256)));
    assertNull(ChainContext.parseOnBehalfOf("alice\r\nX-Evil: 1"));
    assertNull(ChainContext.parseOnBehalfOf("alice\u0000"));
    assertNull(ChainContext.parseOnBehalfOf(" alice "), "dropped, never repaired");
  }

  @Test
  void aChainRefusesMalformedValues() {
    assertThrows(IllegalArgumentException.class, () -> new ChainContext("nope", null));
    assertThrows(IllegalArgumentException.class, () -> new ChainContext(ORIGIN, " "));
  }

  @Test
  void withRestoresWhatWasThereEvenOnFailure() {
    ChainContext outer = new ChainContext(ORIGIN, "outer");
    ChainContext inner = new ChainContext(ORIGIN, "inner");
    assertNull(ChainContext.current());
    ChainContext.with(
        outer,
        () -> {
          assertSame(outer, ChainContext.current());
          assertThrows(
              IllegalStateException.class,
              () ->
                  ChainContext.with(
                      inner,
                      () -> {
                        assertSame(inner, ChainContext.current());
                        throw new IllegalStateException("boom");
                      }));
          assertSame(outer, ChainContext.current());
          ChainContext.with(null, () -> assertNull(ChainContext.current()));
          assertSame(outer, ChainContext.current());
        });
    assertNull(ChainContext.current());
  }

  @Test
  void theScopeIsNotInheritedByAnotherThread() throws Exception {
    ChainContext[] seen = new ChainContext[1];
    ChainContext.with(
        new ChainContext(ORIGIN, "alice"),
        () -> {
          Thread thread = new Thread(() -> seen[0] = ChainContext.current());
          thread.start();
          try {
            thread.join();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
        });
    assertNull(seen[0]);
  }

  @Test
  void outsideAScopeTheCurrentSpanStartsTheChain() {
    assertNull(ChainContext.outgoing(), "no scope, no span: nothing");
    try (SdkTracerProvider provider = SdkTracerProvider.builder().build()) {
      Span span = provider.get("test").spanBuilder("scheduled").startSpan();
      try (Scope ignored = span.makeCurrent()) {
        ChainContext chain = ChainContext.outgoing();
        assertEquals(span.getSpanContext().getTraceId(), chain.originTraceId());
        assertNull(chain.onBehalfOf());

        ChainContext scoped = new ChainContext(ORIGIN, "alice");
        ChainContext.with(scoped, () -> assertSame(scoped, ChainContext.outgoing()));
      } finally {
        span.end();
      }
    }
  }

  @Test
  void theClientFilterStampsTheChainUnlessTheCallerSetIt() {
    MultivaluedMap<String, Object> plain = new MultivaluedHashMap<>();
    ChainContext.with(
        new ChainContext(ORIGIN, "alice"),
        () -> new ChainClientFilter().filter(clientRequest(plain)));
    assertEquals(List.of(ORIGIN), plain.get(ChainContext.ORIGIN_HEADER));
    assertEquals(List.of("alice"), plain.get(ChainContext.ON_BEHALF_OF_HEADER));

    MultivaluedMap<String, Object> nobody = new MultivaluedHashMap<>();
    ChainContext.with(
        new ChainContext(ORIGIN, null),
        () -> new ChainClientFilter().filter(clientRequest(nobody)));
    assertEquals(List.of(ORIGIN), nobody.get(ChainContext.ORIGIN_HEADER));
    assertTrue(!nobody.containsKey(ChainContext.ON_BEHALF_OF_HEADER));

    MultivaluedMap<String, Object> stated = new MultivaluedHashMap<>();
    stated.add(ChainContext.ON_BEHALF_OF_HEADER, "bob");
    ChainContext.with(
        new ChainContext(ORIGIN, "alice"),
        () -> new ChainClientFilter().filter(clientRequest(stated)));
    assertEquals(List.of("bob"), stated.get(ChainContext.ON_BEHALF_OF_HEADER));

    MultivaluedMap<String, Object> outside = new MultivaluedHashMap<>();
    new ChainClientFilter().filter(clientRequest(outside));
    assertTrue(outside.isEmpty(), "no chain and no span stamps nothing");
  }

  private static ClientRequestContext clientRequest(MultivaluedMap<String, Object> headers) {
    return (ClientRequestContext)
        Proxy.newProxyInstance(
            ChainContextTest.class.getClassLoader(),
            new Class<?>[] {ClientRequestContext.class},
            (proxy, method, args) -> {
              if (method.getName().equals("getHeaders")) {
                return headers;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }
}
