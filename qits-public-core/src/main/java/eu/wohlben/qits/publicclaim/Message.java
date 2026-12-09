package eu.wohlben.qits.publicclaim;

import java.util.ArrayList;
import java.util.List;

/**
 * One line of the control stream (qits-3262 C3), as Go's {@code publicclaim.Message} writes it:
 * the fields in this order, empty ones left out, one JSON object per line.
 *
 * <p>The service sends {@code claim} and {@code release}; qits-public sends {@code claimed}, {@code
 * refused} (with a reason), {@code goaway} and {@code revoked}. Written and read by hand: the
 * object is flat, and no JSON library is needed in the image for it.
 */
public record Message(
    String op,
    List<String> prefixes,
    String service,
    String version,
    String task,
    String instance,
    String reason,
    String prefix) {

  public static final String CLAIM = "claim";
  public static final String RELEASE = "release";
  public static final String CLAIMED = "claimed";
  public static final String REFUSED = "refused";
  public static final String GOAWAY = "goaway";
  public static final String REVOKED = "revoked";

  public static Message claim(List<String> prefixes, String service, String version, String instance) {
    return new Message(CLAIM, prefixes, service, version, null, instance, null, null);
  }

  public static Message of(String op) {
    return new Message(op, null, null, null, null, null, null, null);
  }

  /** The line, with its newline. */
  public String line() {
    StringBuilder b = new StringBuilder("{");
    field(b, "op", op);
    if (prefixes != null && !prefixes.isEmpty()) {
      b.append(",\"prefixes\":[");
      for (int i = 0; i < prefixes.size(); i++) {
        if (i > 0) {
          b.append(',');
        }
        quote(b, prefixes.get(i));
      }
      b.append(']');
    }
    field(b, "service", service);
    field(b, "version", version);
    field(b, "task", task);
    field(b, "instance", instance);
    field(b, "reason", reason);
    field(b, "prefix", prefix);
    return b.append("}\n").toString();
  }

  private static void field(StringBuilder b, String name, String value) {
    if (value == null || value.isEmpty()) {
      if (!name.equals("op")) {
        return;
      }
      value = value == null ? "" : value;
    }
    if (b.length() > 1) {
      b.append(',');
    }
    quote(b, name);
    b.append(':');
    quote(b, value);
  }

  /** Go's encoding/json string quoting, including its escape of {@code <>&}. */
  private static void quote(StringBuilder b, String s) {
    b.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        case '<', '>', '&', ' ', ' ' -> b.append(String.format("\\u%04x", (int) c));
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    b.append('"');
  }

  /**
   * Reads one line: a flat object of strings and string arrays. Unknown fields are skipped, as Go
   * does; anything else is refused.
   */
  public static Message parse(String line) {
    Parser p = new Parser(line.strip());
    String op = null, service = null, version = null, task = null, instance = null;
    String reason = null, prefix = null;
    List<String> prefixes = null;
    p.expect('{');
    if (!p.peek('}')) {
      do {
        String name = p.string();
        p.expect(':');
        if (p.peek('[')) {
          List<String> list = p.array();
          if (name.equals("prefixes")) {
            prefixes = list;
          }
          continue;
        }
        String value = p.peek('n') ? p.nul() : p.string();
        switch (name) {
          case "op" -> op = value;
          case "service" -> service = value;
          case "version" -> version = value;
          case "task" -> task = value;
          case "instance" -> instance = value;
          case "reason" -> reason = value;
          case "prefix" -> prefix = value;
          default -> {}
        }
      } while (p.comma());
    }
    p.expect('}');
    p.end();
    return new Message(op, prefixes, service, version, task, instance, reason, prefix);
  }

  private static final class Parser {
    private final String s;
    private int i;

    Parser(String s) {
      this.s = s;
    }

    boolean peek(char c) {
      return i < s.length() && s.charAt(i) == c;
    }

    void expect(char c) {
      if (!peek(c)) {
        throw new IllegalArgumentException("expected '" + c + "' at " + i);
      }
      i++;
    }

    boolean comma() {
      if (peek(',')) {
        i++;
        return true;
      }
      return false;
    }

    void end() {
      if (i != s.length()) {
        throw new IllegalArgumentException("trailing text at " + i);
      }
    }

    String nul() {
      if (!s.startsWith("null", i)) {
        throw new IllegalArgumentException("expected a string at " + i);
      }
      i += 4;
      return null;
    }

    List<String> array() {
      List<String> out = new ArrayList<>();
      expect('[');
      if (!peek(']')) {
        do {
          out.add(string());
        } while (comma());
      }
      expect(']');
      return out;
    }

    String string() {
      expect('"');
      StringBuilder b = new StringBuilder();
      while (true) {
        if (i >= s.length()) {
          throw new IllegalArgumentException("an unended string at " + i);
        }
        char c = s.charAt(i++);
        if (c == '"') {
          return b.toString();
        }
        if (c != '\\') {
          b.append(c);
          continue;
        }
        if (i >= s.length()) {
          throw new IllegalArgumentException("an unended escape at " + i);
        }
        char e = s.charAt(i++);
        switch (e) {
          case '"', '\\', '/' -> b.append(e);
          case 'n' -> b.append('\n');
          case 'r' -> b.append('\r');
          case 't' -> b.append('\t');
          case 'b' -> b.append('\b');
          case 'f' -> b.append('\f');
          case 'u' -> {
            if (i + 4 > s.length()) {
              throw new IllegalArgumentException("an unended \\u escape at " + i);
            }
            int v = 0;
            for (int k = 0; k < 4; k++) {
              int d = Character.digit(s.charAt(i + k), 16);
              if (d < 0 || s.charAt(i + k) > 'f') {
                throw new IllegalArgumentException("a bad \\u escape at " + i);
              }
              v = v * 16 + d;
            }
            b.append((char) v);
            i += 4;
          }
          default -> throw new IllegalArgumentException("a bad escape at " + (i - 1));
        }
      }
    }
  }
}
