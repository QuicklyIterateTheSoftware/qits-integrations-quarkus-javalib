package eu.wohlben.qits.auth;

import eu.wohlben.qits.http.ChainContext;
import jakarta.json.JsonString;
import java.security.Principal;
import java.util.Collection;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * The inbound rule of the call chain (qits-2542): which {@link ChainContext} a request runs in,
 * given who is calling and the two chain headers it sent. Static and CDI-free, the one decision
 * {@link ChainServerFilter} and {@link ChainRouteRecorder} share.
 *
 * <p><b>Only a plain service client may state a chain.</b> That is a validated JWT whose {@code
 * groups} contain {@value #SYSTEM_ROLE}, with no {@code context_kind} (agents, desks), no {@code
 * credential_type} (people), no {@code act} (a token exchanged for someone) and a subject that is
 * not a commissioned {@code dyn-} client. From such a caller both headers are inherited when they
 * are well-formed; without the origin header its own trace id starts the chain, and without the
 * on-behalf-of header there is nobody.
 *
 * <p><b>Everyone else speaks for themselves.</b> A person's, an agent's or any other authenticated
 * caller's headers are ignored: the chain starts at the request's own trace id and acts on behalf
 * of the bearer's own {@code sub}. That is the anti-impersonation rule's second wall; the first is
 * the edge, which strips both headers from every caller but a {@code qits:system} bearer. An
 * anonymous request starts its own chain on behalf of nobody.
 */
public final class ChainRule {

  /** The role that marks a service client's bearer. */
  public static final String SYSTEM_ROLE = "qits:system";

  static final String GROUPS = "groups";
  static final String CONTEXT_KIND = "context_kind";
  static final String CREDENTIAL_TYPE = "credential_type";
  static final String DYNAMIC_CLIENT_PREFIX = "dyn-";

  /**
   * The chain a request runs in.
   *
   * @param caller the authenticated principal, {@code null} for an anonymous request
   * @param originHeader the {@value ChainContext#ORIGIN_HEADER} value, or null
   * @param onBehalfOfHeader the {@value ChainContext#ON_BEHALF_OF_HEADER} value, or null
   * @param ownTraceId the request's own SERVER-span trace id; a random one stands in when there is
   *     none (no OpenTelemetry), so a scope always has an origin
   */
  public static ChainContext decide(
      Principal caller, String originHeader, String onBehalfOfHeader, String ownTraceId) {
    String own = ChainContext.parseOrigin(ownTraceId);
    if (own == null) {
      own = randomTraceId();
    }
    if (isPlainServiceClient(caller)) {
      String inherited = ChainContext.parseOrigin(originHeader);
      return new ChainContext(
          inherited != null ? inherited : own, ChainContext.parseOnBehalfOf(onBehalfOfHeader));
    }
    return new ChainContext(own, subjectOf(caller));
  }

  /** True for a validated service-client bearer, the only caller whose chain headers count. */
  public static boolean isPlainServiceClient(Principal caller) {
    if (!(caller instanceof JsonWebToken jwt)) {
      return false;
    }
    if (!hasGroup(jwt.getClaim(GROUPS), SYSTEM_ROLE)) {
      return false;
    }
    if (jwt.getClaim(CONTEXT_KIND) != null
        || jwt.getClaim(CREDENTIAL_TYPE) != null
        || jwt.getClaim(QitsClaims.ACT) != null) {
      return false;
    }
    String subject = subjectOf(caller);
    return subject != null && !subject.startsWith(DYNAMIC_CLIENT_PREFIX);
  }

  /** The caller's own subject as an on-behalf-of value, or null when it has none usable. */
  static String subjectOf(Principal caller) {
    if (caller == null) {
      return null;
    }
    String subject = null;
    if (caller instanceof JsonWebToken jwt) {
      subject = jwt.getSubject();
    }
    if (subject == null || subject.isBlank()) {
      subject = caller.getName();
    }
    return ChainContext.parseOnBehalfOf(subject);
  }

  // quarkus-oidc hands back a Set<String>; smallrye-jwt a JSON-P array. Both are legal MP-JWT.
  private static boolean hasGroup(Object groups, String group) {
    if (!(groups instanceof Collection<?> values)) {
      return false;
    }
    for (Object value : values) {
      String name = value instanceof JsonString json ? json.getString() : String.valueOf(value);
      if (group.equals(name)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A stand-in trace id, drawn per call. Never from a {@code Random} held in a static field: a
   * service's native build initialises this class at build time, and a {@code Random} or {@code
   * SecureRandom} instance in the image heap fails the build ({@code ChainNativeSafetyTest}). It
   * needs no cryptographic strength — a caller cannot choose its own origin anyway — so the
   * thread's own generator serves.
   */
  private static String randomTraceId() {
    byte[] bytes = new byte[16];
    do {
      ThreadLocalRandom.current().nextBytes(bytes);
    } while (isZero(bytes));
    return HexFormat.of().formatHex(bytes);
  }

  private static boolean isZero(byte[] bytes) {
    for (byte b : bytes) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }

  private ChainRule() {}
}
