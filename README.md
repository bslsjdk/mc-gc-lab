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

Measured on a real NeoForge dedicated server in CI — fresh superflat world, fixed
seed, 2400 measured ticks per run, baseline and optimized in the same job. Three
memo caches on the vanilla collision path:

| metric | baseline | optimized | |
| --- | --- | --- | --- |
| allocation | 883,967 B/tick | 639,738 B/tick | **-27.63%** |
| GC total pause | 54.0 ms | 12.0 ms | **-78%** |
| GC max pause | 16.00 ms | 3.00 ms | **-81%** |
| tick max | 19.15 ms | 8.62 ms | -55% |
| tick p99 | 4.85 ms | 5.53 ms | +14% |

The p99 got slightly worse and that is written down rather than hidden: the lookups
cost a fixed amount on the hottest path, and the gain is in the GC tail, not in the
median. See [OPTIMIZATIONS.md](OPTIMIZATIONS.md) for the method, the A/B gates, the
numbers per cache, and the two attempts that were rejected with reasons.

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
