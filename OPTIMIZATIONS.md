# Measured optimizations

Everything here was measured on a real NeoForge dedicated server driven by
vanilla commands, in CI, with a fresh superflat world of fixed seed per run and a
baseline/optimized pair in the same job. Nothing here is a synthetic benchmark and
nothing here is a claim without a number.

## The measurement, briefly

`gclab` instruments the real server tick:

| phase | hook | note |
| --- | --- | --- |
| `entity` | `ServerLevel#tickNonPassenger` | every entity, whatever its class hierarchy |
| `block_entity` | `ServerLevel#tickChunk` | block entities, random ticks, scheduled ticks |
| `chunk_gen` | `ServerChunkCache#tick` | chunk tickets, generation queues |
| `level_tick` | `ServerLevel#tick` | contains the three above, printed as a bracket |

Allocation is read from the thread-local TLAB counters, so the numbers are bytes
the JVM actually handed out, not an estimate. A 400-tick warmup is skipped: chunk
generation and lighting are one-off costs that otherwise dominate a short run and
make two identical runs differ by tens of percent.

`jdk.ObjectAllocationSample` runs during the measured window and is reported three
ways — allocated class, allocation site, and call path (site plus its caller).
Ranking is by **sample count**, never by JFR's estimated weight: one unlucky
sample once claimed 23 GB and put class loading at 81% of the profile.

## A/B discipline

A comparison is only accepted when all of these hold, and CI enforces each:

- both runs start from `rm -rf run/world` with `level-seed=1337`, `level-type=flat`
- both runs tick the same entity population (drift < 1%)
- the baseline run's optimization counters are all zero (the flag really is off)
- the optimized run's counters prove the code ran (a cold cache is a failure)
- the drop is at least 1%

The population gate exists because of a real mistake: the first attempt reused one
world for both runs, the second run inherited the summoned mobs and the forceload
tickets, ticked twice as many entities, and "regressed" by 94%. The number was
meaningless and it was reported as a failure, which is the correct outcome.

## Accepted

### Current stack — 15–28% less allocation, GC pause down in 3 of 4 runs

All three caches enabled, real server, run `46309986740`:

```
baseline:  883,967 B/tick   entity calls=40000
optimized: 639,738 B/tick   entity calls=40000
drop: 27.63%   population drift: 0.00% (40000 vs 40000)
move    cache: hits=7,409,665 misses=852,276 hitRate=89.6%
create  cache: hits=1,006,840 misses=112,924 hitRate=89.9%
inflate cache: hits=1,993,019 misses=255,814 hitRate=88.6%
baseline caches: hits=0 misses=0 for all three   (the flag really was off)
```

Two caches (move + create), run `46306283102`, measured 26.73% on their own:

```
baseline:  860,280 B/tick   optimized: 629,163 B/tick   drop: 26.73%
```

### `voxelshape-move-cache` — 6.81% less allocation on its own

`VoxelShape#move(double, double, double)` with whole-block offsets.

Measured call count before writing any code: **8,199,674** whole-block calls in
2400 ticks (about 3400 per tick) versus **53** fractional ones. Collision scanning
asks the same floor block for the same offset once per entity per tick, and vanilla
answers every one of them by building a fresh `ArrayVoxelShape`, three
`OffsetDoubleList`s and the arrays behind them.

Result on the real server, this optimization alone, run `46304617673`:

```
baseline:  840,560 B/tick   entity calls=40000
optimized: 783,278 B/tick   entity calls=40000
drop: 6.81%   population drift: 0.00%
cache: hits=7,394,095 misses=805,579 hitRate=90.1%
baseline cache: hits=0 misses=0        (the flag really was off)
```

A shape is immutable, so returning an equal instance is the same value, not an
approximation. The cache is per thread, direct-mapped, 8192 slots, and only serves
whole-block offsets inside ±1024 — fractional offsets come from entity motion and
never repeat, so they never pay for a lookup.

### `shape-create-cache` — the rest of the 26.73%

