package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures the per-chunk tick slice, which is where block entities, random ticks
 * and scheduled ticks run.
 *
 * <p>The earlier attempt hooked {@code BlockEntity#tick}, which does not exist:
 * vanilla drives block entities through {@code BlockEntityTicker}, so the mixin
 * never applied and the phase silently reported zero. {@code ServerLevel#tickChunk}
 * is the real per-chunk entry point and always exists.
 */
@Mixin(ServerLevel.class)
public abstract class BlockEntityTickMixin {

    static {
        Phases.attach(Phases.BLOCK_ENTITY);
    }

    @Inject(method = "tickChunk", at = @At("HEAD"), require = 0)
    private void gclab$enterTickChunk(LevelChunk chunk, int randomTickSpeed, CallbackInfo ci) {
        Phases.enter(Phases.BLOCK_ENTITY);
    }

    @Inject(method = "tickChunk", at = @At("RETURN"), require = 0)
    private void gclab$exitTickChunk(LevelChunk chunk, int randomTickSpeed, CallbackInfo ci) {
        Phases.exit(Phases.BLOCK_ENTITY);
    }
}