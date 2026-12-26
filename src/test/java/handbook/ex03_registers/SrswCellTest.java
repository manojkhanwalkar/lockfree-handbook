package handbook.ex03_registers;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SrswCellTest {
  private static final Duration LIMIT = Duration.ofSeconds(20);

  /** Runs {@code body} on a fresh thread and returns what it threw (null if nothing). */
  private static Throwable onOtherThread(Runnable body) {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread t =
        new Thread(() -> {
          try {
            body.run();
          } catch (Throwable e) {
            thrown.set(e);
          }
        });
    t.setDaemon(true);
    t.start();
    assertTimeoutPreemptively(LIMIT, () -> t.join());
    return thrown.get();
  }

  @Test
  void readReturnsInitialThenLatestWrite() {
    SrswCell<String> cell = new SrswCell<>("a", true);
    assertEquals("a", cell.read());
    cell.write("b");
    cell.write("c");
    assertEquals("c", cell.read());
  }

  @Test
  void secondWriterThreadIsRejected() {
    SrswCell<Integer> cell = new SrswCell<>(0, true);
    cell.write(1); // this thread becomes the writer
    Throwable thrown = onOtherThread(() -> cell.write(2));
    assertEquals(IllegalStateException.class, thrown.getClass());
    assertEquals(1, cell.read(), "the rejected write must not have been stored");
  }

  @Test
  void secondReaderThreadIsRejected() {
    SrswCell<Integer> cell = new SrswCell<>(0, true);
    cell.read(); // this thread becomes the reader
    Throwable thrown = onOtherThread(cell::read);
    assertEquals(IllegalStateException.class, thrown.getClass());
  }

  @Test
  void readerAndWriterMayBeDifferentThreads() {
    SrswCell<Integer> cell = new SrswCell<>(0, true);
    cell.write(5); // this thread is the writer
    assertEquals(null, onOtherThread(cell::read), "a different thread may be the reader");
  }

  @Test
  void checkingCanBeSwitchedOff() {
    SrswCell<Integer> cell = new SrswCell<>(0, false);
    cell.write(1);
    assertEquals(null, onOtherThread(() -> cell.write(2)));
    assertDoesNotThrow(cell::read);
    assertEquals(2, cell.read());
  }
}
