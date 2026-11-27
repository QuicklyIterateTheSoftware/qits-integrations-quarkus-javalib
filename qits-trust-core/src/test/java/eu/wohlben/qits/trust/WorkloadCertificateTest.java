package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The bean in a booted, opted-in application (qits-2758): boot does not wait for it, and a
 * certificate for the application is held shortly after, minted with the {@code qits} client's
 * token, and offered as a key manager, an SSLContext and Vert.x options.
 */
@QuarkusTest
@WithTestResource(StubWorkloadPlatform.class)
class WorkloadCertificateTest {

  @Inject WorkloadCertificate workload;

  @Test
  void anOptedInServiceHoldsACertificateForItsApplicationSoonAfterBoot() {
    Optional<WorkloadCertificate.Current> current = await(Duration.ofSeconds(30));
    assertTrue(current.isPresent(), "no certificate within 30 s of boot");
    assertEquals("application:qits-edge", current.get().principal());
    assertEquals(StubWorkloadPlatform.door.issued.getFirst(), current.get().certificate());
    assertEquals(2, current.get().chain().size());
    FakeWorkloadDoor.Request first = StubWorkloadPlatform.door.requests.getFirst();
    assertTrue(
        first.authorization() != null && first.authorization().startsWith("Bearer token-"),
        String.valueOf(first.authorization()));
    assertEquals(
        WorkloadKeeper.ALIAS, workload.keyManager().chooseClientAlias(new String[] {"EC"}, null, null));
    assertNotNull(workload.keyManager().getPrivateKey(WorkloadKeeper.ALIAS));
    assertNotNull(workload.sslContext());
    assertNotNull(workload.keyCertOptions());
  }

  private Optional<WorkloadCertificate.Current> await(Duration within) {
    long deadline = System.nanoTime() + within.toNanos();
    while (System.nanoTime() < deadline) {
      Optional<WorkloadCertificate.Current> current = workload.current();
      if (current.isPresent()) {
        return current;
      }
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    return workload.current();
  }
}
