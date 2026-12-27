package handbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.RunAll.Launcher;
import handbook.RunAll.Result;
import handbook.RunAll.Status;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Tests RunAll over stubbed launchers and a few tiny child programs, never the real demos. */
class RunAllTest {
  private static final Duration LIMIT = Duration.ofSeconds(60);
  private static final Duration SHORT = Duration.ofSeconds(1);

  /** Child programs: they end by returning, throwing or sleeping, never by System.exit. */
  public static final class Quiet {
    private Quiet() {}

    public static void main(String[] args) {
      System.out.println("hello from the child");
    }
  }

  /** Throws, so the child JVM exits with code 1. */
  public static final class Throws {
    private Throws() {}

    public static void main(String[] args) {
      System.out.println("child check failed " + Integer.parseInt("not a number"));
    }
  }

  /** Sleeps far longer than any test's limit. */
  public static final class Sleeps {
    private Sleeps() {}

    public static void main(String[] args) throws InterruptedException {
      Thread.sleep(Duration.ofMinutes(5));
    }
  }

  /** Prints its property, to show handbook.* properties reach the child. */
  public static final class Props {
    private Props() {}

    public static void main(String[] args) {
      System.out.println("seed=" + System.getProperty("handbook.seed"));
    }
  }

  /** Prints 40 lines, more than the tail keeps. */
  public static final class Chatty {
    private Chatty() {}

    public static void main(String[] args) {
      for (int i = 0; i < 40; i++) {
        System.out.println("line " + i);
      }
    }
  }

  /** Prints about 8 MB, then a last line; far more than the capture keeps. */
  public static final class Floods {
    private Floods() {}

    public static void main(String[] args) {
      String line = "x".repeat(79);
      for (int i = 0; i < 100_000; i++) {
        System.out.println(line);
      }
      System.out.println("the last line");
    }
  }

  /** Ends with exit code 3. */
  public static final class ExitsThree {
    private ExitsThree() {}

    public static void main(String[] args) {
      System.exit(3);
    }
  }

  private static List<ProcessHandle> childrenRunning(Class<?> program) {
    return ProcessHandle.current()
        .descendants()
        .filter(p -> p.info().commandLine().orElse("").contains(program.getName()))
        .toList();
  }

