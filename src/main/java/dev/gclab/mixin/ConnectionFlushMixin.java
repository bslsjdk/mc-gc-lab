package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures packet flush work per tick.
 *
 * <p>{@code Connection#flush} is the point where queued packets are serialised
 * and handed to the channel, which is where per-viewer buffer copies show up.
 */
@Mixin(Connection.class)
public abstract class ConnectionFlushMixin {

    static {
        Phases.attach(Phases.NETWORK_FLUSH);
    }

    @Inject(method = "flush", at = @At("HEAD"), require = 0)
    private void gclab$enterFlush(CallbackInfo ci) {
        Phases.enter(Phases.NETWORK_FLUSH);
    }

    @Inject(method = "flush", at = @At("RETURN"), require = 0)
    private void gclab$exitFlush(CallbackInfo ci) {
        Phases.exit(Phases.NETWORK_FLUSH);
    }
}