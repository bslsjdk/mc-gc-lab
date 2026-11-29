package dev.gclab.mixin;

import dev.gclab.core.Phases;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures packet serialisation, which is where the per-viewer buffers are
 * allocated and filled.
 *
 * <p>{@code Connection#flush} and {@code Connection#send} no longer carry those
 * names in this line, so both hooks failed to apply. {@code PacketEncoder#encode}
 * is the stable point where a packet becomes bytes on the wire, and it exists on
 * every version that has a network stack.
 */
@Mixin(PacketEncoder.class)
public abstract class ConnectionFlushMixin {

    static {
        Phases.attach(Phases.NETWORK_FLUSH);
    }

    @Inject(method = "encode", at = @At("HEAD"), require = 0)
    private void gclab$enterEncode(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf out,
                                   CallbackInfo ci) {
        Phases.enter(Phases.NETWORK_FLUSH);
    }

    @Inject(method = "encode", at = @At("RETURN"), require = 0)
    private void gclab$exitEncode(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf out,
                                  CallbackInfo ci) {
        Phases.exit(Phases.NETWORK_FLUSH);
    }
}