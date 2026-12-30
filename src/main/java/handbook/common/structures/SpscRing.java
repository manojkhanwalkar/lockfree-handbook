package handbook.common.structures;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A bounded queue for exactly one producer thread and exactly one consumer thread. Wait-free.
 *
 * <p>Taught by example 2 ({@code docs/ex02_spsc.md}); reused by example 25.
 *
 * <p>The idea: only the producer ever writes {@link #tail}, and only the consumer ever writes
 * {@link #head}. Because each index has a single writer, no compare-and-set is needed anywhere:
 * every operation is a few reads and one write, so it finishes in a bounded number of its own steps
 * whatever the other thread is doing.
 *
 * <pre>
 *   slots:  [ . ][ C ][ C ][ C ][ . ][ . ]      C = item waiting to be polled
 *                 ^head        ^tail            . = free slot
 *   offer: store item at slots[tail % n], then publish tail + 1
 *   poll : read item at slots[head % n], clear it, then publish head + 1
 * </pre>
 *
 * <p>Indices are {@code long} and only ever grow, so they cannot wrap in practice (2^63 offers). A
 * slot is found with {@code index & mask}. {@code tail - head} is the number of items inside.
 *
 * <p>Two memory-ordering flavours are offered, chosen by {@link Ordering}:
 *
 * <ul>
 *   <li>{@link Ordering#VOLATILE}: the owner reads its own index plainly, publishes it with a
 *       volatile write, and reads the other side's index with a volatile read.
 *   <li>{@link Ordering#ACQUIRE_RELEASE}: the owner reads its own index plainly, publishes it with
 *       a release write, and reads the other side's index with an acquire read. This is the weakest
 *       ordering that still moves every item across intact, once and in order. The only place in
 *       the handbook that uses it.
 * </ul>
 *
 * <p><b>What the weaker flavour gives up.</b> With {@code VOLATILE} the ring is linearizable. With
 * {@code ACQUIRE_RELEASE} it is not quite: a side's own index write may still be on its way to the
 * other side when that side goes on to read the other index. So {@code offer} may report full, and
 * {@code poll} empty, although the other side's last call had already returned. In a ring of two
 * holding one item, two offers and two polls that overlap can see the second offer refused
 * <em>and</em> the second poll find nothing, which no order of the four calls explains. No item is
 * lost or reordered, and a caller that simply tries again later never notices.
 *
 * <p>Misuse (two producers or two consumers) silently corrupts a ring. {@code checkOwners} mode
 * records the first producer and consumer thread and throws {@link IllegalStateException} if a
 * different thread calls in.
 *
 * @param <T> the element type; elements are never {@code null}
 */
public final class SpscRing<T> {

  /** The memory-ordering flavour of the index accesses. */
  public enum Ordering {
    /** Volatile write of the owner's index and volatile read of the other side's index. */
    VOLATILE,
    /** Release writes and acquire reads, with plain reads of the owner's own index. */
    ACQUIRE_RELEASE
  }

  private static final VarHandle HEAD;
  private static final VarHandle TAIL;

  static {
    try {
      MethodHandles.Lookup lookup = MethodHandles.lookup();
      HEAD = lookup.findVarHandle(SpscRing.class, "head", long.class);
      TAIL = lookup.findVarHandle(SpscRing.class, "tail", long.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /**
   * Item storage. Plain (non-volatile) on purpose: an item is made visible by the index write that
   * follows it, not by the array write itself. Written by the producer, cleared by the consumer.
   */
  private final Object[] slots;

  /** {@code capacity - 1}; capacity is a power of two, so {@code index & mask} is the slot. */
  private final int mask;

  /** Whether index accesses use acquire/release rather than volatile. Fixed at construction. */
  private final boolean acquireRelease;

  /** Non-null in {@code checkOwners} mode: remembers which threads own each side. */
  private final OwnerGuard guard;

  /**
   * Count of items ever polled. Written only by the consumer (always through {@link #HEAD}); read
   * by the producer to learn whether there is room. Accessed only through the VarHandle or by the
   * consumer's plain read of its own value.
   */
  @SuppressWarnings("unused") // written through HEAD; plain reads by the owner only
  private long head;

  /**
   * Count of items ever offered. Written only by the producer (through {@link #TAIL}); read by the
   * consumer to learn whether there is anything to take.
   */
  @SuppressWarnings("unused") // written through TAIL; plain reads by the owner only
  private long tail;

  /**
   * Creates a ring without owner checking.
   *
   * @param capacity the number of slots; must be a positive power of two
   * @param ordering the memory-ordering flavour
   * @throws IllegalArgumentException if {@code capacity} is not a positive power of two
   */
  public SpscRing(int capacity, Ordering ordering) {
    this(capacity, ordering, false);
  }

  /**
   * Creates a ring.
   *
   * @param capacity the number of slots; must be a positive power of two
   * @param ordering the memory-ordering flavour
   * @param checkOwners if true, enforce one producer thread and one consumer thread
   * @throws IllegalArgumentException if {@code capacity} is not a positive power of two
   */
  public SpscRing(int capacity, Ordering ordering, boolean checkOwners) {
    if (capacity <= 0 || (capacity & (capacity - 1)) != 0) {
      throw new IllegalArgumentException("capacity must be a positive power of two: " + capacity);
    }
    this.slots = new Object[capacity];
    this.mask = capacity - 1;
    this.acquireRelease = Objects.requireNonNull(ordering, "ordering") == Ordering.ACQUIRE_RELEASE;
    this.guard = checkOwners ? new OwnerGuard() : null;
  }

  /**
   * Adds an item if there is room. Call from the one producer thread only.
   *
   * <p>Progress: wait-free. There is no loop and no retry; it runs the same few steps whatever the
   * consumer does. Linearization point: the write of {@code tail} when it returns {@code true};
   * when it returns {@code false} (full), the read of {@code head} that showed no room. With {@link
   * Ordering#ACQUIRE_RELEASE} a {@code false} can be out of date (see the class comment). Why it
   * holds: only this thread writes {@code tail}, so no one can invalidate the room check between
   * the read and the write (the consumer can only make more room).
   *
   * @param item the item to add; must not be {@code null}
   * @return {@code true} if added, {@code false} if the ring was full
   * @throws NullPointerException if {@code item} is {@code null}
   * @throws IllegalStateException in {@code checkOwners} mode, if called from a second thread
   */
  public boolean offer(T item) {
    Objects.requireNonNull(item, "item");
    if (guard != null) {
      guard.checkProducer();
    }
    // Our own index: we are its only writer, so a plain read always sees our latest write.
    long t = tail;
    // The consumer's index: read it to learn how much room is free. The acquire (or volatile) read
    // pairs with the consumer's release write of head, so that if we see its new head we also see
    // that it finished clearing the slot it freed. Without that, we could overwrite a slot the
    // consumer is still reading.
    long h = acquireRelease ? (long) HEAD.getAcquire(this) : (long) HEAD.getVolatile(this);
    // LINEARIZATION POINT (full result): the read of head just above.
    if (t - h >= slots.length) {
      // Full. No retry: the caller decides whether to spin, drop or back off. A stale head can only
      // be too small (the consumer only moves it forward), so "full" may be briefly pessimistic but
      // never wrong in the dangerous direction.
      return false;
    }
    // Store the item with a plain write. It is not visible to the consumer yet: the consumer only
    // looks at slots below tail, and tail has not moved.
    slots[(int) (t & mask)] = item;
    // Publish. The release (or volatile) write of tail orders the slot write above before it, so a
    // consumer that sees the new tail is guaranteed to see the item. This is the happens-before
    // edge that carries the item between threads.
    // LINEARIZATION POINT: the item is in the queue once this write happens.
    if (acquireRelease) {
      TAIL.setRelease(this, t + 1);
    } else {
      TAIL.setVolatile(this, t + 1);
    }
    return true;
  }

  /**
   * Removes the oldest item if there is one. Call from the one consumer thread only.
   *
   * <p>Progress: wait-free. There is no loop and no retry. Linearization point: the write of {@code
   * head} when it returns an item; when it returns {@code null} (empty), the read of {@code tail}
   * that showed nothing new. With {@link Ordering#ACQUIRE_RELEASE} a {@code null} can be out of
   * date (see the class comment). Why it holds: only this thread writes {@code head}, and the
   * producer can only add items, so an item seen once stays until we take it.
   *
   * @return the oldest item, or {@code null} if the ring was empty
   * @throws IllegalStateException in {@code checkOwners} mode, if called from a second thread
   */
  @SuppressWarnings("unchecked") // slots holds only T, written by offer(T)
  public T poll() {
    if (guard != null) {
      guard.checkConsumer();
    }
    // Our own index: plain read, we are its only writer.
    long h = head;
    // The producer's index. The acquire (or volatile) read pairs with the producer's release write
    // of tail: seeing tail > h means the item in slot h was fully written before we look at it.
    long t = acquireRelease ? (long) TAIL.getAcquire(this) : (long) TAIL.getVolatile(this);
    // LINEARIZATION POINT (empty result): the read of tail just above.
    if (h == t) {
      // Empty. Nothing to retry: a stale tail can only be too small, so the answer is at worst
      // "empty a moment ago".
      return null;
    }
    int slot = (int) (h & mask);
    // Plain read of the item: safe because the acquire read above ordered it after the producer's
    // store.
    T item = (T) slots[slot];
    // Clear the slot so the ring does not keep the item alive (a memory leak otherwise) and so a
    // bug that re-reads a slot shows up as null. Done before publishing head: afterwards the
    // producer may reuse the slot at any moment.
    slots[slot] = null;
    // Publish the freed slot. The release (or volatile) write orders our read and clear above
    // before it, so the producer cannot overwrite the slot while we still use it.
    // LINEARIZATION POINT: the item has left the queue once this write happens.
    if (acquireRelease) {
      HEAD.setRelease(this, h + 1);
    } else {
      HEAD.setVolatile(this, h + 1);
    }
    return item;
  }

  /**
   * Returns the number of slots.
   *
   * <p>Progress: wait-free (a constant). Linearization point: none; the value never changes.
   *
   * @return the capacity given at construction
   */
  public int capacity() {
    return slots.length;
  }

  /**
   * Returns the memory-ordering flavour in use.
   *
   * <p>Progress: wait-free (a constant). Linearization point: none; the value never changes.
   *
   * @return the ordering given at construction
   */
  public Ordering ordering() {
    return acquireRelease ? Ordering.ACQUIRE_RELEASE : Ordering.VOLATILE;
  }

  /**
   * Remembers the first producer and consumer thread and rejects any other. Used only in {@code
   * checkOwners} mode; the check is itself a compare-and-set, so two racing "first" callers cannot
   * both win.
   */
  private static final class OwnerGuard {
    private final AtomicReference<Thread> producer = new AtomicReference<>();
    private final AtomicReference<Thread> consumer = new AtomicReference<>();

    void checkProducer() {
      check(producer, "producer");
    }

    void checkConsumer() {
      check(consumer, "consumer");
    }

    private static void check(AtomicReference<Thread> owner, String role) {
      Thread me = Thread.currentThread();
      Thread current = owner.get();
      if (current == me) {
        // Every call after the first ends here: one read. A CAS on each call would cost far more
        // than the ring's own work, even when it fails.
        return;
      }
      // Try to claim the role. Only one thread can succeed; everyone else reads the winner below.
      owner.compareAndSet(null, me);
      current = owner.get();
      if (current != me) {
        throw new IllegalStateException(
            "SpscRing has one " + role + ", but " + me + " is not " + current);
      }
    }
  }
}
