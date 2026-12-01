# mc-gc-lab

A measurement-first lab for the one thing most Minecraft optimization mods ignore:
**allocation rate**. GC pause frequency is driven by how many bytes a tick hands to
the collector, not by how clever the algorithms are. This repo builds the instrument
and the zero-allocation building blocks that a real optimization mod would use.

## Why

Lithium rewrites algorithms, Sodium rewrites rendering. Both reduce *work*. Almost
nobody reduces *garbage*. On a 2 GB phone heap that is the difference between a
smooth world and a 400 ms stall every few seconds.

## Results so far

Two rigs, because one was not enough.

### Real generated terrain (what a player actually loads)

Normal world, fixed seed, structures on, force-load rings 7→16 growing through the
measured window so chunk generation never stops. 2400 measured ticks each, baseline
and optimized in the same job, `chunk_gen` drift 0.33% (same work):

| metric | baseline | optimized | |
| --- | --- | --- | --- |
| allocation | 515,113 B/tick | 452,124 B/tick | **-12.23%** |
| tick p99 | 4.23 ms | 3.10 ms | **-26.7%** |
| tick p50 | 1.75 ms | 1.58 ms | -9.7% |
| tick max | 7.86 ms | 9.95 ms | +27% |

This is the first rig where **p99 improved**. On flat ground it always got slightly
worse; generating terrain is the workload that actually hammers the coordinate and
bounding-box paths these caches serve.

### Superflat (clean A/B, five runs)

| run | baseline B/tick | optimized B/tick | drop | p99 |
| --- | --- | --- | --- | --- |
| 1 (2 caches) | 860,280 | 629,163 | 26.73% | +2.4% |
| 2 (3 caches) | 883,967 | 639,738 | 27.63% | +14.0% |
| 3 (default on) | 869,043 | 643,608 | 25.94% | +13.6% |
| 4 (+ parity test) | 851,912 | 723,459 | 15.08% | +13.7% |
| 5 (same code as 4) | 844,124 | 718,488 | 14.88% | +12.7% |
| 6 (5 caches, smaller tables) | 847,738 | 643,588 | 24.08% | +11.0% |

**Honest range: 12–28% less allocation per tick**, depending on the world. The
superflat runs cluster into 26–28% and 15%, same optimization code throughout; the
difference is a `CallbackInfoReturnable` that escape analysis sometimes removes and
sometimes does not, worth ~74 KB/tick — this mod's own cost, written down rather than
hidden. On real terrain the drop is smaller because more of the tick is chunk
generation, which runs on worker threads and is not touched by these caches.

Two caveats, also written down:

- **p99 is not uniformly better.** It got slightly worse on all six superflat runs
  (+2.4% to +14%) and clearly better on real terrain (-26.7%).
- **GC pause numbers are not yet a result.** Across runs the total pause has gone
  down 78%, stayed flat, and gone up. 3–7 young collections inside 2400 ticks is too
  small a sample. Do not buy this mod for a pause number.

### What the five optimizations are

Two of them go one level below the call site, because the profile said the biggest
source was a data structure rebuilt on every read:

| optimization | what it stops rebuilding | measured |
| --- | --- | --- |
| `shape-coords-cache` | `CubeVoxelShape#getCoords` → `OffsetDoubleList` + `CubePointRange`, **15.9% of all samples** | 99.4% hit rate |
| `aabb-expand-cache` | `AABB#expandTowards` → new `AABB` per call | 80.8% hit rate |
| `voxelshape-move-cache` | whole-block `VoxelShape.move` | 82.2% hit rate |
| `shape-create-cache` | `Shapes.create(AABB)` | 80.2% hit rate |
| `aabb-inflate-cache` | `AABB#inflate(double)` | 79.4% hit rate |

All are pure-function memos of values vanilla itself produced, keyed bit-exactly,
per thread, bounded. Total table footprint is printed at shutdown and is **535 KB per
thread**, allocated lazily — a thread that never runs collision code never pays.

Correctness: a separate CI job runs 3,174 deterministic collision queries on a
non-cubic terrain (stairs, slabs, fences, walls, cauldron, hopper, water, scaffolding)
with the caches off and on, and requires the answers — solidity, hit count, movement,
freedom — to be bit-identical. `PARITY OK` on every run.

See [OPTIMIZATIONS.md](OPTIMIZATIONS.md) for the method, the A/B gates, per-cache
numbers, the allocation profile that motivated each one, and the two rejected
attempts.

## Install

