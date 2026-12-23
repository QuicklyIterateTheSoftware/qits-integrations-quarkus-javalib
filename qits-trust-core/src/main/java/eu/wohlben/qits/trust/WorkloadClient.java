package eu.wohlben.qits.trust;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One call of qits-certificates' workload certificate door (qits-2756): {@code POST <url>} with
 * {@code {"csr":"<PEM>"}} and the bearer, answered 201 with {@code {certificate, chain, serial,
 * notAfter, anchorId, principal}}. Only the CSR leaves the process; the private key never does.
 */
final class WorkloadClient implements WorkloadKeeper.Issuer {

  private final HttpClient client;
  private final URI url;
  private final BearerSource bearer;
  private final Duration timeout;

  WorkloadClient(HttpClient client, URI url, BearerSource bearer, Duration timeout) {
    this.client = client;
    this.url = url;
    this.bearer = bearer.to(url);
    this.timeout = timeout;
  }

  @Override
  public WorkloadKeeper.Held issue(KeyPair keys) throws WorkloadKeeper.Refused {
    BearerSource.Lookup token;
    try {
      token = bearer.lookup();
    } catch (RuntimeException e) {
      token = BearerSource.Lookup.none(e.toString());
    }
    if (!token.present()) {
      // The door answers every caller without a bearer 401; asking would only say so.
      throw new WorkloadKeeper.Refused("no bearer to prove the workload: " + token.reason());
    }
    String body;
    try {
      body = new JsonObject().put("csr", WorkloadCsr.pem(keys)).encode();
    } catch (GeneralSecurityException e) {
      throw new WorkloadKeeper.Refused("the csr could not be signed: " + e);
    }
    HttpResponse<String> response = send(token, body);
    if (response.statusCode() == 401) {
      // The held bearer refused (qits-2815): at its exp, or under a key the idp replaced. Once more
      // with a freshly minted one before calling the issue refused.
      BearerSource.Lookup fresh;
      try {
        fresh = bearer.refresh();
      } catch (RuntimeException e) {
        fresh = BearerSource.Lookup.none(e.toString());
      }
      if (fresh.present()) {
        response = send(fresh, body);
      }
    }
    if (response.statusCode() != 201) {
      throw new WorkloadKeeper.Refused("HTTP " + response.statusCode() + error(response.body()));
    }
    return held(keys, response.body());
  }

  private HttpResponse<String> send(BearerSource.Lookup token, String body)
      throws WorkloadKeeper.Refused {
    HttpRequest request =
        HttpRequest.newBuilder(url)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + token.token())
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.US_ASCII))
            .build();
    try {
      return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WorkloadKeeper.Refused("interrupted");
    } catch (IOException | RuntimeException e) {
      throw new WorkloadKeeper.Refused(e.toString());
    }
  }

  /** The answer, checked: a chain that parses, whose first certificate is for {@code keys}. */
  static WorkloadKeeper.Held held(KeyPair keys, String body) throws WorkloadKeeper.Refused {
    JsonObject answer;
    try {
      answer = new JsonObject(body);
    } catch (DecodeException | ClassCastException e) {
      throw new WorkloadKeeper.Refused("the answer is not JSON");
    }
    String chainPem = answer.getString("chain");
    if (chainPem == null || chainPem.isBlank()) {
      chainPem = answer.getString("certificate");
    }
    if (chainPem == null || chainPem.isBlank()) {
      throw new WorkloadKeeper.Refused("the answer carries no certificate");
    }
    List<X509Certificate> chain = new ArrayList<>();
    try {
      for (Certificate certificate :
          CertificateFactory.getInstance("X.509")
              .generateCertificates(
                  new ByteArrayInputStream(chainPem.getBytes(StandardCharsets.US_ASCII)))) {
        if (certificate instanceof X509Certificate x509) {
          chain.add(x509);
        }
      }
    } catch (GeneralSecurityException e) {
      throw new WorkloadKeeper.Refused("the certificate does not parse: " + e.getMessage());
    }
    if (chain.isEmpty()) {
      throw new WorkloadKeeper.Refused("the answer carries no certificate");
    }
    X509Certificate leaf = chain.get(0);
    if (!Arrays.equals(leaf.getPublicKey().getEncoded(), keys.getPublic().getEncoded())) {
      throw new WorkloadKeeper.Refused("the certificate is not for the key this request sent");
    }
    return new WorkloadKeeper.Held(
        keys.getPrivate(),
        chain.toArray(X509Certificate[]::new),
        leaf.getSerialNumber().toString(16),
        answer.getString("principal", "-"),
        leaf.getNotBefore().toInstant(),
        leaf.getNotAfter().toInstant());
  }

  /** {@code : <error>} from an error body, or nothing. Never more than a short line. */
  private static String error(String body) {
    try {
      String error = new JsonObject(body).getString("error");
      if (error != null && !error.isBlank()) {
        String line = error.replaceAll("\\p{Cntrl}", " ");
        return ": " + (line.length() > 200 ? line.substring(0, 200) : line);
      }
    } catch (RuntimeException e) {
      // not JSON: the status says enough
    }
    return "";
  }
}
