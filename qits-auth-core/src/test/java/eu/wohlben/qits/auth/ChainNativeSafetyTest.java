package eu.wohlben.qits.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.http.ChainContext;
import eu.wohlben.qits.trust.PlatformTrust;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A consuming service's native build initialises this library's classes at build time, so a
 * {@link Random} — {@code SecureRandom} included — held in a static field lands in the image heap
 * and fails that build ({@code UnsupportedFeatureException: Detected an instance of
 * Random/SplittableRandom class in the image heap}). The library's own CI builds no native image,
 * so this is the guard (qits-2698: {@code ChainRule} shipped one in 2026.1126.151431).
 *
 * <p>It reads every main class of qits-auth-core, qits-http-core and qits-trust-core (qits-2757:
 * {@code PlatformTrust} ends up in native services), not only the chain ones.
 */
class ChainNativeSafetyTest {

  @Test
  void noMainClassHoldsARandomInAStaticField() throws Exception {
    List<String> offenders = new ArrayList<>();
    List<String> scanned = new ArrayList<>();
    for (Class<?> anchor : List.of(ChainRule.class, ChainContext.class, PlatformTrust.class)) {
      for (String name : classNames(anchor)) {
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
    assertTrue(scanned.contains(ChainRule.class.getName()), "ChainRule was not scanned");
    assertTrue(scanned.contains(ChainContext.class.getName()), "ChainContext was not scanned");
    assertTrue(scanned.contains(PlatformTrust.class.getName()), "PlatformTrust was not scanned");
    assertTrue(
        scanned.contains(WorkloadPrincipal.class.getName()), "WorkloadPrincipal was not scanned");
    assertEquals(List.of(), offenders, "a static Random breaks every consumer's native build");
  }

  /**
   * Every class in the module {@code anchor} comes from, read from a classes directory or from the
   * module's jar: a reactor build that stops at {@code test} sees the sibling's {@code
   * target/classes}, one that runs {@code verify} (CI) sees its packaged jar.
   */
  private static List<String> classNames(Class<?> anchor) throws Exception {
    Path location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    List<String> entries = new ArrayList<>();
    if (Files.isDirectory(location)) {
      try (Stream<Path> files = Files.walk(location)) {
        files
            .filter(Files::isRegularFile)
            .map(f -> location.relativize(f).toString().replace(java.io.File.separatorChar, '/'))
            .forEach(entries::add);
      }
    } else {
      try (JarFile jar = new JarFile(location.toFile())) {
        jar.stream().map(JarEntry::getName).forEach(entries::add);
      }
    }
    return entries.stream()
        .filter(e -> e.endsWith(".class"))
        .filter(e -> !e.startsWith("META-INF/"))
        .filter(e -> !e.endsWith("module-info.class") && !e.endsWith("package-info.class"))
        .map(e -> e.substring(0, e.length() - ".class".length()).replace('/', '.'))
        .toList();
  }
}