Grab the jar from [Releases](https://github.com/bslsjdk/mc-gc-lab/releases), drop it
into `mods/`, done. Minecraft 26.3 / NeoForge 26.3.0.115 / Java 25.

The optimizations are **on by default** — drop the jar in and they work. To turn
them off, for an A/B on your own server:

```
-Dgclab.optimize=false
```

Works on dedicated servers, single-player worlds and clients alike — it is a
server-side tick patch and touches nothing in rendering. Every cache is per thread
and bounded, so a client's render thread and a server's chunk workers each get their
own small table and never share state.

## Compatibility notes

The three optimizations are **pure-function memos**, not behaviour changes:

- each one keys on the exact input bits (six doubles of a box, or a shape identity
  plus integer offset) and returns the value vanilla itself produced for that input
- `VoxelShape` and `AABB` are immutable in vanilla, so returning a shared instance is
  the same value, not shared mutable state
- every cache is per thread and bounded; there is no cross-thread sharing and no
  unbounded growth

Per-thread footprint, worst case:

| cache | slots | bytes/thread |
| --- | --- | --- |
| `ShapeMoveCache` | 8192 | ~190 KB |
| `ShapeCreateCache` | 4096 | ~230 KB |
| `AabbInflateCache` | 4096 | ~265 KB |

A dedicated server only ever pays this on its main tick thread plus any chunk worker
that actually calls into collision code. On a client the same applies to the render
and worker threads, so budget roughly 0.7 MB per thread that touches collisions —
adjustable down with `-Dgclab.cache.shapeMoveBits=12` etc. if a low-memory device
needs it.

`require` policy is deliberate and differs by purpose:

- measurement hooks (`EntityTickMixin`, `ServerChunkCacheTickMixin`, ...) use
  `require = 0`, so a version mismatch costs you a number, not a crash
- `VoxelShapeMoveMixin` uses `require = 1`, because it is the optimization with the
  largest measured win and a silent no-op would let the log claim an improvement
  that no code produced

Everything is server-side tick code. Nothing touches rendering, and nothing is
required on the client for a server to benefit.

## What is in here

| Package | Purpose |
|---|---|
| `dev.gclab.core.Alloc` | Thread-level allocated-bytes counter (ground truth) |
| `dev.gclab.core.Vec3Buffer` | Structure-of-arrays replacement for `List<Vec3>` |
| `dev.gclab.core.IntIntCounter` | Open-addressing `int -> int` map, no boxing |
| `dev.gclab.core.ShortList` | Primitive list, no boxing |
| `dev.gclab.core.ObjectPool` | Bounded reuse pool |
| `dev.gclab.core.Workload` | Synthetic tick slice: positions, block-id counting, packet fan-out |
| `dev.gclab.core.Bench` | Baseline vs optimized, bytes/iter and ns/iter |
| `dev.gclab.mod.TickAllocProbe` | Live per-tick allocation report on a real server |

## Run it

```bash
gradle selfTest     # correctness: optimized path must match baseline checksum
gradle bench        # allocation + timing report, per tick phase
gradle bench -PgclabFfm=true   # same, block-id table off-heap (java.lang.foreign)
gradle runPackagedServer -PgclabStopTicks=600   # real dedicated server, 600 ticks
```

On a real server the probe prints a whole-tick number (vanilla churn, the
reference) plus one line per lab phase:

```
[gclab] ticks=200 avg=7,926 B/tick peak=..., total=...
[gclab] phase entity avg=0 B/tick peak=0 B
[gclab] phase block_entity avg=0 B/tick peak=0 B
[gclab] phase chunk_gen avg=0 B/tick peak=0 B
[gclab] phase network_flush avg=0 B/tick peak=0 B
```

The server smoke job builds the jar, copies it into `run/mods/`, boots a real
dedicated server twice — once with the optimizations off, once on — and asserts the
comparison is valid before accepting it: same entity population in both runs, every
cache cold in the baseline, every cache warm above a hit floor in the optimized run,
allocation down by at least 1%, and p99 tick time not worse by more than 25%.

The benchmark fails the build when the optimized path allocates more than
`-PgclabBudget=<bytes>`. Default budget is 0 bytes per iteration.

## The rule

An optimization is only accepted when:

1. output is bit-identical to the baseline (checksum parity), and
2. steady-state allocation is 0 bytes per iteration, and
3. the number is produced by `Alloc`, not by a stopwatch.

No exceptions, no "looks faster", no silent fallback.

## License

MIT
