package eu.wohlben.qits.publicclaim;

import eu.wohlben.qits.trust.WorkloadCertificate;
import eu.wohlben.qits.trust.WorkloadSettings;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Who the claim is made as, and whom qits-public must be: the service's workload certificate, and
 * the system's public CAs (qits-public serves the platform's public certificate at its public
 * name). A default bean so a test can give its own test CAs; there is no setting for either.
 */
@ApplicationScoped
@DefaultBean
public class PublicClaimTls {

  @Inject WorkloadCertificate workload;

  /** The client certificate: the workload certificate, rotating on renewal. */
  public X509KeyManager keyManager() {
    return workload.keyManager();
  }

  /** The server's trust; null is the system's public CAs. */
  public X509TrustManager trustManager() {
    return null;
  }

  /** Why no claim can be made, or empty. */
  public Optional<String> missing() {
    return WorkloadSettings.read().enabled()
        ? Optional.empty()
        : Optional.of("the claim is made with the workload certificate: set "
            + WorkloadSettings.ENABLED + "=true");
  }
}
