package eu.wohlben.qits.ingress;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.util.Map;

/**
 * Starts the platform's mock idp (qits-service-mock) for a suite and points the module at it. The
 * owning handle is injected into the test, which stubs idp's APIs per case.
 */
public class MockIdpResource implements QuarkusTestResourceLifecycleManager {

  private MockIdp idp;

  @Override
  public Map<String, String> start() {
    idp = MockIdp.start();
    return Map.of("qits.ingress.idp.url", idp.baseUrl(), "qits.ingress.idp.issuer", idp.issuer());
  }

  @Override
  public void inject(TestInjector testInjector) {
    testInjector.injectIntoFields(idp, new TestInjector.MatchesType(MockIdp.class));
  }

  @Override
  public void stop() {
    if (idp != null) {
      idp.close();
    }
  }
}