`Shapes.create(AABB)`, the second ranked allocation site at 8.8% of samples and
**1,119,705** calls in 2400 ticks (about 466 per tick). Every call builds an
`ArrayVoxelShape`, a `double[]` of coordinates and a `DoubleArrayList`. The boxes
repeat heavily: an entity asks for its own bounding box, then the same box
inflated, then the same box moved.

Key is the six doubles of the `AABB` compared bit-for-bit, per thread, 4096
direct-mapped slots. `AABB` is a value type, so an equal bit pattern is the same
box — the cache cannot return a wrong shape for a different box, a collision only
costs a miss.

Measured effect: hit rate **88.4%** on 1.12M lookups per 2400 ticks, and the whole
stack goes from 6.81% to 26.73% less allocation. That is far more than the 7.8%
sample share suggested, which is consistent with `Shapes.create` being the
allocator for a large part of the `ArrayVoxelShape` / `OffsetDoubleList` /
`double[]` traffic attributed to other sites in the profile.

This mixin is `require = 0` because it is an optimization, not a measurement: on a
Minecraft version where the method signature differs it must stay out of the way
rather than refuse to load. The counter inside it stays active in both A/B runs so
the two runs still prove they did the same work; only the cache is behind the flag.

### Tail latency — what the allocation drop actually bought

Bytes per tick is what this project optimises; it is not what a player feels. So the
probe records the wall time of every measured tick and every GC pause inside it,
for exactly the ticks whose allocation was counted.

Run `46309986740`, all three caches on, 2400 measured ticks each:

```
                    baseline      optimized     change
alloc B/tick        883,967       639,738       -27.63%
tick p50            2.84 ms       3.23 ms
tick p99            4.85 ms       5.53 ms       +14.0%  (gate is +25%)
tick max            19.15 ms      8.62 ms       -55%
GC pauses           5             4
GC total pause      54.0 ms       12.0 ms       -78%
GC max pause        16.00 ms      3.00 ms       -81%
```

The honest reading, because this is the part that is easy to oversell:

- **The GC numbers moved a lot.** Total pause time fell 78%, and the single worst
  pause fell from 16 ms to 3 ms. That is the change a player would notice as a
  stutter going away, and it is the first result in this project that is about
  latency rather than throughput.
- **p99 got slightly worse.** 4.85 → 5.53 ms, +14%. It passes the +25% gate, but it
  is not an improvement and this document does not call it one. The most likely
  cause is the cache probe itself: three hash-and-compare lookups on the hottest
  collision path cost a fixed amount per call, and 2400 ticks is short enough that
  CI runner noise is a real part of the difference too. The earlier two-cache run
  showed +2.4% on the same metric, so the direction is consistent.
- **Worst tick improved a lot** (19.15 → 8.62 ms) while p99 got a little worse. That
  is consistent with the GC reading: the tail was dominated by a 16 ms collection,
  and with less garbage the collection is 3 ms — but the median tick now pays for
  the lookups.

So: 27.63% less allocation, and 78% less time in GC, at the cost of a few hundred
microseconds on the typical tick. That is a good trade for a server, and a bad one
would be the reverse — which is why the p99 gate exists and why the numbers are
written down together instead of only the flattering one.

At 200 entities on superflat the server is not GC-bound: five young collections in
2400 ticks, worst pause 16 ms. The tail would matter far more on a real world with
thousands of entities and a small heap; this rig cannot prove that, and this
document does not claim it.

### `aabb-inflate-cache` — the last 0.9 points, and the GC win

`AABB#inflate(double)`, the top plain-object allocator left once both shape caches
were on (5.5% of samples). Collision scanning inflates the same entity box by the
same epsilon every tick, and each call builds a new immutable `AABB`.

Key is the six coordinates of the receiver plus the amount, per thread, 4096
direct-mapped slots. A hit rate of **88.6%** on 2.25M lookups per 2400 ticks.

