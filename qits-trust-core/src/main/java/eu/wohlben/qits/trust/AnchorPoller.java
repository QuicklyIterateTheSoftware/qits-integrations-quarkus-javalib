package eu.wohlben.qits.trust;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * One fetch of the anchors door, and the bundle it leaves behind. {@link TrustAnchors} calls {@link
 * #poll()} on its own thread; a test calls it directly.
 *
 * <ul>
 *   <li>{@code GET <url>} with {@code Accept: application/x-pem-file}, {@code Authorization: Bearer}
 *       from the {@link BearerSource} when it has a token, and {@code If-None-Match} with the ETag of
 *       the bundle currently held.
 *   <li>{@code 200} with a body {@link AnchorBundle} accepts: the new bundle and its ETag.
 *   <li>{@code 304}: the bundle held is current.
 *   <li>Anything else — another status, a refused body, an exception, a timeout: the bundle held
 *       stays exactly as it was.
 * </ul>
 *
 * <p><b>One WARN per failure streak.</b> The first failure after a success (or since start) is a
 * WARN naming the reason, and the bearer's reason when the request carried none; the failures after
 * it are DEBUG. The next success says so once at INFO. A ten-minute poll against a down service is
 * one line, not six an hour.
 *
 * <p>{@link #poll()} never throws.
 */
public final class AnchorPoller {

  private static final Logger LOG = Logger.getLogger(AnchorPoller.class);

  public static final String PEM = "application/x-pem-file";

  /** What is held: the PEM bundle and the ETag it came with (null when the door sent none). */
  record Held(String pem, String etag) {}

  private final HttpClient client;
  private final URI url;
  private final BearerSource bearer;
  private final Duration timeout;

  private volatile Held held;

  /** True while the last poll failed; the WARN is said on its rising edge only. */
  private boolean failing;

  public AnchorPoller(HttpClient client, URI url, BearerSource bearer, Duration timeout) {
    this.client = client;
    this.url = url;
    this.bearer = bearer;
    this.timeout = timeout;
  }

  /** The bundle held, or empty before the first accepted fetch. */
  public Optional<String> pem() {
    Held current = held;
    return current == null ? Optional.empty() : Optional.of(current.pem());
  }

  /** One fetch. Serialized: the scheduler never overlaps two, and a test calls it in sequence. */
  public synchronized void poll() {
    BearerSource.Lookup token;
    try {
      token = bearer.lookup();
    } catch (RuntimeException e) {
      token = BearerSource.Lookup.none(e.toString());
    }
    String failure;
    try {
      failure = fetch(token);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      failure = "interrupted";
    } catch (IOException | RuntimeException e) {
      failure = e.toString();
    }
    if (failure == null) {
      if (failing) {
        LOG.infof("Trust anchors from %s are reachable again", url);
      }
      failing = false;
      return;
    }
    if (!token.present()) {
      failure = failure + " (sent without a bearer: " + token.reason() + ")";
    }
    if (!failing) {
      failing = true;
      LOG.warnf(
          "Trust anchors from %s could not be fetched: %s. %s Said once; the next line is the INFO"
              + " when a fetch succeeds again.",
          url,
          failure,
          held == null
              ? "No bundle yet, so containers are created without one."
              : "Keeping the bundle fetched before.");
    } else {
      LOG.debugf("Trust anchors from %s still failing: %s", url, failure);
    }
  }

  /** Null on success, the reason otherwise. */
  private String fetch(BearerSource.Lookup token) throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(url).timeout(timeout).header("Accept", PEM).GET();
    if (token.present()) {
      request.header("Authorization", "Bearer " + token.token());
    }
    Held current = held;
    if (current != null && current.etag() != null) {
      request.header("If-None-Match", current.etag());
    }
    HttpResponse<byte[]> response =
        client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    int status = response.statusCode();
    if (status == 304) {
      return current == null ? "304 Not Modified while no bundle is held" : null;
    }
    if (status != 200) {
      return "HTTP " + status;
    }
    String body = new String(response.body(), StandardCharsets.US_ASCII);
    Optional<String> refusal = AnchorBundle.refusal(body);
    if (refusal.isPresent()) {
      return "the answer was refused: " + refusal.get();
    }
    String etag = response.headers().firstValue("ETag").orElse(null);
    boolean changed = current == null || !current.pem().equals(body);
    held = new Held(body, etag);
    if (changed) {
      LOG.infof(
          "Trust anchors from %s: %s bundle taken (%d bytes, ETag %s)",
          url, current == null ? "first" : "a new", body.length(), etag);
    }
    return null;
  }
}
