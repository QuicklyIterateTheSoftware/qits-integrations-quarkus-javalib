package eu.wohlben.qits.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.http.ChainContext;
import java.security.Principal;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Who may state a chain, and what everybody else's chain is. */
class ChainRuleTest {

  static final String OWN = "11111111111111111111111111111111";
  static final String ORIGIN = "4bf92f3577b34da6a3ce929d0e0e4736";

  static Principal service(String sub) {
    return TestTokens.machine(sub, "qits-platform")
        .claim("sub", sub)
        .claim("groups", Set.of("qits:system", "clients/" + sub))
        .build()
        .getPrincipal();
  }

  static Principal person(String sub) {
    return TestTokens.machine(sub, "qits-platform")
        .claim("sub", sub)
        .claim("groups", Set.of("qits:admin"))
        .claim("credential_type", "cli")
        .build()
        .getPrincipal();
  }

  static Principal agent(String sub) {
    return TestTokens.machine(sub, "qits-platform")
        .claim("sub", sub)
        .claim("groups", Set.of("qits:agent", "qits:system"))
        .claim("context_kind", "project-agent")
        .build()
        .getPrincipal();
  }

  @Test
  void aServiceClientsChainIsInherited() {
    ChainContext chain = ChainRule.decide(service("prod-qits-ci"), ORIGIN, "user-uuid", OWN);
    assertEquals(ORIGIN, chain.originTraceId());
    assertEquals("user-uuid", chain.onBehalfOf());
  }

  @Test
  void aServiceClientWithoutTheHeadersStartsItsOwnChainOnBehalfOfNobody() {
    ChainContext chain = ChainRule.decide(service("prod-qits-ci"), null, null, OWN);
    assertEquals(OWN, chain.originTraceId());
    assertNull(chain.onBehalfOf(), "a service's own sub is not somebody the chain acts for");
  }

  @Test
  void aServiceClientsMalformedHeadersAreIgnored() {
    ChainContext chain =
        ChainRule.decide(service("prod-qits-ci"), "not-a-trace", "evil\r\nX: y", OWN);
    assertEquals(OWN, chain.originTraceId());
    assertNull(chain.onBehalfOf());
  }

  @Test
  void aPersonAlwaysSpeaksForThemselves() {
    ChainContext chain = ChainRule.decide(person("alice-uuid"), ORIGIN, "bob-uuid", OWN);
    assertEquals(OWN, chain.originTraceId());
    assertEquals("alice-uuid", chain.onBehalfOf());
  }

  @Test
  void anAgentAlwaysSpeaksForItself() {
    ChainContext chain = ChainRule.decide(agent("tok-project-agent-x"), ORIGIN, "alice", OWN);
    assertEquals(OWN, chain.originTraceId());
    assertEquals("tok-project-agent-x", chain.onBehalfOf());
  }

  @Test
  void onlyAPlainServiceClientCounts() {
    assertTrue(ChainRule.isPlainServiceClient(service("prod-qits-ci")));
    assertFalse(ChainRule.isPlainServiceClient(person("alice")));
    assertFalse(ChainRule.isPlainServiceClient(agent("tok-desk-delivery-1")));
    assertFalse(ChainRule.isPlainServiceClient(service("dyn-abc")), "a commissioned client");
    assertFalse(
        ChainRule.isPlainServiceClient(
            TestTokens.machine("prod-qits-ci", "qits-platform")
                .claim("sub", "prod-qits-ci")
                .claim("groups", Set.of("qits:system"))
                .claim("act", java.util.Map.of("sub", "prod-qits-egress"))
                .build()
                .getPrincipal()),
        "an exchanged token");
    assertFalse(
        ChainRule.isPlainServiceClient(
            TestTokens.machine("prod-qits-ci", "qits-platform")
                .claim("sub", "prod-qits-ci")
                .build()
                .getPrincipal()),
        "no qits:system");
    assertFalse(ChainRule.isPlainServiceClient(TestTokens.user("alice").getPrincipal()));
    assertFalse(ChainRule.isPlainServiceClient(null));
  }

  @Test
  void aNonJwtCallerSpeaksAsItsName() {
    ChainContext chain = ChainRule.decide(TestTokens.user("owner").getPrincipal(), ORIGIN, "alice", OWN);
    assertEquals(OWN, chain.originTraceId());
    assertEquals("owner", chain.onBehalfOf());
  }

  @Test
  void anAnonymousCallerStartsItsOwnChainOnBehalfOfNobody() {
    ChainContext chain = ChainRule.decide(null, ORIGIN, "alice", OWN);
    assertEquals(OWN, chain.originTraceId());
    assertNull(chain.onBehalfOf());
  }

  @Test
  void withoutATraceIdARandomOneStartsTheChain() {
    ChainContext first = ChainRule.decide(null, null, null, null);
    ChainContext second = ChainRule.decide(null, null, null, null);
    assertEquals(first.originTraceId(), ChainContext.parseOrigin(first.originTraceId()));
    assertNotEquals(first.originTraceId(), second.originTraceId());
  }
}