On its own the allocation gain over the two-cache stack is small (26.73% → 27.63%),
because the site is only 5.5% of samples. The GC numbers are where it shows: this is
the change that took the worst pause from 16 ms to 3 ms.

### Repeatability, and the default

The same stack was measured five times end to end, on different CI runners:

| run | baseline B/tick | optimized B/tick | drop | p99 change | GC total |
| --- | --- | --- | --- | --- | --- |
| `46306283102` (2 caches) | 860,280 | 629,163 | 26.73% | +2.4% | 45.0 → 22.0 ms |
| `46309986740` (3 caches) | 883,967 | 639,738 | 27.63% | +14.0% | 54.0 → 12.0 ms |
| `46311257715` (3 caches, default on) | 869,043 | 643,608 | 25.94% | +13.6% | 62.0 → 10.0 ms |
| `46313738905` (+ parity test code) | 851,912 | 723,459 | 15.08% | +13.7% | 37.0 → 37.0 ms |
| `46314891246` (same code as above) | 844,124 | 718,488 | 14.88% | +12.7% | 9.0 → 50.0 ms |

The absolute bytes move by a few percent between runners — shared CI hardware — and
the drop is not a constant either: three runs landed at 25.9–27.6%, then two more at
15.08% and 14.88%. That is the honest width of the measurement, and it is why the
number quoted anywhere above is a range with every run listed, not one flattering
figure.

The two groups are not noise around one mean — they are two clusters, and the split is
visible in a single phase rather than in the caches. In the 26–28% runs the optimized
entity phase allocates 709–713 KB/tick; in the 15% runs it allocates 810 KB/tick,
with the same code and the same hit rates (move 89.7–92.3%, create 86.2–89.1%,
inflate 87.7–88.3%). Baseline entity allocation barely moved (958–994 KB/tick).

The allocation profile names the culprit, and it is not Minecraft: in the 15% runs
`org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable` is the **#2
allocating class in the optimized run at 9.9% of samples (~179 MB per 2400 ticks,
~74 KB/tick)**, and in the baseline run of the same job it is nowhere near the top of
the list. That
74 KB/tick is the gap between the two clusters, and it is garbage this mod creates.

The mechanism: a `@Inject(..., cancellable = true)` handler cannot reuse its
`CallbackInfo` instance, because that instance carries the return value and the
cancelled flag, so one is allocated per call. All three caches are HEAD-cancellable,
so every miss pays for one. HotSpot's escape analysis can scalar-replace it once the
handler is inlined into the caller, and whether that happened before the measurement
window is exactly the kind of thing that differs between two runs on shared hardware
— which is why the same jar lands in two clusters.

The arithmetic checks out. The three caches are entered about 8.5M + 1.1M + 2.2M
≈ 11.8M times per 2400 ticks, i.e. ~4,900 cancellable injections per tick, and a
`CallbackInfoReturnable` is on the order of 16 bytes: ~78 KB/tick of predicted garbage
against ~74 KB/tick measured. That is not a coincidence, it is the bill for cancelling
on a hot path.

This is not fixed in this commit, and the reason is worth stating: **cancellation is
what makes the caches pay.** A non-cancellable injection can read the result but cannot
skip the work, so vanilla would still build the shape and the allocation saving would
be exactly zero — the "moved the samples somewhere else" failure this document already
warns about. So the fix is not "make it non-cancellable"; it is to cancel fewer times,
or at a coarser level, so that one cancellation covers many shapes. Until that is
built and measured, the honest statement is: **15–28% less allocation, and the lower
end is the number this mod is costing itself.**

