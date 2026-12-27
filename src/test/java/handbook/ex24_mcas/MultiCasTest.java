package handbook.ex24_mcas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import handbook.common.Workers;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Sequential behaviour and the contracts: identity, nulls, empty lists, duplicates, cleanup. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MultiCasTest {
  private final MultiCas mcas = new MultiCas();

  private static List<Update<?>> list(Update<?>... updates) {
    return List.of(updates);
  }

  @Test
  void successChangesEveryCellTogether() {
    var a = new Tag("a0");
    var b = new Tag("b0");
    var ca = new Cell<Tag>(a);
    var cb = new Cell<Tag>(b);
    var a1 = new Tag("a1");
    var b1 = new Tag("b1");
    assertTrue(mcas.compareAndSet(list(new Update<>(ca, a, a1), new Update<>(cb, b, b1))));
    assertSame(a1, mcas.read(ca));
    assertSame(b1, mcas.read(cb));
    assertTrue(ca.holdsPlainValue() && cb.holdsPlainValue());
  }

  @Test
  void oneMismatchChangesNothingAndLeavesNoDescriptor() {
    var x = new Tag("x");
    var y = new Tag("y");
    var z = new Tag("z");
    var cx = new Cell<Tag>(x);
    var cy = new Cell<Tag>(y);
    var cz = new Cell<Tag>(z);
    var wrong = new Tag("wrong");
    assertFalse(
        mcas.compareAndSet(
            list(
                new Update<>(cx, x, new Tag("x1")),
                new Update<>(cy, wrong, new Tag("y1")),
                new Update<>(cz, z, new Tag("z1")))));
    assertSame(x, mcas.read(cx));
    assertSame(y, mcas.read(cy));
    assertSame(z, mcas.read(cz));
    assertTrue(cx.holdsPlainValue() && cy.holdsPlainValue() && cz.holdsPlainValue());
  }

  @Test
  void expectedIsComparedByIdentityNotEquals() {
    Integer stored = Integer.valueOf(1000);
    var cell = new Cell<Integer>(stored);
    Integer reboxed = Integer.valueOf(1000); // equal, but a different object
    assertEquals(stored, reboxed);
    assertFalse(mcas.compareAndSet(list(new Update<>(cell, reboxed, 5))));
    assertTrue(mcas.compareAndSet(list(new Update<>(cell, mcas.read(cell), 5))));
    assertEquals(5, mcas.read(cell));
  }

  @Test
  void listOrderDoesNotMatter() {
    var cells = new ArrayList<Cell<Tag>>();
    var olds = new ArrayList<Tag>();
    for (int i = 0; i < 5; i++) {
      olds.add(new Tag("old" + i));
      cells.add(new Cell<>(olds.get(i)));
    }
    List<Update<?>> reversed = new ArrayList<>();
    for (int i = 4; i >= 0; i--) {
      reversed.add(new Update<>(cells.get(i), olds.get(i), new Tag("new" + i)));
    }
    assertTrue(mcas.compareAndSet(reversed));
    for (int i = 0; i < 5; i++) {
      assertEquals("new" + i, mcas.read(cells.get(i)).toString());
    }
  }

  @Test
  void emptyListSucceedsAndTouchesNothing() {
    assertTrue(mcas.compareAndSet(List.of()));
  }

  @Test
  void nullsAreRejectedOrAllowedAsDocumented() {
    assertThrows(NullPointerException.class, () -> mcas.compareAndSet(null));
    List<Update<?>> withNull = new ArrayList<>();
    withNull.add(null);
    assertThrows(NullPointerException.class, () -> mcas.compareAndSet(withNull));
    assertThrows(NullPointerException.class, () -> new Update<String>(null, "a", "b"));
    assertThrows(NullPointerException.class, () -> mcas.read(null));
    assertThrows(NullPointerException.class, () -> new MultiCas(null));
    // A null value is a value like any other.
    var cell = new Cell<String>(null);
    assertNull(mcas.read(cell));
    assertTrue(mcas.compareAndSet(list(new Update<>(cell, null, "x"))));
    assertTrue(mcas.compareAndSet(list(new Update<>(cell, "x", null))));
    assertNull(mcas.read(cell));
  }

  @Test
  void duplicateCellIsRejectedBeforeAnythingChanges() {
    var a = new Tag("a");
    var b = new Tag("b");
    var ca = new Cell<Tag>(a);
    var cb = new Cell<Tag>(b);
    var same = list(new Update<>(ca, a, new Tag("a1")), new Update<>(ca, a, new Tag("a2")));
    assertThrows(IllegalArgumentException.class, () -> mcas.compareAndSet(same));
    var identical = list(new Update<>(ca, a, a), new Update<>(ca, a, a));
    assertThrows(IllegalArgumentException.class, () -> mcas.compareAndSet(identical));
    var overlap =
        list(
            new Update<>(cb, b, new Tag("b1")),
            new Update<>(ca, a, new Tag("a1")),
            new Update<>(cb, b, new Tag("b2")));
    assertThrows(IllegalArgumentException.class, () -> mcas.compareAndSet(overlap));
    assertSame(a, mcas.read(ca));
    assertSame(b, mcas.read(cb));
    assertTrue(ca.holdsPlainValue() && cb.holdsPlainValue());
  }

  @Test
  void callIsCappedAtMaxCells() {
    List<Update<?>> exactly = new ArrayList<>();
    for (int i = 0; i < MultiCas.MAX_CELLS; i++) {
      var cell = new Cell<Tag>(new Tag("v"));
      exactly.add(new Update<>(cell, mcas.read(cell), new Tag("w")));
    }
    assertTrue(mcas.compareAndSet(exactly));
    exactly.add(new Update<>(new Cell<Tag>(null), null, new Tag("w")));
    assertThrows(IllegalArgumentException.class, () -> mcas.compareAndSet(exactly));
  }

  @Test
  void updateOfOneCellActsLikeAnOrdinaryCas() {
    var v = new Tag("v");
    var cell = new Cell<Tag>(v);
    var w = new Tag("w");
    assertTrue(mcas.compareAndSet(list(new Update<>(cell, v, w))));
    assertFalse(mcas.compareAndSet(list(new Update<>(cell, v, new Tag("late")))));
    assertSame(w, mcas.read(cell));
  }

  @Test
  void cellIdsAreUniqueAndIncreasingPerThread() {
    int threads = 4;
    int each = 2_000;
    List<long[]> perThread = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      perThread.add(new long[each]);
    }
    assertTimeoutPreemptively(
        Duration.ofSeconds(30),
        () ->
            Workers.run(
                threads,
                Duration.ofSeconds(20),
                id -> {
                  for (int i = 0; i < each; i++) {
                    perThread.get(id)[i] = new Cell<Tag>(null).id();
                  }
                }));
    Set<Long> all = new HashSet<>();
    for (long[] ids : perThread) {
      for (int i = 0; i < ids.length; i++) {
        assertTrue(all.add(ids[i]), "duplicate cell id " + ids[i]);
        assertTrue(i == 0 || ids[i] > ids[i - 1], "ids must increase within one thread");
      }
    }
    assertEquals(threads * each, all.size());
    assertTrue(new Cell<Tag>(null).toString().startsWith("Cell#"));
  }

  @Test
  void hookNoneIsTheDefault() {
    assertTrue(new MultiCas(Hook.NONE).compareAndSet(List.of()));
  }

  /** A list whose {@code size()} is stale: it grew before {@code toArray()} was called. */
  private static final class Grown extends AbstractList<Update<?>> {
    private final List<Update<?>> real;

    Grown(List<Update<?>> real) {
      this.real = real;
    }

    @Override
    public Update<?> get(int index) {
      return real.get(index);
    }

    @Override
    public int size() {
      return 1;
    }

    @Override
    public <T> T[] toArray(T[] a) {
      return real.toArray(a);
    }
  }

  @Test
  void checksUseTheEntriesTheCallActuallyTakes() {
    List<Update<?>> real = new ArrayList<>();
    List<Cell<Tag>> cells = new ArrayList<>();
    for (int i = 0; i <= MultiCas.MAX_CELLS; i++) {
      var tag = new Tag("v" + i);
      cells.add(new Cell<>(tag));
      real.add(new Update<>(cells.get(i), tag, new Tag("w" + i)));
    }
    assertThrows(IllegalArgumentException.class, () -> mcas.compareAndSet(new Grown(real)));
    for (Cell<Tag> c : cells) {
      assertTrue(c.holdsPlainValue(), "no descriptor may be left by a rejected call");
    }
    assertSame(cells.get(0).slot.get(), mcas.read(cells.get(0)));
  }

  @Test
  void duplicateCellIsFoundEvenWhenTheListGrewAfterSize() {
    var a = new Tag("a");
    var cell = new Cell<Tag>(a);
    List<Update<?>> real = List.of(new Update<>(cell, a, new Tag("a1")), new Update<>(cell, a, a));
    assertThrows(IllegalArgumentException.class, () -> mcas.compareAndSet(new Grown(real)));
    assertSame(a, mcas.read(cell));
  }
}
