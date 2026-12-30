package handbook.ex23_stm;

import java.util.ArrayList;
import java.util.List;

/**
 * The demo's workload: accounts that transfers move money between and audits that add up. The sum
 * of all balances never changes, so any audit that sees another number has seen two accounts at
 * different moments. It is a user of the STM, not part of it.
 */
final class Bank {
  private final Atomically stm;
  private final List<TxObject<Cell>> accounts = new ArrayList<>();
  private final long total;

  /**
   * Opens the accounts.
   *
   * @param stm runs every transaction
   * @param count the number of accounts, at least 2
   * @param each the starting balance of each account
   * @throws IllegalArgumentException if {@code count} is less than 2
   */
  Bank(Atomically stm, int count, long each) {
    if (count < 2) {
      throw new IllegalArgumentException("need at least two accounts: " + count);
    }
    this.stm = stm;
    for (int i = 0; i < count; i++) {
      accounts.add(new TxObject<>(new Cell(each), Cell::copy));
    }
    this.total = count * each;
  }

  /**
   * The sum every audit must see.
   *
   * @return the total of all starting balances
   */
  long total() {
    return total;
  }

  /**
   * Returns one account.
   *
   * @param index from 0 to the number of accounts minus 1
   * @return the transactional object holding that balance
   */
  TxObject<Cell> account(int index) {
    return accounts.get(index);
  }

  /**
   * Moves {@code amount} between two different accounts in one transaction. Accounts are opened in
   * index order whatever the direction, so two transfers on the same pair meet at the lower one
   * first and conflict early instead of each holding one account the other needs.
   *
   * @param from the index of the account that pays
   * @param to the index of the account that receives
   * @param amount how much to move; balances may go negative
   */
  void transfer(int from, int to, long amount) {
    if (from == to) {
      throw new IllegalArgumentException("from and to must differ: " + from);
    }
    stm.run(() -> {
      int lo = Math.min(from, to);
      int hi = Math.max(from, to);
      Cell first = accounts.get(lo).open();
      Cell second = accounts.get(hi).open();
      long signed = lo == from ? -amount : amount;
      first.value += signed;
      second.value -= signed;
      return null;
    });
  }

  /**
   * Adds up every account in one transaction. The sum is checked inside the body, on every attempt
   * including ones that will later be aborted, so a body that saw an inconsistent view fails here
   * even if its commit would have been refused.
   *
   * @return the sum, always {@link #total()}
   */
  long audit() {
    return stm.run(() -> {
      long sum = 0;
      for (TxObject<Cell> account : accounts) {
        sum += account.open().value;
      }
      if (sum != total) {
        throw new AssertionError("audit saw " + sum + " instead of " + total);
      }
      return sum;
    });
  }

  /**
   * The sum of the committed balances, read without a transaction; exact only when idle.
   *
   * @return the sum of all accounts
   */
  long committedTotal() {
    long sum = 0;
    for (TxObject<Cell> account : accounts) {
      sum += account.peek().value;
    }
    return sum;
  }
}