The GC column is worse than noisy, and the last two runs are why this section got
rewritten. Run 4 was a wash (37.0 → 37.0 ms), run 5 went the wrong way (9.0 →
50.0 ms) — the optimized run collected **more** total pause time than the baseline,
with code that had not changed. The cause is sample size, not the cache: three to
seven young collections inside 2400 ticks on a shared runner is a handful of events,
and one 17 ms collection landing inside the measured window swings the total by more
than the whole optimization is worth. So the GC total is **not** a reliable per-run
signal at this scale, and the earlier phrasing ("always falls by more than three
quarters") was overclaimed — three runs agreed, two did not, and three-out-of-five is
not a law.

What survives all five runs is the one thing that is a direct count rather than a
timing: **bytes per tick falls, every run, by 15–28%**, with every cache above 86% hit
rate and every baseline cache cold. That is the result this document stands on. The
GC pause numbers are reported because they are interesting, and flagged because they
are not yet trustworthy: proving the tail needs longer runs and many more collections,
which this rig does not do.

The last run also verified the shipped default: the optimizations are **on** unless
`-Dgclab.optimize=false` is passed, so the jar does something when a user drops it
into `mods/`. CI opts the baseline out explicitly and asserts every cache stayed
cold, which is the check that keeps the A/B honest.

## Correctness, not just speed

An allocation A/B proves a cache is fast. It proves nothing about whether the cache
is **right**, and a superflat world cannot even tell: every block there is a full
cube, so a memo returning the wrong shape would still leave everything in the same
place.

So there is a second job, `parity`, on the same jar. It builds an obstacle field of
genuine non-cube collision shapes — stairs, smooth slabs, fences, cobble walls,
chests, cauldrons, hoppers, composters, water, scaffolding — summons the same mobs
onto it, and compares a fingerprint of the collision world between the baseline run
and the optimized run. **3174 probes, 745 of them returning collisions, and the two
runs are byte-identical**, while the optimized run's caches served 2.5M `move`,
354k `create` and 685k `inflate` lookups. Run `46313738905`.

Getting that test right took two failed attempts, both worth recording because both
looked like a mod bug and were a test bug:

### The fingerprint that compared the wrong thing

The first version printed each entity's block, ground state and bounding box, sorted
by UUID. It failed with every line differing. Two reasons:

- `/summon` mints a **random UUID** per entity, so the sort key differed between runs
  and the two lists were in different orders;
- mob AI draws from a **per-entity random source**, so two identical worlds produce
  genuinely different wandering. The positions were *supposed* to differ.

A test that fails on correct code is worse than no test: it trains you to ignore it.
The fix was to stop fingerprinting the things that are allowed to vary and fingerprint
the thing the caches actually touch — the collision query itself. For a deterministic
grid of boxes it prints the collision count and whether the box is free. No UUIDs, no
AI, no randomness: a pure function of block states, computed through exactly the path
the three memos serve.

### The world that was not static

Random ticks were still on in terrain mode, so grass could spread and change a block
state between the two runs. Collision results would then differ for a reason that has
nothing to do with the mod. Terrain mode now sets `randomTickSpeed 0`; the allocation
measurement keeps it at 20, because there it is real work worth measuring.

The job also refuses to pass on a vacuous result: it requires the fingerprint to
contain solid blocks and at least one probe that returned a collision. A fingerprint
of 3174 empty cells would diff clean and prove nothing.

## Rejected, and why

### `voxelshape-move-cache`, first attempt — reported as inert, actually broken

The first version measured 1 hit in 14 lookups and was written off. The cache was
fine; the bookkeeping was not. The hit path called
`CallbackInfoReturnable.setReturnValue`, which returns from the target method
immediately and therefore never runs the `@At("RETURN")` injector. The depth
counter that the return injector was supposed to decrement stayed at 1, so every
call after the first hit bailed out at `depth != 1`. One line — undoing the depth
increment on the hit path — turned 1 hit into 7.4 million.

The lesson is in the code as a comment, because it is the kind of bug that reads as
"the optimization does not work" and gets a working idea thrown away.

### Entity phase hooked at the wrong level — 80% "unattributed", all artefact

`Entity#tick` is overridden by `LivingEntity`, `Mob` and every concrete mob, so an
`@Inject` on the base class only ever saw entities that did not override it. The
summoned zombies never matched, the entity phase reported a fraction of the real
work, and the remainder showed up as 80% "unattributed" — which looks like a
finding and was a bug. `ServerLevel#tickNonPassenger` is the loop the server
actually drives every entity through; hooking it moved the entity phase from 9% to
94% of the tick.

## Going one level down: why vanilla makes this much garbage

The first three caches were aimed at *call sites*: they made `VoxelShape.move`,
`Shapes.create` and `AABB.inflate` stop rebuilding values. The allocation profile
says that was only half the story, because the biggest single source is not a
call site at all — it is a data structure being rebuilt on every read.

Ranked by sample count on the real server, baseline run, all three caches off:

| rank | class | samples | what creates it |
| --- | --- | --- | --- |
| 1 | `AABB` | 9.7% | every box operation returns a new one |
| 2 | `OffsetDoubleList` | 9.1% | **`CubeVoxelShape#getCoords`, one per call per axis** |
| 3 | `Vec3` | 8.5% | entity motion |
| 4 | `CubePointRange` | 6.8% | **same method, the range inside the offset list** |
| 5 | `BlockPos` | 6.7% | positions |
| 6 | `ArrayVoxelShape` | 5.7% | shape construction |

Ranks 2 and 4 are one method. `CubeVoxelShape#getCoords` does
`new OffsetDoubleList(this.shape.getCoords(axis), offset)` on **every call**, and
collision scanning asks for the same axis of the same shape thousands of times per
tick, uses the list, and throws it away. Together that is **15.9% of all allocation
samples from a read path that has no reason to allocate at all** — the data it
returns is a range plus a constant, both immutable.

### `shape-coords-cache` — 99.4% hit rate, and it is not a coincidence

Key is (shape identity, axis). Value is the `DoubleList` vanilla built. Nothing in
vanilla writes through `DoubleList`, `CubePointRange` is a range over immutable data
and `OffsetDoubleList` is that range plus an offset, so handing the same instance to
several readers is handing them the same value.

Measured: **4,622,455 hits / 27,587 misses = 99.4%** on the real server. That is the
number that matters — this is not a hot spot with occasional reuse, it is a read
path that asks the same question 167 times for every time the answer changes.

### `aabb-expand-cache` — the same trick on the #1 class

`AABB` is 9.7–14.1% of samples and `expandTowards` is one of the sites producing it:
entity motion asks for the same box grown by the same vector every tick. Pure function
of nine doubles, immutable result. Measured **80.8% hit rate on 1.8M lookups**.

The zero-delta case is deliberately not cached: vanilla returns the receiver itself
there and allocates nothing, so caching it would only add a lookup.

Then it was asked the same question the `move` cache answered: are the misses cold or
collisions? Three builds, same 2400-tick real-terrain rig, `cold`/`conflict` counters on:

| build | entries | hit rate | cold | conflict |
| --- | --- | --- | --- | --- |
| 2 ways x 1024 slots | 2048 | 55.9% | 1,483 | 249,143 |
| 4 ways x 512 slots | 2048 | 58.0% | 649 | 233,801 |
| 4 ways x 1024 slots | 4096 (+162 KB/thread) | 61.7% | 1,433 | 190,219 |

Two things fell out of that table and both are uncomfortable:

- **Associativity helps, but only a little.** Four ways bought ~2 points of hit rate for
  free (same 2048 entries), so that part ships.
- **The table size is not the problem.** Doubling to 4096 entries bought 1.7 more points
  for 162 KB per thread, and **99.25% of the remaining misses were still conflicts**. That
  build was measured and rejected — the CI gate that had asked for 70% failed it, which is
  the gate doing its job rather than the number being quietly dropped.

The honest reading: the working set here is roughly "every box the entity population
produces", and no bounded table covers that. This cache is at its useful limit at 4 ways
x 512 slots. On flat ground it is 93% and pays for itself; on real terrain it is 58% and
what it does not serve, vanilla allocates. The next win on real terrain is elsewhere.

Final A/B with the shipping build (run `47499114276`, five jobs green): roam 461,115 ->
409,145 B/tick (**-11.27%**), expand hit rate 59.5%, chunk_gen drift 0.58%, p99 2.39 ->
2.81 ms (+17.6%), max 12.46 -> 10.78 ms (-13.5%). The run before it (`47497659218`) with
the same build measured -11.06% and a 58.0% hit rate, so ~11% roam and ~58-60% hit rate
are the repeatable numbers; the tail moved in different directions in the two runs.

The zero-delta case is deliberately not cached: vanilla returns the receiver itself
there and allocates nothing, so caching it would only add a lookup.

### Memory: a memo table is not free, so shrink it and report it

Every table is per-thread, and "per-thread" is where a cache quietly becomes a memory
problem: 18 threads × a megabyte is 18 MB of resident heap on a device that may have
2 GB. So the tables were **halved** (13→12, 12→11, 11→10 bits) and the footprint is now
computed and printed instead of assumed:

```
[gclab] cache footprint per thread=587 KB threads=18 total_upper_bound=10 MB
[gclab] heap peak_used=650 MB max=3996 MB (16% of max)
```

587 KB per thread across five tables, allocated lazily — a thread that never runs
collision code never pays. Halving cost hit rate: `move` went 91.0% → 82.2%,
`create` 88.4% → 80.2%, `inflate` 87.7% → 79.4%, and the total drop on the superflat rig
came out at 24.08% in the same run — inside the 15–28% band this document already
established, so the smaller tables did not cost measurable throughput. `coords` barely
noticed at 99.4%.

### Real generated terrain: the first run where p99 improved

Every earlier A/B ran on superflat, where every block is a full cube. That is the
right world for counting allocation and the wrong world for finding out what the mod
does to a player's world. So a fourth CI job generates a normal world (fixed seed,
structures on) and force-loads outward ring by ring while measuring — ring 7 through
ring 16, one every 150 ticks, 33×33 chunks by the end. Chunk generation keeps running
through the measured window instead of finishing during warmup.

