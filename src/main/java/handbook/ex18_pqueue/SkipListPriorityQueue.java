package handbook.ex18_pqueue;

import handbook.common.Hook;
import handbook.common.structures.LockFreeSkipList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A priority queue over the lock-free skip list of example 17 (the class lives in {@code
 * handbook.common.structures}). Smaller priority numbers come out first; equal priorities come out
 * in arrival-number order.
 *
 * <p>The idea: an entry is {@code (priority, sequence number, value)}, and the skip list keeps
 * entries sorted by priority, then sequence number, so duplicates of one priority are allowed and
 * each entry is a distinct key. Every entry also carries an {@link AtomicBoolean} claim flag.
 * {@code removeMin} walks the bottom level from the front and claims the first unclaimed entry with
 * one CAS; the winner of that CAS owns the entry, then unlinks it from the list.
 *
 * <pre>
 *   head -> [p1,s4] -> [p1,s9] -> [p3,s2] -> [p7,s5] -> null      (bottom level, sorted)
 *            claimed    free       free       free
 *   A removeMin walker skips claimed entries and CASes the flag of the first free one.
 * </pre>
 *
 * <p><b>Correctness is weaker than a linearizable queue.</b> It is quiescently consistent: when no
 * call is running, the queue holds exactly the values added and not removed, and removing from then
 * on returns them in order. While calls overlap, a walker that has passed a position can miss a
 * smaller entry inserted behind it. So {@code removeMin} can return a larger priority than an entry
 * added during the call, even when that add finished before the returned entry was added, and can
 * even return {@code null} although some entry was queued at every instant of the call. An entry
 * that stays queued for the whole call is never missed. Example 18's demo reproduces such a
 * history. See {@code docs/ex18_pqueue.md}.
 *
 * <p>Pause points for stall tests: {@code pq.duringWalk} (a walker holds an entry it is about to
 * try to claim) and {@code pq.afterClaim} (an entry is claimed but still linked); the skip list's
 * own {@code skip.*} points go to the same hook.
 *
 * @param <T> the value type
 */
public final class SkipListPriorityQueue<T> {
  /**
   * One queue entry and the key of the skip list. Immutable except for the claim flag, which moves
   * from false to true once; compared by priority, then sequence number (never equal for two
   * entries, so the skip list never rejects a duplicate priority).
   */
  private static final class Entry<T> implements Comparable<Entry<T>> {
    final int priority;
    final long sequence;
    final T value;

    /** Written once, false to true, by the single thread whose CAS wins; read by every walker. */
    final AtomicBoolean claimed = new AtomicBoolean();

    Entry(int priority, long sequence, T value) {
      this.priority = priority;
      this.sequence = sequence;
      this.value = value;
    }

    @Override
    public int compareTo(Entry<T> other) {
      // Integer.compare, not subtraction: subtracting overflows for extreme priorities.
      int byPriority = Integer.compare(priority, other.priority);
      return byPriority != 0 ? byPriority : Long.compare(sequence, other.sequence);
    }
  }

  /** The sorted skip list of entries. Thread-safe by itself; this class adds no other state. */
  private final LockFreeSkipList<Entry<T>> entries;

  /** Arrival numbers: only {@code getAndIncrement} touches it, so every entry gets a unique one. */
  private final AtomicLong nextSequence = new AtomicLong();

  private final Hook hook;

