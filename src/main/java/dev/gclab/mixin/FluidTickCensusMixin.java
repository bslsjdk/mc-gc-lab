package dev.gclab.mixin;

import dev.gclab.core.TickChunkCensus;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts how many calls still reach vanilla's body, and what it answered.
 *
 * <p>This hook is on {@code RETURN}, which a memo hit skips because
 * {@code setReturnValue} returns from the method immediately. So the number it
 * produces means "calls the cache could not serve" -- exactly the work the memo
 * removed -- and in a run with the memo off it is the total call count.
 *
 * <p>The total call count is taken by {@code FluidTickingMixin} at {@code HEAD}
 * instead, before it can cancel. Two counters from two hooks, both monotone and both
 * allocation free.
 */
@Mixin(FluidState.class)
public abstract class FluidTickCensusMixin {

    @Inject(method = "isRandomlyTicking()Z", at = @At("RETURN"), require = 0)
    private void gclab$fluidAnswered(CallbackInfoReturnable<Boolean> cir) {
        TickChunkCensus.fluidAnswered(cir.getReturnValueZ());
    }
}