Run `46657897206`, roam job, 2400 measured ticks each:

| metric | baseline | optimized | |
| --- | --- | --- | --- |
| allocation | 515,113 B/tick | 452,124 B/tick | **-12.23%** |
| tick p99 | 4.23 ms | 3.10 ms | **-26.7%** |
| tick p50 | 1.75 ms | 1.58 ms | -9.7% |
| tick max | 7.86 ms | 9.95 ms | +27% |
| chunk_gen | 108,979 B/tick | 109,336 B/tick | 0.33% drift (same work) |
| GC total | 36.0 ms | 37.0 ms | wash |

Two things worth saying plainly:

- **p99 fell by a quarter on real terrain, and this is the first run where it did.**
  On superflat p99 got slightly worse every time. The difference is what the tick is
  doing: on flat ground the caches are pure lookup cost with little to save, while
  generating terrain is exactly the workload that hammers `getCoords` and
  `expandTowards`. The `coords` cache at 99.4% is the likely reason.
- **The drop is smaller here (12.2%) than on superflat (24–28%).** Real terrain spends
  more of the tick in chunk generation, which runs on worker threads and is untouched
  by these caches. That is an honest limit of what this approach can reach, and it
  points at where the next work is: the generator side, not the collision side.
- `chunk_gen` drift of 0.33% is the control: both runs generated the same amount of
  terrain, so the comparison is not measuring two different worlds.

