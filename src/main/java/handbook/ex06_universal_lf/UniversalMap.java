package handbook.ex06_universal_lf;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A concurrent sorted map made from a plain {@link TreeMap}: each method is one operation handed to
 * {@link LockFreeUniversal}. Progress and linearization point of every method are those of {@link
 * LockFreeUniversal#apply}: lock-free, and the successful decide on the log.
 *
 * @param <K> the key type, comparable
 * @param <V> the value type
 */
public final class UniversalMap<K extends Comparable<K>, V> {
  private final LockFreeUniversal<TreeMap<K, V>> object = new LockFreeUniversal<>(TreeMap::new);

  /**
   * Associates {@code value} with {@code key}.
   *
   * <p>Progress and linearization point: those of {@link LockFreeUniversal#apply}.
   *
   * @param key the key, not {@code null}
   * @param value the value
   * @return the previous value, or {@code null}
   */
  public V put(K key, V value) {
    Objects.requireNonNull(key, "key");
    return object.apply(m -> m.put(key, value));
  }

  /**
   * Looks up a key.
   *
   * <p>Progress and linearization point: those of {@link LockFreeUniversal#apply}.
   *
   * @param key the key, not {@code null}
   * @return its value, or {@code null}
   */
  public V get(K key) {
    Objects.requireNonNull(key, "key");
    return object.apply(m -> m.get(key));
  }

  /**
   * Removes a key.
   *
   * <p>Progress and linearization point: those of {@link LockFreeUniversal#apply}.
   *
   * @param key the key, not {@code null}
   * @return the removed value, or {@code null}
   */
  public V remove(K key) {
    Objects.requireNonNull(key, "key");
    return object.apply(m -> m.remove(key));
  }

  /**
   * Copies the keys in order. The copy is made on the caller's replica at the operation's log
   * position, so it is a consistent snapshot.
   *
   * <p>Progress and linearization point: those of {@link LockFreeUniversal#apply}.
   *
   * @return the keys, ascending
   */
  public List<K> keys() {
    return object.apply(m -> new ArrayList<>(m.keySet()));
  }
}
