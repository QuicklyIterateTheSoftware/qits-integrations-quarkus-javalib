package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The default: off. A service that does not opt in boots with the door up and still never asks
 * it, and its key manager presents nothing (the shipped default, qits-2758). The anchors poller of
 * {@link StubPlatform} runs as before.
 */
@QuarkusTest
@WithTestResource(StubPlatform.class)
class WorkloadCertificateOffTest {

  @Inject WorkloadCertificate workload;

  @Test
  void nothingIsAskedAndNothingIsPresented() throws InterruptedException {
    Thread.sleep(500);
    assertEquals(Optional.empty(), workload.current());
    assertNull(workload.keyManager().chooseClientAlias(new String[] {"EC"}, null, null));
    assertNull(workload.keyManager().getCertificateChain(WorkloadKeeper.ALIAS));
  }
}
