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

- [ ] **T1 — probe coverage.** Report allocation per phase (entity tick, block
      entity tick, chunk gen, network flush) instead of one lump per tick.
      Use `ServerTickEvent.Pre/Post` plus the level tick events.
- [ ] **T2 — entity AABB.** Vanilla builds `AABB` objects per entity per tick for
      collision queries. Add a reusable mutable `AabbRef` and convert the probe
      harness to use it, showing bytes/iter going to 0.
- [ ] **T3 — block-id histogram.** Replace `HashMap<Integer,Integer>` counting in
      chunk sections with `IntIntCounter`. Extend `Workload` to cover the real
      `PalettedContainer` access pattern and keep parity.
- [ ] **T4 — packet fan-out.** Batch per-viewer packets into one shared buffer
      instead of one `byte[]` per viewer per tick.
- [ ] **T5 — FFM bridge.** For the top allocation site that survives T1-T4,
      move the data into off-heap `MemorySegment` via `java.lang.foreign` and show
      the GC no longer sees it. Guard with a feature flag; fail loudly if the
      native library is missing.

## Definition of done for an item

- `gradle selfTest` prints `SELFTEST=PASS`
- `gradle bench` prints `BENCH_RESULT=PASS` with `alloc_ratio=0.0000`
- `gradle runPackagedServer` starts and prints `[gclab] tick allocation probe active`
- CI green on the branch
