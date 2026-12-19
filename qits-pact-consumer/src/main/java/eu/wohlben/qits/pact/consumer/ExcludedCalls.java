package eu.wohlben.qits.pact.consumer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * <b>The excluded-calls report a Java outbound-call guard commits</b> (ticket qits-3877): the
 * outbound calls the code makes that no pact holds, and why — the same artifact, in the same
 * format, that qits-integrations-golib's {@code contracts.Guard} writes for a Go repository.
 *
 * <p>A Java guard ({@code OutboundCallsGuardTest}, {@code ClientCallsGuardTest}) is a
 * per-repository copy, not a library, so this class does not find call sites: the guard already
 * knows them, and it hands each exclusion over with where it is and how often it is made.
 *
 * <pre>{@code
 * ExcludedCalls.forRepository(root, "qits-docs-service")
 *     .callSite("DocsUpstream.open", "builds the client and sends nothing",
 *         List.of("src/main/java/eu/wohlben/qits/docs/DocsUpstream.java:41"), 1)
 *     .libraryExempt("qits-telemetry-core", "OTLP telemetry, a stream no pact describes",
 *         List.of("pom.xml"), 1)
 *     .verify();
 * }</pre>
 *
 * <p><b>What a Java call site is.</b> The Go guard names a function and counts the net/http
 * request-building expressions in it. A Java guard works on classes and methods, so a call site is
 * typically a method ({@code DocsUpstream.open}, a client door such as {@code
 * PlatformClient.listProjects}) or, where the guard only knows clients, a class. {@code where} is
 * the distinct {@code "<repo-relative path>:<line>"} positions the guard can attribute to it (the
 * method's or class's declaration when it cannot see the requests themselves; a bare path when it
 * knows no line), and {@code count} is how many calls the guard found there: the requests the
 * method sends, the doors of an excluded class, the references to an exempt library. Two on one
 * line count twice and appear once in {@code where}, so {@code count} is never less than the
 * distinct positions.
 *
 * <p><b>Stale.</b> An exclusion that matches nothing in the code is handed over with no positions
 * and a count of zero (or through {@link #stale}); it is reported with {@code "stale": true}, not
 * failed, and is due for removal.
 *
 * <p><b>Compare or rewrite.</b> {@link #verify()} writes a copy to {@value #REPORT_COPY} on every
 * run, then compares the report with the committed {@value #COMMITTED} and fails when it is missing
 * or differs. With {@code QITS_GOLDEN_UPDATE=true} (or {@code -Dgolden.update=true}, see {@link
 * GoldenFiles#updating()}) it rewrites the committed file instead, and {@code git diff} is the
 * review.
 */
public final class ExcludedCalls {

  /** The committed report, relative to the repository root. */
  public static final String COMMITTED = "docs/excluded-calls.json";

  /** Where every run also writes the report it built, relative to the repository root. */
  public static final String REPORT_COPY = ".qits-reports/excluded-calls.json";

  /** The report format this class writes. */
  public static final int FORMAT_VERSION = 1;

  /** A call site the guard names as needing no pact: a Java method or class. */
  public static final String CALL_SITE = "call-site";

  /** A library use the guard names as needing no pact. */
  public static final String LIBRARY = "library";

  /** A library the code uses that is exempt by its own declaration, with that reason. */
  public static final String LIBRARY_EXEMPT = "library-exempt";

  private static final Set<String> KINDS = Set.of(CALL_SITE, LIBRARY, LIBRARY_EXEMPT);

  /** Code point order, which is UTF-8 byte order: what Go's {@code <} on strings compares. */
  static final Comparator<String> BYTE_ORDER =
      (a, b) -> {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
          int ca = a.codePointAt(i);
          int cb = b.codePointAt(j);
          if (ca != cb) {
            return Integer.compare(ca, cb);
          }
          i += Character.charCount(ca);
          j += Character.charCount(cb);
        }
        return Boolean.compare(i < a.length(), j < b.length());
      };

  /** One exclusion, as it appears in the report. */
  public record Entry(
      String kind, String name, String reason, List<String> where, int count, boolean stale) {}

  private final Path root;
  private final String repository;
  private final List<Entry> entries = new ArrayList<>();

  private ExcludedCalls(Path root, String repository) {
    this.root = Objects.requireNonNull(root, "root");
    this.repository = Objects.requireNonNull(repository, "repository");
  }

  /**
   * A report for the repository checked out at {@code root}, named {@code repository} (the
   * repository's name, such as {@code qits-docs-service}, not the application's).
   */
  public static ExcludedCalls forRepository(Path root, String repository) {
    return new ExcludedCalls(root, repository);
  }

  /** {@link #exclude} of kind {@value #CALL_SITE}. */
  public ExcludedCalls callSite(String name, String reason, Collection<String> where, int count) {
    return exclude(CALL_SITE, name, reason, where, count);
  }

  /** {@link #exclude} of kind {@value #LIBRARY}. */
  public ExcludedCalls library(String name, String reason, Collection<String> where, int count) {
    return exclude(LIBRARY, name, reason, where, count);
  }

  /** {@link #exclude} of kind {@value #LIBRARY_EXEMPT}. */
  public ExcludedCalls libraryExempt(
      String name, String reason, Collection<String> where, int count) {
    return exclude(LIBRARY_EXEMPT, name, reason, where, count);
  }

  /** An exclusion of {@code kind} that matches nothing in the code: reported as stale. */
  public ExcludedCalls stale(String kind, String name, String reason) {
    return exclude(kind, name, reason, List.of(), 0);
  }

  /**
   * Adds one exclusion. {@code where} are {@code "<repo-relative path>[:<line>]"} positions with
   * slash separators (backslashes are turned into slashes); duplicates are dropped and the rest
   * sorted by file, then numerically by line. {@code count} is the calls made there and is at least
   * the number of distinct positions; zero positions and a zero count is a stale exclusion.
   */
  public ExcludedCalls exclude(
      String kind, String name, String reason, Collection<String> where, int count) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(where, "where");
    if (!KINDS.contains(kind)) {
      throw new IllegalArgumentException(
          "kind " + kind + " is not one of " + CALL_SITE + ", " + LIBRARY + ", " + LIBRARY_EXEMPT);
    }
    for (Entry e : entries) {
      if (e.kind().equals(kind) && e.name().equals(name)) {
        throw new IllegalArgumentException(kind + " " + name + " is excluded twice");
      }
    }
    Set<String> distinct = new LinkedHashSet<>();
    for (String position : where) {
      distinct.add(position(position));
    }
    if (count < distinct.size()) {
      throw new IllegalArgumentException(
          kind
              + " "
              + name
              + ": count "
              + count
              + " is less than its "
              + distinct.size()
              + " distinct positions");
    }
    List<String> sorted = new ArrayList<>(distinct);
    sorted.sort(ExcludedCalls::positionCompare);
    entries.add(new Entry(kind, name, reason, List.copyOf(sorted), count, count == 0));
    return this;
  }

  private static String position(String position) {
    Objects.requireNonNull(position, "where position");
    String slashed = position.replace('\\', '/');
    if (slashed.isEmpty()
        || slashed.startsWith("/")
        || slashed.matches("^[A-Za-z]:/.*")
        || slashed.equals("..")
        || slashed.startsWith("../")
        || slashed.contains("/../")) {
      throw new IllegalArgumentException(
          "where position " + position + " is not a repository-relative path");
    }
    return slashed.startsWith("./") ? slashed.substring(2) : slashed;
  }

  /** "file:line" by file, then numerically by line — the Go guard's positionLess. */
  static int positionCompare(String a, String b) {
    int ia = a.lastIndexOf(':');
    int ib = b.lastIndexOf(':');
    String fa = ia < 0 ? a : a.substring(0, ia);
    String fb = ib < 0 ? b : b.substring(0, ib);
    int byFile = BYTE_ORDER.compare(fa, fb);
    if (byFile != 0) {
      return byFile;
    }
    String la = ia < 0 ? "" : a.substring(ia + 1);
    String lb = ib < 0 ? "" : b.substring(ib + 1);
    if (la.length() != lb.length()) {
      return Integer.compare(la.length(), lb.length());
    }
    return BYTE_ORDER.compare(la, lb);
  }

  /** The entries in report order: by kind, then name. */
  public List<Entry> entries() {
    List<Entry> sorted = new ArrayList<>(entries);
    sorted.sort(
        Comparator.comparing(Entry::kind, BYTE_ORDER).thenComparing(Entry::name, BYTE_ORDER));
    return sorted;
  }

  /**
   * The report's committed form, byte for byte what the Go guard renders: two-space indent, HTML
   * not escaped, a trailing newline.
   */
  public String render() {
    StringBuilder out = new StringBuilder();
    out.append("{\n");
    out.append("  \"formatVersion\": ").append(FORMAT_VERSION).append(",\n");
    out.append("  \"repository\": ").append(quote(repository)).append(",\n");
    out.append("  \"guard\": \"java\",\n");
    List<Entry> sorted = entries();
    if (sorted.isEmpty()) {
      out.append("  \"excluded\": []\n");
    } else {
      out.append("  \"excluded\": [\n");
      for (int i = 0; i < sorted.size(); i++) {
        Entry e = sorted.get(i);
        out.append("    {\n");
        out.append("      \"kind\": ").append(quote(e.kind())).append(",\n");
        out.append("      \"name\": ").append(quote(e.name())).append(",\n");
        out.append("      \"reason\": ").append(quote(e.reason())).append(",\n");
        if (e.where().isEmpty()) {
          out.append("      \"where\": [],\n");
        } else {
          out.append("      \"where\": [\n");
          for (int w = 0; w < e.where().size(); w++) {
            out.append("        ").append(quote(e.where().get(w)));
            out.append(w + 1 < e.where().size() ? ",\n" : "\n");
          }
          out.append("      ],\n");
        }
        out.append("      \"count\": ").append(e.count()).append(",\n");
        out.append("      \"stale\": ").append(e.stale()).append('\n');
        out.append(i + 1 < sorted.size() ? "    },\n" : "    }\n");
      }
      out.append("  ]\n");
    }
    out.append("}\n");
    return out.toString();
  }

  /**
   * A JSON string as Go's encoding/json writes it with HTML escaping off: {@code \b \f \n \r \t}
   * short, other controls as a six-character {@code u00xx} escape, U+2028/U+2029 escaped, an
   * unpaired surrogate (Go's invalid UTF-8) as a literal U+FFFD.
   */
  static String quote(String s) {
    StringBuilder out = new StringBuilder(s.length() + 2);
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case ' ' -> out.append("\\u2028");
        case ' ' -> out.append("\\u2029");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else if (Character.isHighSurrogate(c)
              && i + 1 < s.length()
              && Character.isLowSurrogate(s.charAt(i + 1))) {
            out.append(c).append(s.charAt(++i));
          } else if (Character.isSurrogate(c)) {
            out.append('�');
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  /** {@link #verify(boolean)} on the global switch, {@link GoldenFiles#updating()}. */
  public void verify() {
    verify(GoldenFiles.updating());
  }

  /**
   * Writes the report to {@value #REPORT_COPY}, then rewrites {@value #COMMITTED} when {@code
   * update}, otherwise fails unless it is committed and equal to this run's report.
   */
  public void verify(boolean update) {
    String actual = render();
    Path copy = root.resolve(REPORT_COPY);
    try {
      Files.createDirectories(copy.getParent());
      Files.writeString(copy, actual, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("writing " + REPORT_COPY, e);
    }
    String failure =
        GoldenFiles.check(root.resolve(COMMITTED), actual, update, UnaryOperator.identity());
    if (failure != null) {
      throw new AssertionError("The excluded-calls report " + COMMITTED + ": " + failure);
    }
  }
}
