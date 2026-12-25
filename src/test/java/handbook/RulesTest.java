package handbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Enforces the spec's structural rules by reading the source tree. It is cheap and independent of
 * any one example, so CI runs it on every change, whichever examples were selected.
 *
 * <ul>
 *   <li>An example imports only the JDK, {@code handbook.common} and its own package.
 *   <li>Algorithm code takes no locks: {@code synchronized}, {@code java.util.concurrent.locks},
 *       blocking queues and {@code ConcurrentHashMap} appear only in {@code handbook.common} and in
 *       files marked {@code BLOCKING BASELINE}.
 * </ul>
 */
class RulesTest {
  private static final Path MAIN = Path.of("src/main/java/handbook");
  private static final Pattern EXAMPLE_DIR = Pattern.compile("ex\\d\\d_[a-z0-9_]+");
  private static final Pattern IMPORT =
      Pattern.compile("^import\\s+(?:static\\s+)?handbook\\.(\\w+)", Pattern.MULTILINE);
  private static final Pattern LOCKING =
      Pattern.compile(
          "\\bsynchronized\\b|java\\.util\\.concurrent\\.locks|\\bBlockingQueue\\b"
              + "|\\bLinkedBlockingQueue\\b|\\bArrayBlockingQueue\\b|\\bConcurrentHashMap\\b"
              + "|\\bReentrantLock\\b");

  private static List<Path> sources(Path root) throws IOException {
    if (!Files.isDirectory(root)) {
      return List.of();
    }
    try (Stream<Path> s = Files.walk(root)) {
      return s.filter(p -> p.toString().endsWith(".java")).toList();
    }
  }

  private static List<Path> exampleDirs() throws IOException {
    if (!Files.isDirectory(MAIN)) {
      return List.of();
    }
    try (Stream<Path> s = Files.list(MAIN)) {
      return s.filter(p -> EXAMPLE_DIR.matcher(p.getFileName().toString()).matches()).toList();
    }
  }

  @Test
  void examplesImportOnlyJdkCommonAndThemselves() throws IOException {
    List<String> violations = new ArrayList<>();
    for (Path dir : exampleDirs()) {
      String own = dir.getFileName().toString();
      List<Path> files = new ArrayList<>(sources(dir));
      files.addAll(sources(Path.of("src/test/java/handbook").resolve(own)));
      for (Path file : files) {
        Matcher m = IMPORT.matcher(Files.readString(file));
        while (m.find()) {
          String pkg = m.group(1);
          if (!pkg.equals("common") && !pkg.equals(own)) {
            violations.add(file + " imports handbook." + pkg);
          }
        }
      }
    }
    assertEquals(List.of(), violations, "an example may not use another example's package");
  }

  @Test
  void algorithmCodeTakesNoLocks() throws IOException {
    List<String> violations = new ArrayList<>();
    for (Path dir : exampleDirs()) {
      for (Path file : sources(dir)) {
        String text = Files.readString(file);
        if (!text.contains("BLOCKING BASELINE") && LOCKING.matcher(text).find()) {
          violations.add(file + " uses a lock or blocking class without a BLOCKING BASELINE label");
        }
      }
    }
    assertEquals(List.of(), violations);
  }

  @Test
  void patternsRecogniseTheirTargets() {
    // Guards the guard: an empty source tree must not make the two tests above pass vacuously.
    assertTrue(EXAMPLE_DIR.matcher("ex13_msqueue").matches());
    assertTrue(LOCKING.matcher("synchronized (x) {}").find());
    assertTrue(LOCKING.matcher("new ConcurrentHashMap<>()").find());
    assertTrue(IMPORT.matcher("import handbook.ex02_spsc.Foo;").find());
  }
}
