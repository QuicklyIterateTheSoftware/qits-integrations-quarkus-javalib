package eu.wohlben.qits.auth;

import io.quarkus.security.AuthenticationFailedException;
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
 * Without the header the request stays anonymous, which is what every other test here sends —
 * unless it carries an {@code Authorization: Bearer} that is not JWT-shaped, such as {@code Bearer
 * qits-ci}: that fails authentication the way OIDC does in production, so {@link
 * ChainInboundLazyTest} proves a stray bearer never reaches the mechanism under lazy auth.
 */
@ApplicationScoped
public class TestIdentityMechanism implements HttpAuthenticationMechanism {

  static final String HEADER = "X-Test-Identity";

  @Override
  public Uni<SecurityIdentity> authenticate(
      RoutingContext context, IdentityProviderManager identityProviderManager) {
    String who = context.request().getHeader(HEADER);
    if (who == null) {
      String authorization = context.request().getHeader("Authorization");
      if (authorization != null
          && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
          && !authorization.substring(7).matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")) {
        return Uni.createFrom()
            .failure(new AuthenticationFailedException("not a JWT: " + authorization));
      }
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
