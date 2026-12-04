package dev.gclab.mixin;

import dev.gclab.core.TickChunkCensus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts sections scanned by the random-tick pass and how many are actually ticking.
 *
 * <p>The skip rate matters: {@code tickChunk} walks every section of every ticking
 * chunk and asks this question first. If most sections answer no, the loop itself is
 * the cost and no per-block optimisation can touch it.
 */
@Mixin(LevelChunkSection.class)
public abstract class SectionTickCensusMixin {

    @Inject(method = "isRandomlyTicking()Z", at = @At("RETURN"), require = 0)
    private void gclab$sectionTicking(CallbackInfoReturnable<Boolean> cir) {
        TickChunkCensus.section(cir.getReturnValueZ());
    }
}
