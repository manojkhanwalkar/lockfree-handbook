package handbook.ex19_deque;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.WorkStealingDeque;
import handbook.common.structures.WorkStealingDeque.Steal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * Four scenarios. 1: the owner takes the newest item, a thief the oldest. 2: the buffer grows from
 * 4 slots. 3: one item, owner and thief at once, in both orders the CAS can fall (forced with pause
 * points, so the output does not depend on luck). 4: one owner and several thieves; every item is
 * taken exactly once, and the demo prints how many were popped, stolen and aborted.
 */
public final class Demo {
  private Demo() {}

  /**
   * Runs the demo; exits with status 1 if a check failed.
   *
   * @param args ignored
   * @throws InterruptedException if interrupted while waiting for a thread
   */
  public static void main(String[] args) throws InterruptedException {
    finish(run(), System::exit);
  }

  /** Calls {@code exit} with status 1 if the demo failed; does nothing on success. */
  static void finish(boolean ok, IntConsumer exit) {
    if (!ok) {
      exit.accept(1);
    }
  }

  /**
   * Runs all scenarios.
   *
   * @return true if every check passed
   * @throws InterruptedException if interrupted while waiting for a thread
   */
  static boolean run() throws InterruptedException {
    return guarded(Demo::runScenarios);
  }

  /** Runs {@code body}; a failed check is printed and reported as false instead of thrown. */
  static boolean guarded(Steps body) throws InterruptedException {
    try {
      body.run();
      return true;
    } catch (AssertionError e) {
      System.out.println("FAILED: " + e.getMessage());
      return false;
    }
  }

  /** Scenario steps; they may wait, so they may be interrupted. */
  @FunctionalInterface
  interface Steps {
    void run() throws InterruptedException;
  }

  /** Throws if {@code ok} is false, so {@link #guarded} can report it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void runScenarios() throws InterruptedException {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    ends();
    growth();
    lastItemRace();
    concurrentRun();
    System.out.println("OK");
  }

  /** Scenario 1: the owner is last in first out, a thief first in first out. */
  private static void ends() {
    System.out.println("== Scenario 1: two ends ==");
    var deque = new WorkStealingDeque<String>();
    for (String task : new String[] {"a", "b", "c", "d"}) {
      deque.push(task);
    }
    String popped = deque.pop();
    Steal<String> stolen = deque.steal();
    System.out.println("pushed a b c d; pop -> " + popped + ", steal -> " + stolen);
    check("d".equals(popped), "the owner must get the newest item");
    check(new Steal.Stolen<>("a").equals(stolen), "the thief must get the oldest item");
    check(deque.size() == 2, "two items must remain");
  }

  /** Scenario 2: a 4-slot buffer doubles when it fills; nothing is lost on the way. */
  private static void growth() {
    System.out.println("== Scenario 2: growth from 4 slots ==");
    var deque = new WorkStealingDeque<Integer>(4);
    var capacities = new StringBuilder("capacity after push: ");
    int last = deque.capacity();
    for (int i = 0; i < 40; i++) {
      deque.push(i);
      if (deque.capacity() != last) {
        last = deque.capacity();
        capacities.append(i + 1).append("->").append(last).append("  ");
      }
    }
    System.out.println(capacities.toString().trim());
    check(deque.capacity() == 64, "40 items must have grown 4 slots to 64");
    List<Integer> drained = drainOwner(deque);
    System.out.println("the owner pops them newest first: " + drained.subList(0, 5) + " ...");
    check(drained.size() == 40 && drained.get(0) == 39 && drained.get(39) == 0, "40 items, LIFO");
    check(deque.pop() == null, "the deque must be empty");
  }

  /** Scenario 3: one item, owner and thief; each can win, and the loser learns it. */
  private static void lastItemRace() throws InterruptedException {
    System.out.println("== Scenario 3: one item, owner against thief ==");
    // Thief frozen after it read the item, before its CAS: the owner wins.
    var thiefGate = new StallTest.Gate("deque.steal.beforeCas", 1);
    var thiefDeque = armed(thiefGate);
    thiefDeque.deque().push(7);
    thiefDeque.arm();
    var result = new AtomicReference<Steal<Integer>>();
    Thread thief = daemon("thief", () -> result.set(thiefDeque.deque().steal()));
    try {
      check(thiefGate.awaitFrozen(Duration.ofSeconds(5)), "the thief did not reach its CAS");
      Integer owner = thiefDeque.deque().pop();
      System.out.println("thief froze before its CAS; owner pop -> " + owner);
      check(Integer.valueOf(7).equals(owner), "the owner must win the item");
    } finally {
      thiefGate.release();
    }
    join(thief);
    System.out.println("thief resumes: steal -> " + result.get());
    check(result.get() instanceof Steal.Aborted<Integer>, "the thief must be aborted");

    // The thief wins only if it read bottom before the owner lowered it. So: thief A freezes
    // after reading top, bottom and the buffer; the owner then pops and freezes before its CAS;
    // thief A resumes and wins; the owner resumes and loses.
    var readGate = new StallTest.Gate("deque.steal.afterBuffer", 1);
    var casGate = new StallTest.Gate("deque.pop.beforeCas", 1);
    var second = armed(readGate, casGate);
    second.deque().push(8);
    second.arm();
    var firstThief = new AtomicReference<Steal<Integer>>();
    var popped = new AtomicReference<Integer>(-1);
    Thread early = daemon("early-thief", () -> firstThief.set(second.deque().steal()));
    Thread owner = newDaemon("owner", () -> popped.set(second.deque().pop()));
    try {
      check(readGate.awaitFrozen(Duration.ofSeconds(5)), "thief A did not reach its read");
      // The owner starts only now, so it lowers bottom after thief A has read it.
      owner.start();
      check(casGate.awaitFrozen(Duration.ofSeconds(5)), "the owner did not reach its CAS");
      Steal<Integer> late = second.deque().steal();
      System.out.println(
          "owner froze before its CAS, bottom already lowered; a thief arriving now: " + late);
      check(late instanceof Steal.Empty<Integer>, "a late thief must see an empty deque");
      readGate.release();
      join(early);
      System.out.println("thief A resumes (it read bottom earlier): steal -> " + firstThief.get());
      check(new Steal.Stolen<>(8).equals(firstThief.get()), "thief A must win the item");
      casGate.release();
      join(owner);
    } finally {
      // Always let both threads go, so a failed check cannot leave them frozen.
      readGate.release();
      casGate.release();
    }
    System.out.println("owner resumes: pop -> " + popped.get());
    check(popped.get() == null, "the owner must get nothing");
    check(second.deque().size() == 0, "the deque must be empty");
  }

