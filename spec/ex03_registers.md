### 3. Building stronger registers

- **Build:** `SrswCell` (one reader, one writer, ownership checked), `MrswRegister` (many readers) and `MrmwRegister` (many writers). Each layer uses only the layer below.
- **How it works:**
  1. `MrswRegister` keeps an `n × n` table of stamped values. The writer puts a new stamp in every diagonal cell.
  2. Reader `i` takes the highest stamp in column `i`, then copies it to the rest of row `i`, so later readers cannot see an older value.
  3. `MrmwRegister` keeps one `MrswRegister` per writer. A write reads them all and stores the highest stamp plus one; ties are broken by writer id.
- **Demo:** Run a deliberately broken version without the copy step. Use hooks to show reader A returning the new value and then reader B returning the old one.
- **Tests:** `LinChecker` with a register model on both registers, and deterministic failure of the broken version.
- **Pitfall:** A Java `volatile` field is already a multi-reader, multi-writer atomic register. Say clearly that this example is a construction exercise, not something to use.