The GC total is a wash again, which is consistent with everything above: at this
sample size it is noise, and it is not being quoted as a result.

## CPU, not just allocation: `fluid-ticking-cache`

Everything above was found by counting allocations. This one came from a JFR CPU
profile of the real server, and it is the first optimization here chosen by CPU
share instead of bytes.

| frame | self |
| --- | --- |
| `FluidState.isRandomlyTicking` | 14.64% |
| `BlockBehaviour$BlockStateBase.getCollisionShape` | 8.87% |

`FluidState.isRandomlyTicking` is the body of `ServerLevel.tickChunk`: for every
section that is randomly ticking, vanilla pulls the block state's fluid state and asks
whether that fluid ticks. On real terrain that is ~5.6 million calls per 2400 ticks.

### Why it is safe to memo

Mapped bytecode from the actual jar (`javap -p -c`, not guesswork):

- `ServerLevel.tickChunk` -> `LevelChunkSection.isRandomlyTicking()` -> `BlockState.getFluidState()` -> `FluidState.isRandomlyTicking()`
- `FluidState.isRandomlyTicking()` is literally `getType().isRandomlyTicking()`
- `Fluid.isRandomlyTicking()` returns `false`; `LavaFluid` overrides to `true`; `WaterFluid` inherits `false`
- `BlockStateBase.getFluidState()` is a field read, cached in `initCache()`

