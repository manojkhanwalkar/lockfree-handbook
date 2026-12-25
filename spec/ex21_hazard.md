### 21. Hazard pointers

Java’s garbage collector makes manual reclamation unnecessary for ordinary heap nodes. Examples 21 and 22 pool nodes deliberately, so that the reader can see what C++ and off-heap Java code must handle.

- **Build:** `HazardDomain<N>` with `protect`, `clear` and `retire`, and `HazardStack`, which pools its nodes.
- **How it works:**
  1. Before using a node, publish it in your hazard slot, then re-read the source. If the source changed, start again.
  2. After unlinking a node, add it to your private retired list.
  3. When that list reaches `2n` nodes, read every hazard slot and recycle only the nodes that nobody has published.
- **Progress:** `protect` is lock-free, because it can be forced to retry. A scan is wait-free. With one hazard slot per thread, each thread’s retired list never exceeds `2n` nodes.
- **Hook:** `hazard.afterProtect`.
- **Demo:** Freeze a reader while it protects a node. Show that the other threads keep recycling every node except that one.
- **Tests:** Recycling overwrites the value with a poison marker, and no `pop` may ever return it. Check value sums, the retired-list bound, and that nodes really are reused.
- **Pitfall:** Publishing without re-reading is the classic bug. Include a broken version that fails under a scripted schedule.
