package handbook.ex23_stm;

import java.io.Serial;

/**
 * Thrown inside a transaction body when the transaction has been aborted by another thread, so the
 * body stops instead of computing further on a stale view. {@link Atomically#run} catches it and
 * retries; user code should not catch it. It carries no stack trace, since it is control flow.
 */
public final class TransactionAbortedException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  /** Creates the exception, without a stack trace. */
  TransactionAbortedException() {
    super("transaction was aborted by a conflicting transaction", null, false, false);
  }
}