So for vanilla fluids the answer is a fixed property of the fluid type, and a
`FluidState` instance is shared per registered state. One `@Unique byte` per state
(0 unknown, 1 false, 2 true) is a few dozen bytes for the whole game.

Modded fluids are never cached: `FluidTickingCache.cacheable` only accepts classes in
`net.minecraft.world.level.material.`, so a fluid whose answer changes at runtime keeps
its own method. The hook also never decides the answer — the stored byte is whatever
vanilla returned.

### A/B, and why the counter had to be split

Counting `isRandomlyTicking` calls proves nothing: the hook still runs on a hit. The
census now counts `queries` at HEAD before any cancel, and `answered` at RETURN, which
a memo hit skips. `answered` is therefore "how often vanilla's body actually ran".

Run `47347564081`, roam job, 2400 ticks each. The next run (`47350884089`) shipped the
same code with docs only and measured 469,225 -> 445,862 B/tick (-4.98%), so treat the
allocation delta on this rig as ~5-9% depending on how much of the window was chunk
generation. The `answered` collapse reproduced exactly (5,661,460 -> 19), which is the
part that is a fact rather than a measurement.

| | baseline | optimized |
| --- | --- | --- |
| allocation | 476,592 B/tick | 433,660 B/tick |
| chunk_gen (control) | 104,504 B/tick | 106,191 B/tick |
| fluid queries | 5,643,501 | 5,667,003 |
| vanilla body ran | 5,643,494 | **19** |
| returned true | 66,283 | 9 |
| tickChunk share of tick | 27.62% | 24.87% |
| cache hits | cold (0) | 459,062, 99.9% |

Gates: query drift <= 5% (0.42%), ticking-section drift <= 2% (0.44%), optimized
`answered` < half of baseline (19 vs 5.6M), share must not regress (it fell 2.75
points). Same run: roam allocation -9.01%, superflat smoke -21.24%, population drift
0.00%, parity 3,174 queries bit-identical.

What this does **not** claim: tickChunk share falling 2.75 points is not a 2.75%
faster server. The share is measured against total tick wall time, which also moves.
The honest statement is that 5.6 million calls into a 14.6%-of-samples method now run
a byte check, and the server did not get slower.

## CPU, the second one: `bitstorage-fast-get`

`SimpleBitStorage.get(int)` begins with
`Validate.inclusiveBetween(0, size - 1, index)`, and `PalettedContainer.get` calls it
once per block read: millions of times per measured window. The arithmetic after the
guard is a shift and a mask; the guard is a commons-lang3 call that cannot be inlined
away and cannot simply be deleted, because an out-of-range index has to keep throwing
the same exception with the same message.

So it is **moved, not removed**. The hook knows the bound the caller already knows, so
in-range indices get a transcription of vanilla's own `cellIndex` multiply-shift plus
`(word >>> offset) & mask`, and out-of-range indices fall through to the original
method and throw exactly what vanilla threw.

A transcription is the kind of thing that is wrong once and then wrong forever, so it
is never trusted on its own. `BitStorageParity` runs vanilla and the fast path on the
same call and compares the returned value: every call in parity mode, one in 64 in
fast mode. CI fails on a single mismatch, and the numbers below are from live server
calls, not from a unit test with hand-picked indices:

