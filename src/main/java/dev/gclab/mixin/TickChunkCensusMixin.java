package dev.gclab.mixin;

import dev.gclab.core.TickChunkCensus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Times the whole chunk random-tick pass. Observation only.
 *
 * <p>{@code require = 0}: if the signature ever changes the hook does not attach and
 * the census prints zero calls, which the CI gate treats as a failed measurement
 * instead of silently reporting "random ticking is free".
 */
@Mixin(ServerLevel.class)
public abstract class TickChunkCensusMixin {

    @Inject(method = "tickChunk(Lnet/minecraft/world/level/chunk/LevelChunk;I)V",
            at = @At("HEAD"), require = 0)
    private void gclab$tickChunkHead(LevelChunk chunk, int randomTickSpeed, CallbackInfo ci) {
        TickChunkCensus.enterChunk();
    }

    @Inject(method = "tickChunk(Lnet/minecraft/world/level/chunk/LevelChunk;I)V",
            at = @At("RETURN"), require = 0)
    private void gclab$tickChunkReturn(LevelChunk chunk, int randomTickSpeed, CallbackInfo ci) {
        TickChunkCensus.exitChunk();
    }
}
