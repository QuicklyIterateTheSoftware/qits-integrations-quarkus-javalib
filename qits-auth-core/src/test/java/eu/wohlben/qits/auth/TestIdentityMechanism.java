package eu.wohlben.qits.auth;

import io.quarkus.security.identity.IdentityProviderManager;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.security.ChallengeData;
import io.quarkus.vertx.http.runtime.security.HttpAuthenticationMechanism;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Test-only: turns {@value #HEADER} into one of the bearers {@link ChainRuleTest} builds, so the
 * chain filter and route are proven through real requests with a real {@code SecurityIdentity}.
 * Without the header the request stays anonymous, which is what every other test here sends.
 */
@ApplicationScoped
public class TestIdentityMechanism implements HttpAuthenticationMechanism {

  static final String HEADER = "X-Test-Identity";

  @Override
  public Uni<SecurityIdentity> authenticate(
      RoutingContext context, IdentityProviderManager identityProviderManager) {
    String who = context.request().getHeader(HEADER);
    if (who == null) {
      return Uni.createFrom().nullItem();
    }
    var principal =
        switch (who) {
          case "service" -> ChainRuleTest.service("prod-qits-ci");
          case "person" -> ChainRuleTest.person("alice-uuid");
          case "agent" -> ChainRuleTest.agent("tok-project-agent-x");
          default -> throw new IllegalArgumentException(who);
        };
    return Uni.createFrom()
        .item(
            io.quarkus.security.runtime.QuarkusSecurityIdentity.builder()
                .setPrincipal(principal)
                .build());
  }

  @Override
  public Uni<ChallengeData> getChallenge(RoutingContext context) {
    return Uni.createFrom().nullItem();
  }
}
