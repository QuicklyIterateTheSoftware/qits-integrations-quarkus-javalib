package eu.wohlben.qits.trust;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.security.KeyPair;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** One issuance over HTTP against {@link FakeWorkloadDoor} (qits-2758). */
class WorkloadClientTest {

  final FakeWorkloadDoor door;
  final HttpClient http = HttpClient.newHttpClient();

  WorkloadClientTest() throws Exception {
    door = new FakeWorkloadDoor();
  }

  @AfterEach
  void stop() {
    door.close();
  }

  private WorkloadClient client(BearerSource bearer) {
    return new WorkloadClient(http, door.url(), bearer, Duration.ofSeconds(5));
  }

  @Test
  void theCsrGoesOutWithTheBearerAndTheAnswerIsHeld() throws Exception {
    KeyPair keys = TestCa.ec();
    WorkloadKeeper.Held held = client(() -> BearerSource.Lookup.of("tok-1")).issue(keys);

    FakeWorkloadDoor.Request request = door.requests.getFirst();
    assertEquals("Bearer tok-1", request.authorization());
    assertEquals("application/json", request.contentType());
    assertArrayEquals(
        keys.getPublic().getEncoded(),
        TestCa.parse(request.csr()).getSubjectPublicKeyInfo().getEncoded(),
        "only the CSR of our key goes out");
    assertEquals(door.issued.getFirst(), held.chain[0]);
    assertEquals(door.ca.certificate, held.chain[1]);
    assertEquals("application:qits-edge", held.principal);
    assertEquals(door.issued.getFirst().getSerialNumber().toString(16), held.serial);
    assertEquals(door.issued.getFirst().getNotAfter().toInstant(), held.notAfter);
    assertEquals(keys.getPrivate(), held.key);
  }

  @Test
  void aRefusalNamesTheStatusAndTheDoorsReason() throws Exception {
    door.failWith = 403;
    WorkloadKeeper.Refused refused =
        assertThrows(
            WorkloadKeeper.Refused.class,
            () -> client(() -> BearerSource.Lookup.of("tok-1")).issue(TestCa.ec()));
    assertEquals("HTTP 403: a person's token", refused.getMessage());
  }

  @Test
  void withoutABearerNothingIsAsked() throws Exception {
    WorkloadKeeper.Refused refused =
        assertThrows(
            WorkloadKeeper.Refused.class,
            () -> client(() -> BearerSource.Lookup.none("no oidc client named 'qits'")).issue(TestCa.ec()));
    assertTrue(refused.getMessage().contains("no oidc client named 'qits'"), refused.getMessage());
    assertEquals(0, door.requests.size());
  }

  @Test
  void anUnreachableDoorIsAReasonNotAnException() throws Exception {
    door.close();
    WorkloadKeeper.Refused refused =
        assertThrows(
            WorkloadKeeper.Refused.class,
            () -> client(() -> BearerSource.Lookup.of("tok-1")).issue(TestCa.ec()));
    assertTrue(refused.getMessage().contains("ConnectException"), refused.getMessage());
  }
}
