package handbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 *   <li>An example refers only to the JDK, {@code handbook.common} and its own package, by import
 *       or by fully qualified name, and each file's {@code package} matches its directory.
 *   <li>Algorithm code takes no locks: {@code synchronized}, {@code java.util.concurrent.locks},
 *       blocking queues, latches, semaphores and {@code ConcurrentHashMap} appear only in {@code
 *       handbook.common} and in files with a comment line starting {@code BLOCKING BASELINE:}.
 * </ul>
 */
class RulesTest {
  private static final Path MAIN = Path.of("src/main/java/handbook");
  private static final Pattern EXAMPLE_DIR = Pattern.compile("ex\\d\\d_[a-z0-9_]+");

  /** Any mention of another example's package, as an import or inline. */
  private static final Pattern EXAMPLE_REF =
      Pattern.compile("\\bhandbook\\.(ex\\d\\d_[a-z0-9_]+)\\b");

  private static final Pattern PACKAGE =
      Pattern.compile("^package\\s+handbook\\.(\\w+)", Pattern.MULTILINE);
  private static final Pattern BASELINE_MARKER =
      Pattern.compile("^\\s*(?://|\\*)\\s*BLOCKING BASELINE:", Pattern.MULTILINE);
  private static final Pattern LOCKING =
      Pattern.compile(
          "\\bsynchronized\\b|java\\.util\\.concurrent\\.locks|\\bBlockingQueue\\b"
              + "|\\bLinkedBlockingQueue\\b|\\bArrayBlockingQueue\\b|\\bConcurrentHashMap\\b"
              + "|\\bReentrantLock\\b|\\bStampedLock\\b|\\bSemaphore\\b|\\bCountDownLatch\\b"
              + "|\\bCyclicBarrier\\b|\\.wait\\(|\\.notify(?:All)?\\(|Collections\\.synchronized");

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
        String text = Files.readString(file);
        Matcher m = EXAMPLE_REF.matcher(text);
        while (m.find()) {
          if (!m.group(1).equals(own)) {
            violations.add(file + " refers to handbook." + m.group(1));
          }
        }
        Matcher pkg = PACKAGE.matcher(text);
        if (pkg.find() && !pkg.group(1).equals(own)) {
          violations.add(file + " declares package handbook." + pkg.group(1) + " in " + own);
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
        if (!BASELINE_MARKER.matcher(text).find() && LOCKING.matcher(text).find()) {
          violations.add(
              file + " uses a lock or blocking class without a 'BLOCKING BASELINE:' comment");
        }
      }
    }
    assertEquals(List.of(), violations);
  }

  @Test
  void patternsRecogniseTheirTargets() {
    assertTrue(EXAMPLE_DIR.matcher("ex13_msqueue").matches());
    assertTrue(LOCKING.matcher("synchronized (x) {}").find());
    assertTrue(LOCKING.matcher("new ConcurrentHashMap<>()").find());
    assertTrue(LOCKING.matcher("new Semaphore(1)").find());
    assertTrue(LOCKING.matcher("lock.wait(5)").find());
    assertTrue(EXAMPLE_REF.matcher("import handbook.ex02_spsc.Foo;").find());
    assertTrue(EXAMPLE_REF.matcher("var q = new handbook.ex11_treiber.Stack<>();").find());
    assertTrue(BASELINE_MARKER.matcher("// BLOCKING BASELINE: a lock, for contrast").find());
    assertFalse(BASELINE_MARKER.matcher("// compare with the BLOCKING BASELINE").find());
    assertTrue(PACKAGE.matcher("package handbook.ex13_msqueue;").find());
  }

  @Test
  void sourceTreeIsFoundSoTheRulesAreNotVacuous() {
    // A wrong working directory would make both rules pass over zero files.
    assertTrue(Files.isDirectory(MAIN), "run tests from the project root");
    assertTrue(Files.isDirectory(Path.of("src/test/java/handbook/common")));
  }
}
