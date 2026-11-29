package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures packet send/flush work.
 *
 * <p>Two candidate entry points are hooked because the name differs between
 * versions: {@code flush} batches the queue, {@code send} serialises one packet.
 * Both use {@code require = 0}, so whichever exists attaches and the other is
 * skipped silently. If neither exists the phase prints
 * {@code (hook not attached)} rather than a fake zero.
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

    @Inject(method = "send", at = @At("HEAD"), require = 0)
    private void gclab$enterSend(Packet<?> packet, CallbackInfo ci) {
        Phases.enter(Phases.NETWORK_FLUSH);
    }

    @Inject(method = "send", at = @At("RETURN"), require = 0)
    private void gclab$exitSend(Packet<?> packet, CallbackInfo ci) {
        Phases.exit(Phases.NETWORK_FLUSH);
    }
}