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

### Current stack — 26.73% less allocation

Both caches enabled, real server, run `46306283102`:

```
baseline:  860,280 B/tick   entity calls=40000
optimized: 629,163 B/tick   entity calls=40000
drop: 26.73%   population drift: 0.00% (40000 vs 40000)
move   cache: hits=7,584,446 misses=781,611 hitRate=90.6%
create cache: hits=989,925   misses=129,787 hitRate=88.4%
baseline caches: hits=0 misses=0 for both   (the flag really was off)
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

Run `46308206151`, both caches on, 2400 measured ticks each:

```
                    baseline      optimized
alloc B/tick        836,509       633,218      -24.30%
tick p50            2.78 ms       3.11 ms
tick p99            5.35 ms       5.48 ms      +2.4%  (gate is +25%)
tick max            19.62 ms      20.62 ms
GC pauses           3             4
GC total pause      45.0 ms       22.0 ms      -51%
GC max pause        15.00 ms      16.00 ms
```

The honest reading: the allocation drop is real and reproducible (24.30% here,
26.73% in the earlier run — the spread is run-to-run noise on a shared CI runner),
GC **total** pause time halves, and the tick-time tail does not improve. p99 moves
by 0.13 ms, which is inside the noise of a 2400-tick sample, and the p99 gate at
+25% exists only to catch a cache that turns a cheap allocation into an expensive
lookup.

That is worth saying plainly rather than dressing up: at 200 entities on superflat,
the server is not GC-bound — three or four young collections in 2400 ticks, worst
pause 16 ms. Removing a quarter of the garbage removes half the pause budget, but
there was almost nothing to remove. The tail would matter on a real world with
thousands of entities and a small heap; this rig cannot prove that, and this
document does not claim it.

The gate is on p99 rather than on the average for that reason: an optimization that
lowers average allocation while making the worst tick slower is a bad trade, and CI
now fails it.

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

## Open leads

Ranked by measured sample count on the real server, **after** both caches are on,
for the next pass:

| site | samples | note |
| --- | --- | --- |
| `CollisionGetter.findSupportingBlock` | 5.6% | called from `Entity.checkSupportingBlock`, was 3.7% before |
| `AABB.inflate` | 5.1% | now the top plain-object allocator; produces a new AABB per call |
| `BlockPos.atY` | 4.4% | from `Entity.getOnPos`, one immutable pos per tick |
| `InsideBlockEffectApplier$StepBasedCollector.flushStep` | 4.2% | `Object[]` per step batch |
| `CollisionGetter.lambda$getBlockCollisionsFromContext$0` | — | iterator lambda per collision scan |

`VoxelShape.move` and `Shapes.create` are gone from the top of the optimized
profile, which is the point: the cache did not just move the samples elsewhere in
the same methods.

The rule stays the same: count the calls first, then decide whether the site is
cacheable. A high sample count can mean "called a million times with tiny objects"
or "called twelve times with huge ones", and only the first kind can be memoised.