  private static String report(Launcher launcher, List<String> names, int[] failures) {
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      failures[0] = RunAll.run(out, names, launcher, SHORT);
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  private static Launcher stub(String failing, Result result) {
    return (mainClass, timeout) ->
        mainClass.equals("handbook." + failing + ".Demo") ? result : new Result(Status.PASS, 0, "");
  }

  @Test
  void allPassingDemosAreCountedAndExitCodeIsZero() {
    int[] failures = new int[1];
    String text =
        assertTimeoutPreemptively(
            LIMIT, () -> report(stub("none", null), List.of("exa", "exb", "exc"), failures));
    assertEquals(0, failures[0]);
    assertTrue(text.contains("PASS     exa"), text);
    assertTrue(text.endsWith("3 passes, 0 failures\n"), text);
  }

  @Test
  void failingDemoIsNamedWithExitCodeAndOutput() {
    int[] failures = new int[1];
    String text =
        assertTimeoutPreemptively(
            LIMIT,
            () ->
                report(
                    stub("exb", new Result(Status.FAIL, 1, "check broke\n")),
                    List.of("exa", "exb", "exc"),
                    failures));
    assertEquals(1, failures[0]);
    assertTrue(text.contains("FAIL     exb"), text);
    assertTrue(text.contains("(exit code 1)"), text);
    assertTrue(text.contains("    | check broke"), text);
    assertTrue(text.endsWith("2 passes, 1 failures\n"), text);
  }

  @Test
  void timedOutDemoIsNamed() {
    int[] failures = new int[1];
    String text =
        assertTimeoutPreemptively(
            LIMIT,
            () ->
                report(
                    stub("exc", new Result(Status.TIMEOUT, -1, "")),
                    List.of("exa", "exc"),
                    failures));
    assertEquals(1, failures[0]);
    assertTrue(text.contains("TIMEOUT  exc"), text);
    assertTrue(text.contains("killed after the time limit"), text);
  }

  @Test
  void throwingLauncherIsReportedAsCrashAndRunContinues() {
    int[] failures = new int[1];
    Launcher launcher =
        (mainClass, timeout) -> {
          if (mainClass.contains("exa")) {
            throw new IOException("no such program");
          }
          if (mainClass.contains("exb")) {
            throw new IllegalArgumentException("bad command");
          }
          return new Result(Status.PASS, 0, "");
        };
    String text =
        assertTimeoutPreemptively(
            LIMIT, () -> report(launcher, List.of("exa", "exb", "exc"), failures));
    assertEquals(2, failures[0]);
    assertTrue(text.contains("CRASH    exa"), text);
    assertTrue(text.contains("CRASH    exb"), text);
    assertTrue(text.contains("PASS     exc"), text);
    assertTrue(text.contains("java.io.IOException: no such program"), text);
    assertTrue(text.endsWith("1 passes, 2 failures\n"), text);
  }

  @Test
  void interruptedLaunchIsCrashAndKeepsInterruptFlag() {
    int[] failures = new int[1];
    Launcher launcher =
        (mainClass, timeout) -> {
          throw new InterruptedException("stop");
        };
    String text =
        assertTimeoutPreemptively(
            LIMIT,
            () -> {
              String r = report(launcher, List.of("exa"), failures);
              assertTrue(Thread.interrupted(), "the interrupt flag must be restored");
              return r;
            });
    assertEquals(1, failures[0]);
    assertTrue(text.contains("CRASH    exa"), text);
  }

  @Test
  void theExampleListMatchesTheExampleDirectoriesInOrder() throws IOException {
    List<String> onDisk;
    try (Stream<Path> dirs = Files.list(Path.of("src/main/java/handbook"))) {
      onDisk =
          dirs.map(p -> p.getFileName().toString())
              .filter(n -> n.matches("ex\\d\\d_[a-z0-9_]+"))
              .sorted()
              .toList();
    }
    assertEquals(onDisk, RunAll.EXAMPLES);
    assertEquals(25, RunAll.EXAMPLES.size());
    for (String example : RunAll.EXAMPLES) {
      assertTrue(Files.exists(Path.of("src/main/java/handbook", example, "Demo.java")), example);
    }
  }

  @Test
  void returningChildPasses() {
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild(Quiet.class.getName(), Duration.ofSeconds(30)));
    assertEquals(Status.PASS, r.status());
    assertEquals(0, r.exitCode());
    assertTrue(r.tail().contains("hello from the child"), r.tail());
  }

