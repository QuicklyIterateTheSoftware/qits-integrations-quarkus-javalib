package eu.wohlben.qits.publicclaim;

import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Eighth review (qits-3523): Cookie headers a hostile host sends to smuggle a platform cookie. */
final class HostileCookies {

  /** Every one carries the value STOLEN in a platform cookie, spelled so a filter may miss it. */
  static final List<String> ATTACKS =
      List.of(
          ",qits-session=STOLEN",
          "theme=dark,qits-session=STOLEN",
          "qits-session =STOLEN",
          " qits-session=STOLEN",
          "\"qits-session\"=STOLEN",
          "QITS-SESSION=STOLEN",
          "Qits-Device=STOLEN",
          "$Version=1; qits-session=STOLEN",
          "$Version=1, qits-session=STOLEN",
          "\tqits-session=STOLEN",
          "theme=dark;\tqits-session=STOLEN",
          "theme=dark;  qits-session=STOLEN",
          "theme=dark;qits-session=STOLEN",
          "\u0000qits-session=STOLEN",
          "theme=dark; \u0000qits-session=STOLEN",
          "\u0080qits-session=STOLEN",
          "theme=dark; \u0080qits-session=STOLEN",
          "theme=\"dark,qits-session=STOLEN\"",
          "theme=dark; qits-session=STOLEN; qits-device=STOLEN",
          "qits%2Dsession=STOLEN",
          "qits%2dsession=STOLEN",
          "qits.session=STOLEN",
          "qits_session=STOLEN",
          "QITS_DEVICE=STOLEN",
          "qits-session%00=STOLEN",
          "qits session=STOLEN",
          "__Host-qits-device=STOLEN",
          "theme=dark; __HOST-QITS-DEVICE=STOLEN");

  static final Set<String> PLATFORM = Set.of("qits-session", "qits-device", "__host-qits-device");

  private HostileCookies() {}

  /** The platform cookies a lenient and a strict Netty decoder find in a Cookie header. */
  static List<String> platformCookiesIn(String header) {
    List<String> found = new ArrayList<>();
    if (header == null) {
      return found;
    }
    for (ServerCookieDecoder d : List.of(ServerCookieDecoder.LAX, ServerCookieDecoder.STRICT)) {
      for (Cookie c : d.decodeAll(header)) {
        if (PLATFORM.contains(c.name().toLowerCase(Locale.ROOT).replace('_', '-'))
            || c.value().contains("STOLEN")) {
          found.add(c.name() + "=" + c.value());
        }
      }
    }
    if (header.contains("STOLEN")) {
      found.add("raw:" + header);
    }
    return found;
  }
}
