package eu.wohlben.qits.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.security.identity.SecurityIdentity;
import jakarta.json.Json;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;

/** Reading a machine token off an identity: what is there, what is not, and what that means. */
class MachineIdentityTest {

  /** The one audience every token on the platform carries. */
  private static final String PLATFORM = "qits-platform";

  // Service ids carry their environment, so they are spelled here rather than in QitsClaims. They
  // name clients, never audiences: the platform mints one audience, not one per service.
  private static final String CI = "prod-qits-ci";
  private static final String ARTIFACTS = "prod-qits-artifacts";
  private static final String WORKSPACES = "prod-qits-workspaces";

  @Test
  void aJwtPrincipalIsAMachineAndAnythingElseIsNot() {
    assertTrue(MachineIdentity.isMachine(TestTokens.machine(CI).build()));
    assertFalse(MachineIdentity.isMachine(TestTokens.user("alice")));
    assertFalse(MachineIdentity.isMachine(TestTokens.anonymous()));
    assertFalse(MachineIdentity.isMachine(null));
  }

  @Test
  void hasAudienceAcceptsThePlatformAudience() {
    // The one-argument overload reads qits.auth.machine.platform-audience off config; this
    // module's shipped default is "qits-platform", the one audience every token carries.
    SecurityIdentity identity = TestTokens.machine(CI, PLATFORM).build();

    assertTrue(MachineIdentity.hasAudience(identity));
  }

  @Test
  void anyOtherAudienceAloneIsRefused() {
    // A token addressed only to a service's own (retired) id does not carry the platform
    // audience, so the check refuses it just as it refuses no audience at all.
    assertFalse(MachineIdentity.hasAudience(TestTokens.machine(CI, WORKSPACES).build()));
    assertFalse(MachineIdentity.hasAudience(TestTokens.machine(CI, ARTIFACTS).build()));
    assertFalse(MachineIdentity.hasAudience(TestTokens.machine(CI).build()));
    assertFalse(MachineIdentity.hasAudience(TestTokens.user("alice")));
  }

  @Test
  void theTwoArgumentOverloadTakesAnInjectedPlatformAudience() {
    SecurityIdentity identity = TestTokens.machine(CI, PLATFORM).build();

    assertTrue(MachineIdentity.hasAudience(identity, PLATFORM));
    assertFalse(MachineIdentity.hasAudience(identity, "qits-other"));
  }

  @Test
  void aBlankOrNullPlatformAudienceNamesNothingATokenCouldCarry() {
    SecurityIdentity identity = TestTokens.machine(CI, PLATFORM).build();

    assertFalse(MachineIdentity.hasAudience(identity, ""));
    assertFalse(MachineIdentity.hasAudience(identity, null));
  }

  @Test
  void aGrantedClaimReadsBackAndAnUngrantedOneIsEmpty() {
    SecurityIdentity identity =
        TestTokens.machine(CI, CI).claim(QitsClaims.PROJECT, "qits").build();

    assertEquals(Optional.of("qits"), MachineIdentity.claim(identity, QitsClaims.PROJECT));
    assertEquals(Optional.empty(), MachineIdentity.claim(identity, QitsClaims.WORKSPACE));
    assertEquals(Optional.empty(), MachineIdentity.claim(TestTokens.user("alice"), QitsClaims.PROJECT));
  }

  @Test
  void anAbsentClaimIsAMismatchNotAWildcard() {
    SecurityIdentity noClaims = TestTokens.machine(CI, CI).build();

    assertFalse(MachineIdentity.claimMatches(noClaims, QitsClaims.PROJECT, "qits"));
  }

  @Test
  void aClaimMatchIsExact() {
    SecurityIdentity identity =
        TestTokens.machine(CI, CI).claim(QitsClaims.PROJECT, "qits").build();

    assertTrue(MachineIdentity.claimMatches(identity, QitsClaims.PROJECT, "qits"));
    assertFalse(MachineIdentity.claimMatches(identity, QitsClaims.PROJECT, "qits-other"));
    assertFalse(MachineIdentity.claimMatches(identity, QitsClaims.PROJECT, null));
  }