  @Test
  void throwingChildFailsWithItsOutput() {
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild(Throws.class.getName(), Duration.ofSeconds(30)));
    assertEquals(Status.FAIL, r.status());
    assertEquals(1, r.exitCode());
    assertTrue(r.tail().contains("NumberFormatException"), r.tail());
  }

  @Test
  void sleepingChildIsKilledAtItsLimit() {
    long start = System.nanoTime();
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild(Sleeps.class.getName(), Duration.ofMillis(500)));
    double seconds = (System.nanoTime() - start) / 1e9;
    assertEquals(Status.TIMEOUT, r.status());
    assertEquals(-1, r.exitCode());
    assertTrue(seconds < 5, "the child must be killed at its limit, took " + seconds + " s");
    assertEquals(List.of(), childrenRunning(Sleeps.class), "the killed child must be gone");
  }

  @Test
  void interruptedWaitKillsTheChildAndKeepsTheInterrupt() throws Exception {
    Throwable[] thrown = new Throwable[1];
    boolean[] flag = new boolean[1];
    Thread runner =
        new Thread(() -> {
          try {
            RunAll.launchChild(Sleeps.class.getName(), Duration.ofMinutes(5));
          } catch (Throwable t) {
            thrown[0] = t;
          }
          flag[0] = Thread.currentThread().isInterrupted();
        });
    runner.setDaemon(true);
    runner.start();
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (childrenRunning(Sleeps.class).isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(1, childrenRunning(Sleeps.class).size(), "the child should be running");
    runner.interrupt();
    runner.join(30_000);
    assertTrue(!runner.isAlive(), "the launcher must return after an interrupt");
    assertTrue(thrown[0] instanceof InterruptedException, String.valueOf(thrown[0]));
    assertEquals(List.of(), childrenRunning(Sleeps.class), "no child may be left running");
  }

  @Test
  void runStopsAtAnInterruptAndReportsTheRestAsNotRun() {
    int[] failures = new int[1];
    List<String> launched = new ArrayList<>();
    Launcher launcher =
        (mainClass, timeout) -> {
          launched.add(mainClass);
          throw new InterruptedException("stop");
        };
    String text =
        assertTimeoutPreemptively(
            LIMIT,
            () -> {
              String r = report(launcher, List.of("exa", "exb", "exc"), failures);
              assertTrue(Thread.interrupted(), "the interrupt flag must be restored");
              return r;
            });
    assertEquals(List.of("handbook.exa.Demo"), launched);
    assertEquals(3, failures[0]);
    assertTrue(text.contains("CRASH    exa"), text);
    assertTrue(text.contains("NOT RUN  exb"), text);
    assertTrue(text.contains("NOT RUN  exc"), text);
    assertTrue(text.endsWith("0 passes, 3 failures\n"), text);
  }

  @Test
  void oneFailureCountsOnceWhateverItsTailLength() {
    int[] failures = new int[1];
    String text =
        assertTimeoutPreemptively(
            LIMIT,
            () ->
                report(
                    stub("exb", new Result(Status.FAIL, 3, "first\nsecond\n")),
                    List.of("exa", "exb"),
                    failures));
    assertEquals(1, failures[0]);
    assertTrue(text.contains("(exit code 3)"), text);
    assertTrue(text.contains("    | first\n    | second\n"), text);
    assertTrue(text.endsWith("1 passes, 1 failures\n"), text);
  }

  @Test
  void runPassesItsOwnTimeoutToTheLauncher() {
    int[] failures = new int[1];
    List<Duration> seen = new ArrayList<>();
    Launcher launcher =
        (mainClass, timeout) -> {
          seen.add(timeout);
          return new Result(Status.PASS, 0, "");
        };
    assertTimeoutPreemptively(LIMIT, () -> report(launcher, List.of("exa", "exb"), failures));
    assertEquals(List.of(SHORT, SHORT), seen);
  }

  @Test
  void childsExactExitCodeIsReported() {
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild(ExitsThree.class.getName(), Duration.ofSeconds(30)));
    assertEquals(Status.FAIL, r.status());
    assertEquals(3, r.exitCode());
  }

  @Test
  void floodOfOutputIsCappedAndKeepsTheEnd() {
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild(Floods.class.getName(), Duration.ofSeconds(30)));
    assertEquals(Status.PASS, r.status());
    assertTrue(r.tail().startsWith("(output truncated: "), r.tail());
    assertTrue(r.tail().endsWith("the last line"), r.tail());
    assertTrue(r.tail().length() < RunAll.CAPTURE_BYTES, "tail length " + r.tail().length());
  }

  @Test
  void handbookPropertiesReachTheChild() {
    String old = System.getProperty("handbook.seed");
    System.setProperty("handbook.seed", "4242");
    try {
      Result r =
          assertTimeoutPreemptively(
              LIMIT, () -> RunAll.launchChild(Props.class.getName(), Duration.ofSeconds(30)));
      assertEquals(Status.PASS, r.status());
      assertTrue(r.tail().contains("seed=4242"), r.tail());
    } finally {
      if (old == null) {
        System.clearProperty("handbook.seed");
      } else {
        System.setProperty("handbook.seed", old);
      }
    }
  }

  @Test
  void onlyTheLastFifteenLinesOfOutputAreKept() {
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild(Chatty.class.getName(), Duration.ofSeconds(30)));
    assertEquals(15L, r.tail().lines().count(), r.tail());
    assertTrue(r.tail().startsWith("line 25"), r.tail());
    assertTrue(r.tail().endsWith("line 39"), r.tail());
  }

  @Test
  void missingMainClassFailsInTheChild() {
    Result r =
        assertTimeoutPreemptively(
            LIMIT, () -> RunAll.launchChild("handbook.NoSuchDemo", Duration.ofSeconds(30)));
    assertEquals(Status.FAIL, r.status());
    assertTrue(r.tail().contains("NoSuchDemo"), r.tail());
  }

  @Test
  void theReportListsExamplesInTheOrderGiven() {
    int[] failures = new int[1];
    List<String> order = new ArrayList<>();
    Launcher launcher =
        (mainClass, timeout) -> {
          order.add(mainClass);
          return new Result(Status.PASS, 0, "");
        };
    assertTimeoutPreemptively(LIMIT, () -> report(launcher, List.of("exb", "exa"), failures));
    assertEquals(List.of("handbook.exb.Demo", "handbook.exa.Demo"), order);
  }
}
