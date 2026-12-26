package handbook.ex20_scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * The two workloads of the demo and the tests: a parallel merge sort and an N-Queens counter. Both
 * show the shape every {@link Task} has: split in {@code compute}, combine in {@code
 * onChildrenDone}, never wait.
 */
final class Workloads {
  private Workloads() {}

  /** Ranges at or below this size are sorted by one task, with the JDK's sequential sort. */
  static final int SORT_CUTOFF = 1 << 13;

  /** Rows below this are split into one task per free column; deeper rows run sequentially. */
  static final int QUEENS_SPLIT_ROWS = 3;

  /**
   * Sorts {@code data} in place with a merge sort whose halves are tasks.
   *
   * @param pool the pool to run on
   * @param data the array to sort
   * @param timeout how long to wait for the sort
   * @throws InterruptedException if interrupted while waiting
   * @throws TimeoutException if the sort did not finish in time
   */
  static void parallelSort(StealingPool pool, int[] data, Duration timeout)
      throws InterruptedException, TimeoutException {
    pool.invoke(new SortTask(data, new int[data.length], 0, data.length), timeout);
  }

  /**
   * Counts the solutions of the N-Queens problem on an {@code n} by {@code n} board.
   *
   * @param pool the pool to run on
   * @param n the board size, 1 to 30
   * @param timeout how long to wait
   * @return the number of solutions (724 for 10)
   * @throws InterruptedException if interrupted while waiting
   * @throws TimeoutException if the count did not finish in time
   */
  static long queens(StealingPool pool, int n, Duration timeout)
      throws InterruptedException, TimeoutException {
    if (n < 1 || n > 30) {
      throw new IllegalArgumentException("n must be 1..30");
    }
    QueensTask root = new QueensTask(n, 0, 0, 0, 0);
    pool.invoke(root, timeout);
    // The detector reached zero before invoke returned, so the root's result is visible here.
    return root.count;
  }

  /** Sorts {@code data[lo, hi)}: small ranges directly, larger ones as two child tasks. */
  private static final class SortTask extends Task {
    private final int[] data;
    private final int[] scratch;
    private final int lo;
    private final int hi;

    SortTask(int[] data, int[] scratch, int lo, int hi) {
      this.data = data;
      this.scratch = scratch;
      this.lo = lo;
      this.hi = hi;
    }

    @Override
    protected void compute(Forker forker) {
      if (hi - lo <= SORT_CUTOFF) {
        Arrays.sort(data, lo, hi);
        return;
      }
      int mid = (lo + hi) >>> 1;
      // Fork both halves and return: this task does not wait. The last half to finish schedules
      // onChildrenDone, which merges.
      forker.fork(new SortTask(data, scratch, lo, mid));
      forker.fork(new SortTask(data, scratch, mid, hi));
    }

    @Override
    protected void onChildrenDone() {
      // Both halves are sorted and their writes are visible here (see Task). Merge into the
      // scratch range [lo, hi), which no other task uses at this moment, then copy back.
      int left = lo;
      int right = (lo + hi) >>> 1;
      int mid = right;
      int out = lo;
      while (left < mid && right < hi) {
        scratch[out++] = data[left] <= data[right] ? data[left++] : data[right++];
      }
      while (left < mid) {
        scratch[out++] = data[left++];
      }
      while (right < hi) {
        scratch[out++] = data[right++];
      }
      System.arraycopy(scratch, lo, data, lo, hi - lo);
    }
  }

  /** Counts the completions of a partial placement; bitmasks mark the attacked cells. */
  private static final class QueensTask extends Task {
    private final int boardSize;
    private final int row;
    private final int columns;
    private final int diagonalDown;
    private final int diagonalUp;
    // Written by compute (leaf) or onChildrenDone, read by the parent's continuation or the caller.
    long count;
    private final List<QueensTask> children = new ArrayList<>();

    QueensTask(int n, int row, int columns, int diagonalDown, int diagonalUp) {
      this.boardSize = n;
      this.row = row;
      this.columns = columns;
      this.diagonalDown = diagonalDown;
      this.diagonalUp = diagonalUp;
    }

    @Override
    protected void compute(Forker forker) {
      if (row >= QUEENS_SPLIT_ROWS || row == boardSize) {
        count = solve(row, columns, diagonalDown, diagonalUp);
        return;
      }
      int free = ~(columns | diagonalDown | diagonalUp) & ((1 << boardSize) - 1);
      while (free != 0) {
        int bit = free & -free;
        free ^= bit;
        QueensTask child =
            new QueensTask(
                boardSize,
                row + 1,
                columns | bit,
                (diagonalDown | bit) << 1,
                (diagonalUp | bit) >>> 1);
        children.add(child);
        forker.fork(child);
      }
    }

    @Override
    protected void onChildrenDone() {
      long sum = 0;
      for (QueensTask child : children) {
        sum += child.count;
      }
      count = sum;
    }

    /** Sequential count of the completions of one placement. */
    private long solve(int r, int cols, int down, int up) {
      if (r == boardSize) {
        return 1;
      }
      long total = 0;
      int free = ~(cols | down | up) & ((1 << boardSize) - 1);
      while (free != 0) {
        int bit = free & -free;
        free ^= bit;
        total += solve(r + 1, cols | bit, (down | bit) << 1, (up | bit) >>> 1);
      }
      return total;
    }
  }
}