  @Test
  void aWildcardClaimCoversEveryValue() {
    SecurityIdentity everyProject =
        TestTokens.machine(ARTIFACTS, PLATFORM)
            .claim(QitsClaims.PROJECT, QitsClaims.ANY)
            .build();

    assertTrue(MachineIdentity.claimMatches(everyProject, QitsClaims.PROJECT, "qits"));
    assertTrue(MachineIdentity.claimMatches(everyProject, QitsClaims.PROJECT, "anything-else"));
    assertTrue(MachineIdentity.matchesProject(everyProject, "qits"));
    // The wildcard is on the claim it was granted for, not on the others.
    assertFalse(MachineIdentity.claimMatches(everyProject, QitsClaims.WORKSPACE, "ws-1"));
  }

  @Test
  void askingAboutAStarIsAnOrdinaryQuestion() {
    // The caller names its target; a token for one project does not cover "every project" just
    // because the target spells the wildcard.
    SecurityIdentity oneProject =
        TestTokens.machine(CI, CI).claim(QitsClaims.PROJECT, "qits").build();

    assertFalse(MachineIdentity.claimMatches(oneProject, QitsClaims.PROJECT, QitsClaims.ANY));
  }

  @Test
  void theShorthandsWantBothThePlatformAudienceAndTheClaim() {
    SecurityIdentity identity =
        TestTokens.machine(WORKSPACES, PLATFORM)
            .claim(QitsClaims.WORKSPACE, "ws-1")
            .claim(QitsClaims.BRANCH, "feature/x")
            .build();

    assertTrue(MachineIdentity.matchesWorkspace(identity, "ws-1"));
    assertTrue(MachineIdentity.matchesBranch(identity, "feature/x"));
    // Right claim, but no platform audience: a token addressed only to the service's own
    // (retired) id says nothing.
    SecurityIdentity noPlatformAudience =
        TestTokens.machine(WORKSPACES, WORKSPACES).claim(QitsClaims.WORKSPACE, "ws-1").build();
    assertFalse(MachineIdentity.matchesWorkspace(noPlatformAudience, "ws-1"));
    assertFalse(MachineIdentity.matchesProject(identity, "ws-1"));
  }

  @Test
  void anExchangedTokenNamesItsActor() {
    // quarkus-oidc and smallrye-jwt hand a nested claim back as JSON-P; a plain map is read too.
    JsonWebToken jsonP =
        jwt(
            TestTokens.machine(CI, PLATFORM)
                .claim(
                    QitsClaims.ACT,
                    Json.createObjectBuilder().add("sub", "prod-qits-egress").build())
                .build());
    JsonWebToken map =
        jwt(
            TestTokens.machine(CI, PLATFORM)
                .claim(QitsClaims.ACT, Map.of("sub", "prod-qits-egress"))
                .build());

    assertEquals(Optional.of("prod-qits-egress"), MachineIdentity.actor(jsonP));
    assertEquals(Optional.of("prod-qits-egress"), MachineIdentity.actor(map));
  }

  @Test
  void aTokenWithoutActHasNoActor() {
    JsonWebToken noAct = jwt(TestTokens.machine(CI, PLATFORM).build());

    assertEquals(Optional.empty(), MachineIdentity.actor(noAct));
    assertEquals(Optional.empty(), MachineIdentity.actor(null));
  }

  @Test
  void aMalformedActNamesNobody() {
    Object[] malformed = {
      "prod-qits-egress",
      Json.createValue("prod-qits-egress"),
      Map.of(),
      Map.of("sub", 42),
      Map.of("sub", " "),
      Json.createObjectBuilder().add("sub", 42).build(),
      Json.createObjectBuilder().add("client_id", "prod-qits-egress").build(),
      Json.createArrayBuilder().add("prod-qits-egress").build(),
    };
    for (Object act : malformed) {
      JsonWebToken token = jwt(TestTokens.machine(CI, PLATFORM).claim(QitsClaims.ACT, act).build());
      assertEquals(Optional.empty(), MachineIdentity.actor(token), "act=" + act);
    }
  }

  private static JsonWebToken jwt(SecurityIdentity identity) {
    return (JsonWebToken) identity.getPrincipal();
  }
}
