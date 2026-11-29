# Task brief for an autonomous agent

You are working on `mc-gc-lab`. Read this fully before touching code.

## Goal

Reduce steady-state allocation of Minecraft hot paths to **zero bytes per tick**
where possible, and prove it with the instrument in this repo.

## Hard rules

1. **Measurement first.** Never claim a speedup without `dev.gclab.core.Alloc`
   numbers. Wall-clock alone is not evidence.
2. **Parity.** The optimized path must return exactly the same result as the
   baseline. `gradle selfTest` enforces this. If you change the baseline you must
   change the expected value deliberately and say so.
3. **No silent fallback.** If a path cannot be made allocation-free, make it fail
   loudly with the reason. Do not quietly fall back to the allocating version.
4. **No new runtime dependencies.** JDK 25 + NeoForge only.
5. Keep `gradle bench` and `gradle selfTest` green. CI must pass.

## Work queue

Pick items in order. Each item ends with a commit that keeps CI green.

- [x] **T1 — probe coverage.** Report allocation per phase (entity tick, block
      entity tick, chunk gen, network flush) instead of one lump per tick.
      `TickAllocProbe` now prints one `[gclab] phase <name> avg=N B/tick` line per
      phase; the whole-tick number stays as the vanilla-churn reference.
- [x] **T2 — entity AABB.** `AabbRef` replaces the per-entity `Aabb` record in
      the entity phase; measured 0 B/iter against 458 KB/iter baseline.
- [x] **T3 — block-id histogram.** Block-entity counts and per-section palette
      histograms now use `IntIntCounter`; the `PalettedContainer` pattern is
      covered by `Workload.optimizedChunkGen`. 0 B/iter, exact parity.
- [x] **T4 — packet fan-out.** All viewers are written into one preallocated
      `short[]` frame buffer per tick; 0 B/iter.
- [x] **T5 — FFM bridge.** `OffHeapBlockIds` moves the block-id table into a
      shared `MemorySegment`. Enabled with `-Dgclab.ffm=true`
      (`-PgclabFfm=true` for Gradle); `requireAvailable()` throws with the reason
      when FFM memory access is missing. 8 MiB off-heap, 0 B/iter traversal.

## Definition of done for an item

- `gradle selfTest` prints `SELFTEST=PASS`
- `gradle bench` prints `BENCH_RESULT=PASS` with `alloc_ratio=0.0000`
- `gradle runPackagedServer` starts and prints `[gclab] tick allocation probe active`
- CI green on the branch
