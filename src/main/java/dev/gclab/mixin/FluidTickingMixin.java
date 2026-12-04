package dev.gclab.mixin;

import dev.gclab.core.FluidTickingCache;
import dev.gclab.core.Opt;
import dev.gclab.core.TickChunkCensus;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Serves {@code FluidState#isRandomlyTicking} from a one-byte memo on the state.
 *
 * <p>A {@code FluidState} is immutable and shared: there is one instance per registered
 * state, so a byte on it is a cache of a few dozen bytes for the entire game, not a
 * per-call table. 0 means "not computed yet", 1 false, 2 true.
 *
 * <p>The value stored is whatever vanilla returned; this hook never decides the
 * answer. Modded fluids are left alone entirely (see
 * {@link FluidTickingCache#cacheable}), so a fluid whose answer changes at runtime
 * keeps its own method and cannot be frozen by us.
 *
 * <p>The hit path returns through {@code setReturnValue} and therefore skips the
 * {@code @At("RETURN")} injector. That is harmless here because the hit path has
 * nothing to store -- unlike {@code VoxelShape.move}, there is no depth counter to
 * balance, which is the exact bug that made the first shape cache report 1 hit in 14
 * lookups.
 */
@Mixin(FluidState.class)
public abstract class FluidTickingMixin {

    @Unique
    private byte gclab$ticking;

    @Inject(method = "isRandomlyTicking()Z", at = @At("HEAD"),
            cancellable = true, require = 0)
    private void gclab$tickingHead(CallbackInfoReturnable<Boolean> cir) {
        // Counted before the flag check and before any cancel, so the number is the
        // same whether the memo is on or off. Without that, the two runs in the A/B
        // would report different workloads and the comparison would be void.
        TickChunkCensus.fluidQuery();
        if (!Opt.enabled()) return;
        byte cached = gclab$ticking;
        if (cached != 0) {
            FluidTickingCache.hit();
            cir.setReturnValue(cached == 2);
            return;
        }
        // Counted here, not in the store path: a miss is a lookup the cache could not
        // serve, and counting only the first store per state would report a hit rate
        // of 99.99% that says nothing about how much work was actually saved.
        FluidTickingCache.miss();
    }

    @Inject(method = "isRandomlyTicking()Z", at = @At("RETURN"), require = 0)
    private void gclab$tickingReturn(CallbackInfoReturnable<Boolean> cir) {
        if (!Opt.enabled()) return;
        if (gclab$ticking != 0) return;
        FluidState self = (FluidState) (Object) this;
        if (!FluidTickingCache.cacheable(self.getType())) return;
        gclab$ticking = (byte) (cir.getReturnValueZ() ? 2 : 1);
    }
}