| job | calls | compared | mismatches |
| --- | --- | --- | --- |
| parity (`-PgclabBitStorage=parity`) | 55,848,980 | 55,846,479 | 0 |
| roam, fast mode | - | 2,666,999 | 0 |
| server-smoke, fast mode | - | 2,182,668 | 0 |

The baseline runs report `bitstorage mode=off calls=0`, which is the control that says
the fast path was actually off in the A/B reference run.

Same run `47419052627`:

| rig | baseline | optimized | drop |
| --- | --- | --- | --- |
| real terrain roam | 470,317 B/tick | 433,051 B/tick | -7.92% |
| superflat smoke | 870,574 B/tick | 624,666 B/tick | -28.25% |

What this does **not** claim: `get` allocates nothing on a hit, so this is not an
allocation win of its own and it is not quoted as one. It is a call-cost removal, and
its acceptance rests on two things only: 58 million live comparisons with zero
differences, and the full-stack A/B not regressing (roam p99 +22.9%, max +7.43%,
chunk_gen drift 0.71% - inside the gate that already accepts this much noise at
n=2400).

## Open leads

### Allocation, not samples: what is left on real terrain

The same run `47419052627` also printed the allocation call-path census for the
optimized roam run. Top of the list, by estimated bytes:

| site | samples | est. bytes |
| --- | --- | --- |
| `PalettedContainer.reencodeContents` <- `PalettedContainer.pack` | 16.6% | 1.91 GB |
| `CompoundTag.write` <- `ListTag.write` | 10.3% | 19.5 MB |
| `Level.getBlockRandomPos` <- `ServerLevel.tickChunk` | 5.2% | 110 MB |
| `CollisionGetter.lambda$getBlockCollisionsFromContext$0` | 2.7% | 58.7 MB |
| `InsideBlockEffectApplier$StepBasedCollector.flushStep` | 2.1% + 0.9% | 73 MB |
| `Shapes.createIndexMerger` <- `Shapes.joinIsNotEmpty` | 2.0% | 44.4 MB |

`reencodeContents` is the biggest single allocator and it is **chunk serialisation**, not
collision: a palette re-pack while the chunk is being written. It is on worker threads
during world save and it dwarfs everything the caches touch, so the honest next step on
real terrain is the palette re-pack, not another shape memo. That is a different kind of
work (it needs a buffer reuse contract with `PalettedContainer`), so it is written down
here as the top candidate rather than pretended to be easy.

### CPU samples


Ranked by measured sample count on the real server, **after** both caches are on,
for the next pass:

| site | samples | note |
| --- | --- | --- |
| `InsideBlockEffectApplier$StepBasedCollector.flushStep` | 5.6% | `Object[]` per step batch; now #1 |
| `BlockPos.atY` | 4.2% | from `Entity.getOnPos`, one immutable pos per tick |
| `CollisionGetter.findSupportingBlock` | 4.1% | called from `Entity.checkSupportingBlock` |
| `VoxelShape.move` | 3.8% | the fractional-offset remainder the cache cannot serve |
| `AABB.expandTowards` | 3.7% | pure function of box + vector, cacheable like inflate |
| `CallbackInfoReturnable` | up to 9.9% | our own cost; removable only by cancelling less, not by cancelling differently |
| `CollisionGetter.lambda$getBlockCollisionsFromContext$0` | 3.2% | iterator lambda per collision scan |

`AABB` is now 13.8% of samples by class, spread over `expandTowards`,
`EntityDimensions.makeBoundingBox`, `AABB.ofSize`, `Entity.setDeltaMovement` and
`Entity.oldPosition` — so the next step is another pure-function memo on the AABB
family rather than another shape cache.

`VoxelShape.move` and `Shapes.create` are gone from the top of the optimized
profile, which is the point: the cache did not just move the samples elsewhere in
the same methods.

The rule stays the same: count the calls first, then decide whether the site is
cacheable. A high sample count can mean "called a million times with tiny objects"
or "called twelve times with huge ones", and only the first kind can be memoised.
