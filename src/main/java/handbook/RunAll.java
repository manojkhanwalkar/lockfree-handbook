package handbook;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs every example's {@code Demo} in order, each in its own child JVM, and prints one line per
 * example and a summary. A demo's {@code main} ends with {@code System.exit}, so a child JVM is the
 * only way to drive it without touching the example; it also gives each demo its own time limit and
 * keeps a hung or crashing demo from taking the others down. The process exits non-zero if any demo
 * failed, timed out or could not be started.
 *
 * <p>Run it with {@code java -cp target/classes handbook.RunAll}. The children inherit the {@code
 * handbook.*} system properties, so {@code -Dhandbook.seed=N} and {@code -Dhandbook.threads=N}
 * reach every demo.
 */
public final class RunAll {
  /** How long one demo may run before it is killed and reported as a timeout. */
  static final Duration DEMO_TIMEOUT = Duration.ofSeconds(30);

  private static final int TAIL_LINES = 15;

  /** The examples in order: the package name under {@code handbook}, each with a {@code Demo}. */
  static final List<String> EXAMPLES =
      List.of(
          "ex01_progress",
          "ex02_spsc",
          "ex03_registers",
          "ex04_snapshot",
          "ex05_consensus",
          "ex06_universal_lf",
          "ex07_universal_wf",
          "ex08_counters",
          "ex09_aba",
          "ex10_counting",
          "ex11_treiber",
          "ex12_elimination",
          "ex13_msqueue",
          "ex14_wfqueue",
          "ex15_listset",
          "ex16_hashset",
          "ex17_skiplist",
          "ex18_pqueue",
          "ex19_deque",
          "ex20_scheduler",
          "ex21_hazard",
          "ex22_epoch",
          "ex23_stm",
          "ex24_mcas",
          "ex25_pipeline");

  /** How one demo ended. */
  enum Status {
    /** Exit code 0. */
    PASS,
    /** A non-zero exit code: a failed check or an uncaught exception. */
    FAIL,
    /** Still running when its time limit passed. */
    TIMEOUT,
    /** The child JVM could not be started or waited for. */
    CRASH
  }

  /**
   * One demo's outcome.
   *
   * @param status how it ended
   * @param exitCode the exit code, or -1 when there is none
   * @param tail the last lines of its output
   */
  record Result(Status status, int exitCode, String tail) {}

  /** Runs one demo class and reports how it ended. */
  @FunctionalInterface
  interface Launcher {
    /**
     * Runs one demo.
     *
     * @param mainClass fully qualified class with a {@code main} method
     * @param timeout how long it may run
     * @return its outcome
     * @throws IOException if the child cannot be started
     * @throws InterruptedException if the wait is interrupted
     */
    Result launch(String mainClass, Duration timeout) throws IOException, InterruptedException;
  }

  private RunAll() {}

  /**
   * Runs every example's demo and exits non-zero on any failure. The only place that exits.
   *
   * @param args ignored
   */
  public static void main(String[] args) {
    System.exit(run(System.out, EXAMPLES, RunAll::launchChild, DEMO_TIMEOUT) == 0 ? 0 : 1);
  }

  /**
   * Runs the demos in order and prints one line each, then {@code N passes, M failures}.
   *
   * @param out where the report goes
   * @param examples package names under {@code handbook}, each holding a {@code Demo}
   * @param launcher how a demo is run
   * @param timeout the limit for each demo
   * @return the number of demos that did not pass
   */
  static int run(PrintStream out, List<String> examples, Launcher launcher, Duration timeout) {
    int passes = 0;
    int failures = 0;
    for (String example : examples) {
      long start = System.nanoTime();
      Result result = launch(launcher, "handbook." + example + ".Demo", timeout);
      double seconds = (System.nanoTime() - start) / 1e9;
      out.printf("%-8s %-20s %5.1f s%s%n", result.status(), example, seconds, detail(result));
      if (result.status() == Status.PASS) {
        passes++;
      } else {
        failures++;
        result
            .tail()
            .lines()
            .filter(line -> !line.isEmpty())
            .forEach(l -> out.println("    | " + l));
      }
    }
    out.printf("%d passes, %d failures%n", passes, failures);
    return failures;
  }

  private static String detail(Result result) {
    return switch (result.status()) {
      case PASS -> "";
      case FAIL -> "  (exit code " + result.exitCode() + ")";
      case TIMEOUT -> "  (killed after the time limit)";
      case CRASH -> "  (could not run)";
    };
  }

  private static Result launch(Launcher launcher, String mainClass, Duration timeout) {
    try {
      return launcher.launch(mainClass, timeout);
    } catch (IOException | RuntimeException e) {
      return new Result(Status.CRASH, -1, String.valueOf(e));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Result(Status.CRASH, -1, "interrupted");
    }
  }

  /** Starts {@code java -cp <this classpath> mainClass} with the handbook properties. */
  static Result launchChild(String mainClass, Duration timeout)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    for (String key : System.getProperties().stringPropertyNames()) {
      if (key.startsWith("handbook.")) {
        command.add("-D" + key + "=" + System.getProperty(key));
      }
    }
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(mainClass);
    Path log = Files.createTempFile("runall", ".log");
    try {
      Process child =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(log.toFile())
              .start();
      child.getOutputStream().close();
      boolean exited = child.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
      if (!exited) {
        child.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        return new Result(Status.TIMEOUT, -1, tail(log));
      }
      int code = child.exitValue();
      return new Result(code == 0 ? Status.PASS : Status.FAIL, code, tail(log));
    } finally {
      Files.deleteIfExists(log);
    }
  }

  private static String tail(Path log) throws IOException {
    List<String> lines =
        new String(Files.readAllBytes(log), StandardCharsets.UTF_8).lines().toList();
    return String.join("\n", lines.subList(Math.max(0, lines.size() - TAIL_LINES), lines.size()));
  }
}
