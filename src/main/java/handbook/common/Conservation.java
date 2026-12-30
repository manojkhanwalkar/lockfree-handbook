package handbook.common;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks "items out + items left = items in" with no duplicates and no losses.
 *
 * <p>Producers call {@link #in(Object)} for each item they insert; consumers call {@link
 * #out(Object)} for each item they remove. After all threads finish, {@link #check(Collection)} is
 * given whatever remains in the structure. Items must be distinct, so tests insert unique values.
 * The harness uses a concurrent map and may block.
 *
 * @param <T> the item type; items are matched with {@code equals} and may not be null
 */
public final class Conservation<T> {
  private final Map<T, AtomicInteger> balance = new ConcurrentHashMap<>();

  /**
   * Records that an item was inserted. Call it before the insert so a fast consumer is safe.
   *
   * @param item the item about to be inserted
   */
  public void in(T item) {
    balance.computeIfAbsent(item, k -> new AtomicInteger()).incrementAndGet();
  }

  /**
   * Records that an item was removed.
   *
   * @param item the item that was removed
   */
  public void out(T item) {
    balance.computeIfAbsent(item, k -> new AtomicInteger()).decrementAndGet();
  }

  /**
   * Verifies the books balance.
   *
   * @param leftover what is still inside the structure, drained by the caller
   * @throws AssertionError listing duplicates (removed or left more than once) and losses
   */
  public void check(Collection<T> leftover) {
    for (T item : leftover) {
      balance.computeIfAbsent(item, k -> new AtomicInteger()).decrementAndGet();
    }
    List<String> problems = new ArrayList<>();
    balance.forEach((item, count) -> {
      if (count.get() > 0) {
        problems.add("lost: " + item);
      } else if (count.get() < 0) {
        problems.add("duplicated or invented: " + item);
      }
    });
    if (!problems.isEmpty()) {
      throw new AssertionError(
          problems.size() + " conservation problems, first: " + problems.get(0));
    }
  }
}
