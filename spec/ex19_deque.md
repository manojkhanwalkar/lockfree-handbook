### 19. Work-stealing deque

- **Build:** `WorkStealingDeque<T>`. The owner calls `push` and `pop`; any other thread calls `steal`, which returns `Stolen(item)`, `EMPTY` or `ABORTED`.
- **How it works:** A growable circular array with two `long` indices. The owner works at `bottom` and thieves CAS `top` forward. They only compete for the last item.

```java
T pop() {                                   // owner only
    long b = bottom - 1;
    Buffer<T> buf = buffer;
    bottom = b;                             // volatile write must precede the read of top
    long t = top.get();
    if (b < t) { bottom = t; return null; }
    T item = buf.get(b);
    if (b > t) return item;                 // no competition
    if (!top.compareAndSet(t, t + 1)) item = null;
    bottom = t + 1;
    return item;
}

Steal<T> steal() {
    long t = top.get();                     // read order matters: top, bottom, buffer
    long b = bottom;
    if (b <= t) return EMPTY;
    T item = buffer.get(t);
    return top.compareAndSet(t, t + 1) ? new Stolen<>(item) : ABORTED;
}
```

- **Rules:** `bottom` and `buffer` are volatile, and array slots use `AtomicReferenceArray`. `top` only increases, which rules out ABA. Growing copies live items to a new buffer and leaves the old one intact for slow thieves.
- **Progress:** `pop` and a single `steal` attempt are wait-free. `push` is wait-free apart from the copy when the buffer grows. Retrying `steal` after `ABORTED` is lock-free.
- **Demo:** One owner and several thieves; print items popped, stolen and aborted.
- **Tests:** Every item is taken exactly once over at least 20 rounds of 200,000 items, starting from a 4-slot buffer. Add a focused test that races one `pop` against one `steal` for a single item.
- **Pitfall:** Weakening the `bottom` write to release order lets the owner and a thief take the same item. Explain this in the tutorial page.
