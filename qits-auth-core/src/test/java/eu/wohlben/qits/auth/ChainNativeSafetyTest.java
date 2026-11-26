package eu.wohlben.qits.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import eu.wohlben.qits.http.ChainContext;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A consuming service's native build initialises this library's classes at build time, so a
 * {@link Random} — {@code SecureRandom} included — held in a static field lands in the image heap
 * and fails that build ({@code UnsupportedFeatureException: Detected an instance of
 * Random/SplittableRandom class in the image heap}). The library's own CI builds no native image,
 * so this is the guard (qits-2698: {@code ChainRule} shipped one in 2026.1126.151431).
 *
 * <p>It reads every main class of qits-auth-core and qits-http-core, not only the chain ones.
 */
class ChainNativeSafetyTest {

  @Test
  void noMainClassHoldsARandomInAStaticField() throws Exception {
    List<String> offenders = new ArrayList<>();
    List<String> scanned = new ArrayList<>();
    for (Class<?> anchor : List.of(ChainRule.class, ChainContext.class)) {
      Path root = classesRoot(anchor);
      try (Stream<Path> files = Files.walk(root)) {
        for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
          String name =
              root.relativize(file).toString().replace(java.io.File.separatorChar, '.');
          name = name.substring(0, name.length() - ".class".length());
          if (name.endsWith("module-info") || name.endsWith("package-info")) {
            continue;
          }
          Class<?> type = Class.forName(name, false, anchor.getClassLoader());
          scanned.add(name);
          for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                && Random.class.isAssignableFrom(field.getType())) {
              offenders.add(name + "." + field.getName());
            }
          }
        }
      }
    }
    assertFalse(scanned.isEmpty(), "nothing was scanned");
    assertEquals(List.of(), offenders, "a static Random breaks every consumer's native build");
  }

  private static Path classesRoot(Class<?> anchor) throws URISyntaxException {
    Path location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    if (!Files.isDirectory(location)) {
      throw new IllegalStateException(
          anchor.getName() + " is not read from a classes directory: " + location);
    }
    return location;
  }
}
