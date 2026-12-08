package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The module in a Quarkus application: it reads qits/public.yml from the classpath, claims at
 * startup with the workload certificate, and a request qits-public sends back reaches the
 * application's own REST endpoint over its HTTP port.
 */
@QuarkusTest
@QuarkusTestResource(FakePublicResource.class)
class PublicClaimsTest {

  @Test
  void theClaimFileIsClaimedAndARequestReachesTheService() throws Exception {
    FakePublic fake = FakePublicResource.fake;
    PublicClaimClientTest.eventually("claimed", () -> fake.holder.get() != null);
    Message claim = fake.holder.get().claim();
    assertEquals(List.of("/sample/public"), claim.prefixes());
    assertEquals("qits-sample-service", claim.service());
    assertEquals("HTTP/1.1 200 OK hello world via " + FakePublic.NAME, fake.request("/sample/public/world"));
  }
}