  /** A deque whose hook only fires after {@link #arm()}, so setup never freezes. */
  private record Armed(WorkStealingDeque<Integer> deque, AtomicBoolean armed) {
    void arm() {
      armed.set(true);
    }
  }

  private static Armed armed(StallTest.Gate... gates) {
    var armed = new AtomicBoolean();
    Hook hook =
        point -> {
          if (armed.get()) {
            for (StallTest.Gate gate : gates) {
              gate.at(point);
            }
          }
        };
    return new Armed(
        new WorkStealingDeque<>(4, WorkStealingDeque.DEFAULT_MAX_CAPACITY, hook), armed);
  }

  /** Scenario 4: one owner, the rest thieves; every item is taken exactly once. */
  private static void concurrentRun() {
    int thieves = Config.threads() - 1;
    int items = 200_000;
    System.out.println("== Scenario 4: 1 owner, " + thieves + " thieves, " + items + " items ==");
    var deque = new WorkStealingDeque<Integer>(4);
    var taken = new AtomicIntegerArray(items + 1);
    var ownerDone = new AtomicBoolean();
    // Index 0 is the owner; the others are thieves. Each thread writes only its own cells.
    long[] popped = new long[thieves + 1];
    long[] stolen = new long[thieves + 1];
    long[] aborted = new long[thieves + 1];
    Workers.run(
        thieves + 1,
        Duration.ofSeconds(8),
        id -> {
          if (id == 0) {
            Random random = Config.random("demo-owner");
            for (int i = 0; i < items; i++) {
              deque.push(i);
              // About one push in three is followed by a pop, so the owner and the thieves both
              // find work and sometimes meet at the last item.
              if (random.nextInt(3) == 0) {
                Integer item = deque.pop();
                if (item != null) {
                  taken.incrementAndGet(item);
                  popped[0]++;
                }
              }
            }
            // Drain what the thieves left, then tell them no more items will appear.
            List<Integer> rest = drainOwner(deque);
            rest.forEach(taken::incrementAndGet);
            popped[0] += rest.size();
            ownerDone.set(true);
            return;
          }
          while (true) {
            // Read the flag first: an Empty seen after it is set is final, as the owner drained.
            boolean finished = ownerDone.get();
            Steal<Integer> result = deque.steal();
            if (finished && result instanceof Steal.Empty<Integer>) {
              return;
            }
            // Every outcome is counted in a cell, so no line depends on which outcome came up:
            // taken has one spare cell (index items) that collects steals which took nothing.
            boolean gotItem = result instanceof Steal.Stolen<Integer>;
            taken.incrementAndGet(result instanceof Steal.Stolen<Integer> s ? s.item() : items);
            stolen[id] += gotItem ? 1 : 0;
            aborted[id] += result instanceof Steal.Aborted<Integer> ? 1 : 0;
            Thread.onSpinWait();
          }
        });
    long totalStolen = 0;
    long totalAborted = 0;
    for (int id = 1; id <= thieves; id++) {
      totalStolen += stolen[id];
      totalAborted += aborted[id];
    }
    System.out.println(
        "popped by the owner: "
            + popped[0]
            + ", stolen: "
            + totalStolen
            + ", aborted steals: "
            + totalAborted
            + ", capacity at the end: "
            + deque.capacity());
    for (int i = 0; i < items; i++) {
      check(taken.get(i) == 1, "item " + i + " was taken " + taken.get(i) + " times");
    }
    check(popped[0] + totalStolen == items, "popped + stolen must equal the items pushed");
    System.out.println("every item was taken exactly once; the deque is empty");
    check(deque.size() == 0, "the deque must be empty");
  }

  /** Owner only: pops until the deque answers null; returns the items, newest first. */
  private static List<Integer> drainOwner(WorkStealingDeque<Integer> deque) {
    var items = new ArrayList<Integer>();
    for (Integer item = deque.pop(); item != null; item = deque.pop()) {
      items.add(item);
    }
    return items;
  }

  private static Thread newDaemon(String name, Runnable body) {
    Thread t = new Thread(body, name);
    t.setDaemon(true);
    return t;
  }

  private static Thread daemon(String name, Runnable body) {
    Thread t = newDaemon(name, body);
    t.start();
    return t;
  }

  private static void join(Thread t) throws InterruptedException {
    t.join(5_000);
    check(!t.isAlive(), t.getName() + " did not finish");
  }
}
