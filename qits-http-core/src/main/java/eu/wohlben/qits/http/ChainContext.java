package eu.wohlben.qits.http;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/**
 * The call chain a piece of work belongs to: the trace id of the chain's FIRST call, and the person
 * or agent the chain acts for. For calls 1 → 2 → 3, all three see call 1's trace id and call 1's
 * user, however many service bearers sit in between (qits-2542).
 *
 * <ul>
 *   <li><b>{@link #originTraceId()}</b>, header {@value #ORIGIN_HEADER}: 32 lowercase hex, the W3C
 *       trace id of the first call. Present in every scope the inbound side opens.
 *   <li><b>{@link #onBehalfOf()}</b>, header {@value #ON_BEHALF_OF_HEADER}: the bearer {@code sub}
 *       of the person (user UUID) or agent ({@code tok-…}) the chain acts for. {@code null} when
 *       the chain started at a service of its own accord or anonymously.
 * </ul>
 *
 * <p><b>Who may state them.</b> Both headers sit in the edge's reserved {@code X-Qits-*} namespace,
 * so the edge strips them from every caller but a {@code qits:system} bearer. The receiving side
 * (qits-auth-core's {@code ChainServerFilter} and {@code ChainRouteRecorder}) honours them only
 * from a plain service client; a person's or an agent's call always speaks as its own {@code sub}
 * and starts its own chain. This class only holds and parses the values; it decides nothing.
 *
 * <p><b>Outbound</b> every REST-client request ({@link ChainClientFilter}) and every raw {@link
 * QitsHttpClients} request ({@link TracingHttpClient}) carries {@link #outgoing()} — there are no
 * hand-stamped call sites.
 *
 * <p>The discipline is qits-eventstream's {@code CausationScope}: a plain {@link ThreadLocal},
 * deliberately not inheritable, restored rather than cleared. Work handed to another thread
 * captures {@link #current()} first and re-establishes it with {@link #with}.
 *
 * @param originTraceId the chain's first trace id, 32 lowercase hex, never null
 * @param onBehalfOf the subject the chain acts for, or null
 */
public record ChainContext(String originTraceId, String onBehalfOf) {

  /** The header carrying {@link #originTraceId()}. */
  public static final String ORIGIN_HEADER = "X-Qits-Origin-Trace-Id";

  /** The header carrying {@link #onBehalfOf()}. */
  public static final String ON_BEHALF_OF_HEADER = "X-Qits-On-Behalf-Of";

  /** The SERVER-span attribute the inbound side records {@link #originTraceId()} as. */
  public static final String ORIGIN_ATTRIBUTE = "qits.origin_trace_id";

  /** The SERVER-span attribute the inbound side records {@link #onBehalfOf()} as. */
  public static final String ON_BEHALF_OF_ATTRIBUTE = "qits.on_behalf_of";

  /** The longest on-behalf-of subject accepted. */
  public static final int ON_BEHALF_OF_MAX_LENGTH = 255;

  private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
  private static final String INVALID_TRACE_ID = "0".repeat(32);

  private static final ThreadLocal<ChainContext> CURRENT = new ThreadLocal<>();

  /**
   * Both values validated: an origin that is not a trace id, or an on-behalf-of that is not a
   * subject, is a programming error here — the inbound side parses before it constructs.
   */
  public ChainContext {
    if (parseOrigin(originTraceId) == null) {
      throw new IllegalArgumentException("originTraceId is not 32 lowercase hex: " + originTraceId);
    }
    if (onBehalfOf != null && parseOnBehalfOf(onBehalfOf) == null) {
      throw new IllegalArgumentException("onBehalfOf is not a usable subject");
    }
  }

  /** The chain this thread is working for, or {@code null} outside any scope. */
  public static ChainContext current() {
    return CURRENT.get();
  }

  /**
   * What an outgoing call carries: {@link #current()} inside a scope; outside any (a scheduler, a
   * startup hook) a chain starting at the current span's trace id with nobody on whose behalf;
   * {@code null} where there is neither a scope nor a valid span.
   */
  public static ChainContext outgoing() {
    ChainContext current = CURRENT.get();
    if (current != null) {
      return current;
    }
    String traceId = traceIdOf(Span.current());
    return traceId == null ? null : new ChainContext(traceId, null);
  }

  /**
   * Run {@code body} inside {@code chain} and leave the thread exactly as it was found, whether the
   * body returns or throws. A {@code null} chain runs the body outside any scope. The bridge for
   * work handed to another thread, and for the event dispatcher.
   */
  public static void with(ChainContext chain, Runnable body) {
    ChainContext previous = swap(chain);
    try {
      body.run();
    } finally {
      swap(previous);
    }
  }

  /** {@link #with(ChainContext, Runnable)} for a body with a result. */
  public static <T> T call(ChainContext chain, Callable<T> body) throws Exception {
    ChainContext previous = swap(chain);
    try {
      return body.call();
    } finally {
      swap(previous);
    }
  }

  /**
   * Replace the ambient chain and hand back what was there. Only for paired filters that enter at
   * one method and leave at another and so cannot wrap their region in a {@link Runnable}; everyone
   * who can use {@link #with} must, because a swap whose counterpart never runs is exactly the leak
   * {@code with}'s {@code finally} makes impossible.
   */
  public static ChainContext swap(ChainContext chain) {
    ChainContext previous = CURRENT.get();
    if (chain == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(chain);
    }
    return previous;
  }

  /** The header value as an origin trace id, or {@code null} unless it is 32 lowercase hex. */
  public static String parseOrigin(String value) {
    if (value == null || !TRACE_ID.matcher(value).matches() || INVALID_TRACE_ID.equals(value)) {
      return null;
    }
    return value;
  }

  /**
   * The header value as an on-behalf-of subject, or {@code null} when it is blank, longer than
   * {@value #ON_BEHALF_OF_MAX_LENGTH} characters, or carries a control character. Never trimmed or
   * truncated into something else: a malformed value is dropped, not repaired.
   */
  public static String parseOnBehalfOf(String value) {
    if (value == null || value.isBlank() || value.length() > ON_BEHALF_OF_MAX_LENGTH) {
      return null;
    }
    for (int i = 0; i < value.length(); i++) {
      if (Character.isISOControl(value.charAt(i))) {
        return null;
      }
    }
    if (!value.strip().equals(value)) {
      return null;
    }
    return value;
  }

  /** The span's trace id, or {@code null} for an invalid (absent) span. */
  public static String traceIdOf(Span span) {
    if (span == null) {
      return null;
    }
    SpanContext context = span.getSpanContext();
    return context.isValid() ? parseOrigin(context.getTraceId()) : null;
  }
}
