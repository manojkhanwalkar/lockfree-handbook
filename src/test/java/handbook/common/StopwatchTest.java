package handbook.common;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StopwatchTest {
  @Test
  void formatLabelsTheNumberAsIndicativeOnly() {
    String line = Stopwatch.format("demo", 1_000, 1_000_000_000L);
    assertTrue(line.startsWith("demo: 1,000 ops/s"), line);
    assertTrue(line.contains("indicative only, not a benchmark"));
  }

  @Test
  void reportPrintsWithoutFailing() {
    new Stopwatch().report("demo", 10);
  }
}
