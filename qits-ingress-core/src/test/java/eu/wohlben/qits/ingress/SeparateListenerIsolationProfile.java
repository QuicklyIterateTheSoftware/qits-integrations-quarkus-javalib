package eu.wohlben.qits.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link SeparateListenerProfile} with a strict TLS port of the service's own: a trust store, a
 * client certificate REQUIRED, one cipher suite and TLS 1.3 only, and the PROXY protocol on. None of
 * it may reach the separate wildcard listener.
 */
public class SeparateListenerIsolationProfile implements QuarkusTestProfile {

  static final String OWN_SUITE = "TLS_AES_128_GCM_SHA256";

  @Override
  public Map<String, String> getConfigOverrides() {
    Map<String, String> overrides = new HashMap<>(new SeparateListenerProfile().getConfigOverrides());
    overrides.put("quarkus.http.ssl.client-auth", "REQUIRED");
    overrides.put("quarkus.tls." + SeparateListenerProfile.OWN_TLS + ".cipher-suites", OWN_SUITE);
    overrides.put("quarkus.tls." + SeparateListenerProfile.OWN_TLS + ".protocols", "TLSv1.3");
    overrides.put("quarkus.http.proxy.use-proxy-protocol", "true");
    return overrides;
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return new SeparateListenerProfile().testResources();
  }
}
