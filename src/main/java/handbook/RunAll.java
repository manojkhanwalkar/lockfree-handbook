package handbook;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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

  /** How much of a demo's output is kept; older output is dropped. */
  static final int CAPTURE_BYTES = 64 * 1024;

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
   * @return the number of demos that did not pass; once the thread is interrupted the remaining
   *     demos are reported as not run and count as not passed
   */
  static int run(PrintStream out, List<String> examples, Launcher launcher, Duration timeout) {
    int passes = 0;
    int failures = 0;
    boolean stopped = false;
    for (String example : examples) {
      if (stopped || Thread.currentThread().isInterrupted()) {
        stopped = true;
        failures++;
        out.printf("%-8s %-20s%s%n", "NOT RUN", example, "  (interrupted)");
        continue;
      }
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

  /**
   * Starts {@code java -cp <this classpath> mainClass} with the handbook properties. The child
   * never outlives this call: it is killed on a timeout, and also when the wait is interrupted or
   * fails. Only the child is killed: a process the child itself started is not (no demo starts
   * one). Its output is read by a thread that keeps only the last {@value #CAPTURE_BYTES} bytes.
   *
   * @param mainClass the fully qualified name of the class to run
   * @param timeout the longest to wait for the child to exit, to millisecond precision
   * @return the status (PASS for exit code 0, FAIL for any other code, TIMEOUT with code -1) and
   *     the last part of the child's output
   * @throws IOException if the child cannot be started or its input cannot be closed
   * @throws InterruptedException if the caller is interrupted while waiting
   */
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
    Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
    Capture capture = new Capture(child.getInputStream());
    try {
      child.getOutputStream().close();
      capture.start();
      boolean exited = child.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
      if (!exited) {
        killAndWait(child);
        return new Result(Status.TIMEOUT, -1, capture.tail());
      }
      int code = child.exitValue();
      return new Result(code == 0 ? Status.PASS : Status.FAIL, code, capture.tail());
    } finally {
      if (child.isAlive()) {
        killAndWait(child);
      }
    }
  }

  /** Kills the child and waits for it, keeping any interrupt for the caller. */
  private static void killAndWait(Process child) {
    child.destroyForcibly();
    boolean interrupted = false;
    try {
      while (true) {
        try {
          child.waitFor(10, TimeUnit.SECONDS);
          return;
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Reads a child's output on a daemon thread and keeps only the last bytes of it. */
  private static final class Capture implements Runnable {
    private final InputStream in;
    private final Thread thread = new Thread(this, "runall-capture");
    private final byte[] ring = new byte[CAPTURE_BYTES];
    private long total;

    Capture(InputStream in) {
      this.in = in;
      thread.setDaemon(true);
    }

    void start() {
      thread.start();
    }

    @Override
    public void run() {
      byte[] chunk = new byte[8192];
      try {
        for (int n = in.read(chunk); n >= 0; n = in.read(chunk)) {
          synchronized (this) {
            for (int i = 0; i < n; i++) {
              ring[(int) (total++ % ring.length)] = chunk[i];
            }
          }
        }
      } catch (IOException e) {
        // The pipe closed because the child was killed; what was read is the output.
      }
    }

    /** The last lines of the output, with a note first when the beginning was dropped. */
    String tail() {
      try {
        thread.join(5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      byte[] bytes;
      long dropped;
      synchronized (this) {
        int size = (int) Math.min(total, ring.length);
        bytes = new byte[size];
        int from = (int) ((total - size) % ring.length);
        for (int i = 0; i < size; i++) {
          bytes[i] = ring[(from + i) % ring.length];
        }
        dropped = total - size;
      }
      List<String> lines = new String(bytes, StandardCharsets.UTF_8).lines().toList();
      String last =
          String.join("\n", lines.subList(Math.max(0, lines.size() - TAIL_LINES), lines.size()));
      return dropped == 0
          ? last
          : "(output truncated: " + dropped + " earlier bytes dropped)\n" + last;
    }
  }
}
