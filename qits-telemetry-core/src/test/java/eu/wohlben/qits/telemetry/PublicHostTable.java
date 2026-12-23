package eu.wohlben.qits.telemetry;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;

/** The lines of testdata/public-hosts.tsv, the table qits-integrations-golib tests too. */
final class PublicHostTable {

  static final String DOMAIN = "example.org";

  private PublicHostTable() {}

  /** Run {@code check} on every line of {@code kind}. */
  static void check(String kind, UnaryOperator<String> check) throws Exception {
    List<String[]> lines =
        Files.readAllLines(Path.of("../testdata/public-hosts.tsv")).stream()
            .filter(line -> !line.startsWith("#"))
            .map(line -> line.split("\t", -1))
            .filter(cells -> cells[0].equals(kind))
            .toList();
    assertFalse(lines.isEmpty(), "no line of kind " + kind);
    assertAll(
        lines.stream()
            .map(
                cells ->
                    () -> assertEquals(cells[2], check.apply(cells[1]), kind + " " + cells[1])));
  }
}
