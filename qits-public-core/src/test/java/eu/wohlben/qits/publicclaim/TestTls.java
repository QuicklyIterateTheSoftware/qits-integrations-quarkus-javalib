package eu.wohlben.qits.publicclaim;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import java.util.Optional;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

/** The test double's CAs instead of qits-certificates and the system's public CAs. */
@Alternative
@Priority(1)
@ApplicationScoped
public class TestTls extends PublicClaimTls {

  private final X509KeyManager key = FakePublicResource.ANCHORS.workload("qits-sample-service").keyManager();

  @Override
  public X509KeyManager keyManager() {
    return key;
  }

  @Override
  public X509TrustManager trustManager() {
    return FakePublicResource.PUBLIC_CA.trust();
  }

  @Override
  public Optional<String> missing() {
    return Optional.empty();
  }
}
