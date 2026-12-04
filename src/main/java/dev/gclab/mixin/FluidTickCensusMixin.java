package dev.gclab.mixin;

import dev.gclab.core.TickChunkCensus;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts {@code FluidState.isRandomlyTicking} queries and their true answers.
 *
 * <p>This is the method the CPU sampler ranked first. Its body is
 * {@code getType().isRandomlyTicking()}, and only {@code LavaFluid} returns true, so a
 * world full of water answers false almost every time while still paying a virtual
 * dispatch per random-tick block. Whether that dispatch is worth caching depends on
 * the call count, which is exactly what this counts.
 *
 * <p>Not cancellable, not memoised here: this run only measures.
 */
@Mixin(FluidState.class)
public abstract class FluidTickCensusMixin {

    @Inject(method = "isRandomlyTicking()Z", at = @At("RETURN"), require = 0)
    private void gclab$fluidTicking(CallbackInfoReturnable<Boolean> cir) {
        TickChunkCensus.fluidQuery(cir.getReturnValueZ());
    }
}
