### 7. Wait-free universal construction

- **Build:** `WaitFreeUniversal<S, R>` with the same API as example 6.
- **How it works:** Threads announce their operation first. When extending the log at sequence number `s`, everyone gives priority to thread `s mod n` if it has an unfinished announcement.

```java
announce.set(me, mine);
head.set(me, latestOf(head));                 // highest seq in head[]
while (mine.seq == 0) {                       // at most n + 1 iterations
    Node before = head.get(me);
    Node help = announce.get((before.seq + 1) % n);
    Node prefer = help.seq == 0 ? help : mine;
    Node after = before.decide(prefer);       // CAS consensus
    before.next = after;
    after.seq = before.seq + 1;               // volatile, after next
    head.set(me, after);
}
head.set(me, mine);                           // then replay up to mine
```

- **Initial state:** One sentinel node with `seq = 1`, stored in every `announce` and `head` slot.
- **Demo:** Run examples 6 and 7 with one deliberately slow thread. Print the most loop iterations any call needed.
- **Tests:** As example 6, plus an assertion that no call exceeds `n + 1` iterations.
- **Pitfall:** Threading is wait-free, but replay length depends on how many operations others completed. State the bound for the loop and discuss replay separately.
