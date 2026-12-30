package handbook.common;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * A record of timed call and return events, input to {@link LinChecker}.
 *
 * <p>Each call gets two ticks from one shared counter: one just before the call starts and one just
 * after it returns. Tick order is consistent with real time, so call A "happened before" call B
 * exactly when A's return tick is smaller than B's invocation tick. Each thread appends to its own
 * list, so recording itself adds no contention between threads.
 */
public final class History {
  /**
   * One completed call.
   *
   * @param thread the index of the thread that made the call
   * @param op the description of the operation, as passed to {@link History#record}
   * @param result what the call returned; may be {@code null}
   * @param invoke the tick of the history's logical clock taken just before the call
   * @param respond the tick taken just after the call returned; ticks are not times
   */
  public record Call(int thread, Object op, Object result, long invoke, long respond) {}

  private final AtomicLong clock = new AtomicLong();
  private final List<List<Call>> perThread = new ArrayList<>();

  /**
   * Creates a history for {@code threads} recording threads.
   *
   * @param threads how many threads will record, with indexes {@code 0..threads-1}
   */
  public History(int threads) {
    for (int i = 0; i < threads; i++) {
      perThread.add(new ArrayList<>());
    }
  }

  /**
   * Runs {@code body} as one recorded call by thread {@code thread}.
   *
   * @param thread the caller's index; only that thread may use it
   * @param op a description of the operation, such as a record {@code Enq(3)}
   * @param body performs the real call and returns its result
   * @param <R> the type of the call's result
   * @return the result of {@code body}
   */
  public <R> R record(int thread, Object op, Supplier<R> body) {
    long invoke = clock.incrementAndGet();
    R result = body.get();
    long respond = clock.incrementAndGet();
    perThread.get(thread).add(new Call(thread, op, result, invoke, respond));
    return result;
  }

  /**
   * Returns every call, ordered by invocation tick. Call only after all threads finished.
   *
   * @return a new list of the recorded calls
   */
  public List<Call> calls() {
    List<Call> all = new ArrayList<>();
    perThread.forEach(all::addAll);
    all.sort(Comparator.comparingLong(Call::invoke));
    return all;
  }
}
