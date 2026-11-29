package dev.gclab.mixin;

import dev.gclab.core.AabbInflateCache;
import dev.gclab.core.Opt;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Serves repeated {@code AABB.inflate(double)} from {@link AabbInflateCache}.
 *
 * <p>Measured on a real server with both shape caches already on: 5.5% of
 * allocation samples, the top plain-object allocator left in the profile. Collision
 * scanning inflates the same entity box by the same epsilon every tick.
 *
 * <p>{@code require = 0} because this is an optimization, not a measurement: if a
 * future Minecraft changes the signature, the mod must keep working without it
 * rather than fail to load. The miss path falls through to vanilla and stores on
 * return, so the cache is only ever a memo of a value vanilla itself produced.
 *
 * <p>No depth counter is needed here, unlike {@code VoxelShape.move}: {@code inflate}
 * does not re-enter itself, so a hit returning early cannot leave any state behind.
 */
@Mixin(AABB.class)
public abstract class AabbInflateMixin {

    @Inject(method = "inflate(D)Lnet/minecraft/world/phys/AABB;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private void gclab$inflateHead(double amount, CallbackInfoReturnable<AABB> cir) {
        if (!Opt.enabled()) return;
        AABB self = (AABB) (Object) this;
        AABB cached = AabbInflateCache.get(self, amount);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "inflate(D)Lnet/minecraft/world/phys/AABB;",
            at = @At("RETURN"), require = 0)
    private void gclab$inflateReturn(double amount, CallbackInfoReturnable<AABB> cir) {
        if (!Opt.enabled()) return;
        AabbInflateCache.put((AABB) (Object) this, amount, cir.getReturnValue());
    }
}