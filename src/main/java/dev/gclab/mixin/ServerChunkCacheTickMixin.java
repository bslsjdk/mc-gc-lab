package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures chunk generation and loading work done per server tick.
 *
 * <p>{@code ServerChunkCache#tick} is where chunk tickets, generation queues and
 * the chunk map are pumped, so it is the right scope for the chunk_gen phase.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheTickMixin {

    static {
        Phases.attach(Phases.CHUNK_GEN);
    }

    @Inject(method = "tick", at = @At("HEAD"), require = 0)
    private void gclab$enterChunkTick(CallbackInfo ci) {
        Phases.enter(Phases.CHUNK_GEN);
    }

    @Inject(method = "tick", at = @At("RETURN"), require = 0)
    private void gclab$exitChunkTick(CallbackInfo ci) {
        Phases.exit(Phases.CHUNK_GEN);
    }
}