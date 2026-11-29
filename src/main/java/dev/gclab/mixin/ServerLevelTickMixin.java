package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures the whole level tick.
 *
 * <p>{@code ServerLevel#tick} is the outer scope that contains entity ticks,
 * block entity ticks, chunk map work and weather. Measuring it turns the
 * "unattributed" remainder into two honest numbers: how much of the tick the
 * level itself accounts for, and how much is left outside it (network, saves,
 * server bookkeeping).
 *
 * <p>This phase overlaps the other three, so it is reported separately and never
 * added to the attributed sum.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelTickMixin {

    static {
        Phases.attach(Phases.LEVEL);
    }

    @Inject(method = "tick", at = @At("HEAD"), require = 0)
    private void gclab$enterLevelTick(CallbackInfo ci) {
        Phases.enter(Phases.LEVEL);
    }

    @Inject(method = "tick", at = @At("RETURN"), require = 0)
    private void gclab$exitLevelTick(CallbackInfo ci) {
        Phases.exit(Phases.LEVEL);
    }
}