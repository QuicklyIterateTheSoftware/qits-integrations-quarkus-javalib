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

  /**
   * qits-3523: the application tells a public request by its source address, 127.0.0.2: it carries the
   * claimed prefix. A request that did not come from qits-public loses a prefix header it forged.
   */
  @Test
  void aPublicRequestIsMarkedAndAForgedMarkIsDropped() throws Exception {
    FakePublic fake = FakePublicResource.fake;
    PublicClaimClientTest.eventually("claimed", () -> fake.holder.get() != null);
    assertEquals("HTTP/1.1 200 OK prefix=/sample/public", fake.request("/sample/public/mark"));
    var direct =
        java.net.http.HttpClient.newHttpClient()
            .send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(url + "sample/public/mark"))
                    .header("X-Qits-Public-Prefix", "/sample/public")
                    .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    assertEquals("prefix=null", direct.body());
  }

  @io.quarkus.test.common.http.TestHTTPResource("/")
  java.net.URL url;
}
