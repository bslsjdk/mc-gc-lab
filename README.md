# mc-gc-lab

A measurement-first lab for the one thing most Minecraft optimization mods ignore:
**allocation rate**. GC pause frequency is driven by how many bytes a tick hands to
the collector, not by how clever the algorithms are. This repo builds the instrument
and the zero-allocation building blocks that a real optimization mod would use.

## Why

Lithium rewrites algorithms, Sodium rewrites rendering. Both reduce *work*. Almost
nobody reduces *garbage*. On a 2 GB phone heap that is the difference between a
smooth world and a 400 ms stall every few seconds.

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
dedicated server, runs the embedded benchmark and stops itself after
`gclab.stopAfterTicks`.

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
