# Method

## The number that matters

GC pause frequency is roughly

```
pause_rate ~= allocation_rate / heap_headroom
```

`heap_headroom` is fixed by the device (a phone gives you 1-2 GB, no negotiation).
So the only lever is `allocation_rate`. Reducing CPU time does not reduce it. That
is why "faster algorithm" mods do not fix stutter on mobile.

## How we measure

`com.sun.management.ThreadMXBean#getCurrentThreadAllocatedBytes` returns bytes
handed out by the TLAB for the calling thread. It is cheap, exact enough for
per-tick accounting, and available on HotSpot without any agent. We sample it
around a region, subtract, and report bytes per iteration.

This is not an estimate. It is the number the GC will actually have to collect.

## What counts as fixed

- **Zero allocation in steady state.** First iteration may allocate (array growth,
  lazy init). Steady state may not. The benchmark warms up, then measures.
- **Identical output.** Checksum parity against the baseline.
- **No hidden boxing.** `Integer`, `Double`, `Vec3`, lambdas capturing locals, and
  `String.format` in hot paths are all allocation sites. The probe finds them; the
  fix is a primitive or a reused mutable object.

## Escalation order

1. Reuse a mutable object (cheapest, no API change).
2. Structure-of-arrays instead of an array of objects.
3. Primitive collections instead of boxed ones.
4. Pool, when the object genuinely must exist.
5. Off-heap `MemorySegment`, when the data is large and long-lived and Java should
   never see it.

Step 5 is the only one that removes the data from the GC's accounting entirely.
It is also the only one nobody in the modding ecosystem has shipped at scale, which
is where the real differentiation is.