  /** Creates an empty queue with no pause points. */
  public SkipListPriorityQueue() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty queue whose pause points (and the skip list's) call {@code hook}.
   *
   * @param hook the hook to call at {@code pq.*} and {@code skip.*} points, not null
   */
  public SkipListPriorityQueue(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
    this.entries = new LockFreeSkipList<>(hook);
  }

  /**
   * Adds {@code value} with the given priority; a smaller number is removed earlier.
   *
   * <p>Progress: lock-free. The arrival number comes from one {@code getAndIncrement} (wait-free
   * where the hardware provides fetch-and-add); the skip list's {@code add} is lock-free, and its
   * bottom-level CAS can only fail because another thread changed that link, which is progress for
   * that thread. Effect point (not claimed as a linearization point of the queue, see the class
   * comment): the successful bottom-level link CAS inside the skip list; from then on a walker that
   * starts later sees the entry. Never fails: the arrival number makes the key unique.
   *
   * @param value the value, not null
   * @param priority the priority; any int, smaller first
   * @throws NullPointerException if {@code value} is null
   */
  public void add(T value, int priority) {
    Objects.requireNonNull(value, "value");
    // Step 1: take an arrival number. Two adders of one priority get different numbers, so the
    // keys differ and the skip list stores both. A thread frozen after this line has taken a
    // number but published nothing, so the queue is unaffected.
    long sequence = nextSequence.getAndIncrement();
    // Step 2: link the entry. EFFECT POINT: the skip list's bottom-level CAS.
    entries.add(new Entry<>(priority, sequence, value));
  }

  /**
   * Removes and returns the value with the smallest priority among the entries it walks past, or
   * {@code null} if the walk finds no unclaimed entry.
   *
   * <p>Progress: lock-free. The walk only reads. A claim CAS fails only when another remover
   * claimed that same entry, which is progress for it; a thread frozen at {@code pq.duringWalk} or
   * {@code pq.afterClaim} blocks nobody, because walkers skip a claimed entry instead of waiting
   * for it. The walk is bounded by the entries present, so under endless adds ahead of the walker
   * it can run on, but only because those adds finish.
   *
   * <p>A returned value takes effect at the successful claim CAS (the entry leaves the queue there,
   * even though it is unlinked a moment later). This is <b>not</b> a linearization point: the
   * claimed entry need not be the minimum at that instant, because a smaller entry may have been
   * added behind the walk. <b>For {@code null} there is no single point either</b>: the walk reads
   * one node after another, so entries can arrive behind it and others be claimed ahead of it while
   * it runs, and the queue may never have been empty at any instant of the call. Quiescently
   * consistent only; see the class comment.
   *
   * @return the value of the entry claimed, or {@code null} if the walk found none
   */
  public T removeMin() {
    // Step 1: a weakly consistent walk over the live bottom level, in sorted order. It never
    // writes, so a slow or frozen walker cannot hold anyone up.
    Iterator<Entry<T>> walk = entries.bottomLevel();
    while (walk.hasNext()) {
      // A stall test freezes the thread here: it has passed everything before the entry it holds,
      // so an entry inserted before that point from now on is behind it and will be missed.
      hook.at("pq.duringWalk");
      Entry<T> candidate = walk.next();
      // Step 2: claim. Another remover may have claimed it since the walk read it; skip it then.
      // The cheap read first saves a CAS on an entry we already know is taken.
      if (!candidate.claimed.get()
          // EFFECT POINT (not a linearization point): exactly one caller's CAS succeeds per entry.
          && candidate.claimed.compareAndSet(false, true)) {
        // A stall test freezes the thread here: claimed, still linked. Walkers skip it.
        hook.at("pq.afterClaim");
        // Step 3: unlink. Only the claimer calls remove, and keys are unique, so it succeeds;
        // any other thread passing this node while it is marked helps unlink it.
        entries.remove(candidate);
        return candidate.value;
      }
      // Lost the race for this entry: another remover owns it, go on to the next one.
    }
    // The walk reached the end without winning a claim. This is not a snapshot of emptiness.
    return null;
  }

  /**
   * Returns the live (unclaimed) values, in queue order. A diagnostic for tests and the demo: it
   * walks like {@code removeMin} and is weakly consistent.
   *
   * <p>Progress: wait-free if adds stop (bounded by the entries linked ahead; it only reads). No
   * linearization point.
   *
   * @return a new list, safe to keep
   */
  public List<T> unclaimed() {
    List<T> values = new ArrayList<>();
    for (Iterator<Entry<T>> walk = entries.bottomLevel(); walk.hasNext(); ) {
      Entry<T> entry = walk.next();
      if (!entry.claimed.get()) {
        values.add(entry.value);
      }
    }
    return values;
  }

  /**
   * Returns how many live (unmarked) entries are linked at the bottom level, claimed or not. A
   * diagnostic: after every remover has returned, it equals the number of values left in the queue.
   *
   * <p>Progress: wait-free if adds stop (bounded by the entries linked ahead). No linearization
   * point.
   *
   * @return the count at the moment the walk ends
   */
  public int linked() {
    return entries.toList().size();
  }
}
