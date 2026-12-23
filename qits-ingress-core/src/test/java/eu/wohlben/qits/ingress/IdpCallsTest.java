package eu.wohlben.qits.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** The patience idp is given, the introspection credential, and where idp is. */
class IdpCallsTest {

  @Test
  void theIntrospectionCredentialIsBothHalvesOrNone() {
    assertEquals(
        "Basic " + CredentialRulesTest.encode("dev-qits-mirror:a-secret"),
        IdpCalls.basicAuthorization("dev-qits-mirror", "a-secret"));
    assertNull(IdpCalls.basicAuthorization("dev-qits-mirror", null));
    assertNull(IdpCalls.basicAuthorization(null, "a-secret"));
    assertNull(IdpCalls.basicAuthorization("dev-qits-mirror", " "));
  }

  @Test
  void onlyTheConnectionIsWaitedOut() {
    assertTrue(IdpCalls.connectionClassed(new ConnectException("Connection refused")));
    assertTrue(IdpCalls.connectionClassed(new UnknownHostException("dev-qits-idp")));
    assertTrue(IdpCalls.connectionClassed(new TimeoutException()));
    assertTrue(
        IdpCalls.connectionClassed(new RuntimeException(new IOException("Connection reset by peer"))));
    assertTrue(IdpCalls.connectionClassed(new RuntimeException("Connection was closed")));
    assertTrue(IdpCalls.connectionClassed(new RuntimeException("The timeout period elapsed")));
    assertFalse(IdpCalls.connectionClassed(new IllegalStateException("not a network problem")));
  }

  @Test
  void theWaitBetweenTriesDoublesAndIsCapped() {
    assertEquals(IdpCalls.FIRST_BACKOFF_MS, IdpCalls.backoffMs(0));
    assertEquals(IdpCalls.FIRST_BACKOFF_MS * 2, IdpCalls.backoffMs(1));
    assertEquals(IdpCalls.FIRST_BACKOFF_MS * 4, IdpCalls.backoffMs(2));
    assertEquals(IdpCalls.BACKOFF_CAP_MS, IdpCalls.backoffMs(30));
  }

  @Test
  void theIssuerIsDerivedFromTheDomainWithNoPathAndNoTrailingSlash() {
    assertEquals("https://idp.qits.example.com", Idp.issuer(Optional.empty(), "example.com"));
    assertEquals("http://mock/idp", Idp.issuer(Optional.of(" http://mock/idp "), "example.com"));
    assertNull(Idp.issuer(Optional.empty(), ""));
  }

  @Test
  void theDialAddressIsEveryServicesOidcAddressAndIsTrimmed() {
    assertEquals("https://idp.qits.example.com/idp", Idp.dialBase(Optional.empty(), "example.com"));
    assertEquals(
        "http://dev-qits-idp:8080/idp",
        Idp.dialBase(Optional.of("http://dev-qits-idp:8080/idp//"), "example.com"));
    assertNull(Idp.dialBase(Optional.empty(), ""));
  }

  /** qits-5005: refused before a connection is opened, so no client is needed here. */
  @Test
  void aPublicHostIsNeverAskedAsIdp() {
    IdpCalls calls = new IdpCalls();
    calls.idp =
        new Idp() {
          @Override
          public String domain() {
            return "example.org";
          }

          @Override
          public String dialBase() {
            return "https://acme.public.example.org:8443/idp";
          }
        };
    var answer = calls.grant("Basic x");
    assertTrue(answer.failed());
    assertTrue(answer.cause().getMessage().contains("public host"), answer.cause().getMessage());
  }

  @Test
  void theDomainIsReadInOneSpelling() {
    assertEquals("example.com", Idp.domain(Optional.of("  .Example.COM. ")));
    assertEquals("", Idp.domain(Optional.empty()));
  }

  @Test
  void theJwksUriMovesOntoTheDialOrigin() {
    assertEquals(
        "http://dev-qits-idp:8080/idp/jwks",
        IdpKeys.onDialOrigin("https://idp.qits.example.com/idp/jwks", "http://dev-qits-idp:8080/idp"));
    assertEquals(
        "http://h/idp/jwks?v=2", IdpKeys.onDialOrigin("https://x/idp/jwks?v=2", "http://h/idp"));
  }
}
