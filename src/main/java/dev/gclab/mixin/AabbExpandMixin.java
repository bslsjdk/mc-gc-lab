package dev.gclab.mixin;

import dev.gclab.core.AabbExpandCache;
import dev.gclab.core.Opt;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Memoises {@link AABB#expandTowards} for both overloads.
 *
 * <p>{@code AABB} is the top allocating class on the measured server, and
 * {@code expandTowards} is one of the sites that produce it: entity motion asks for
 * the same box grown by the same vector every tick. Pure function, immutable result,
 * so the cache can only ever return a value vanilla itself produced for that exact
 * input.
 *
 * <p>{@code require = 0} for the same reason as the other caches: an optimization
 * must degrade to vanilla, not refuse to load. CI asserts the cache served.
 */
@Mixin(AABB.class)
public abstract class AabbExpandMixin {

    @Inject(method = "expandTowards(DDD)Lnet/minecraft/world/phys/AABB;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private void gclab$expandDDDHead(double dx, double dy, double dz,
                                     CallbackInfoReturnable<AABB> cir) {
        if (!Opt.enabled()) return;
        if (dx == 0.0 && dy == 0.0 && dz == 0.0) return;
        AABB self = (AABB) (Object) this;
        AABB cached = AabbExpandCache.get(self, dx, dy, dz);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "expandTowards(DDD)Lnet/minecraft/world/phys/AABB;",
            at = @At("RETURN"), require = 0)
    private void gclab$expandDDDReturn(double dx, double dy, double dz,
                                       CallbackInfoReturnable<AABB> cir) {
        if (!Opt.enabled()) return;
        if (dx == 0.0 && dy == 0.0 && dz == 0.0) return;
        AABB out = cir.getReturnValue();
        // Vanilla returns the receiver itself for a zero delta; never cache that,
        // or the table fills with self-references for no saving.
        if (out == (Object) this) return;
        AabbExpandCache.put((AABB) (Object) this, dx, dy, dz, out);
    }

    @Inject(method = "expandTowards(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/AABB;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private void gclab$expandVecHead(Vec3 v, CallbackInfoReturnable<AABB> cir) {
        if (!Opt.enabled()) return;
        if (v == null) return;
        AABB self = (AABB) (Object) this;
        AABB cached = AabbExpandCache.get(self, v.x, v.y, v.z);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "expandTowards(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/AABB;",
            at = @At("RETURN"), require = 0)
    private void gclab$expandVecReturn(Vec3 v, CallbackInfoReturnable<AABB> cir) {
        if (!Opt.enabled()) return;
        if (v == null) return;
        AABB out = cir.getReturnValue();
        if (out == (Object) this) return;
        AabbExpandCache.put((AABB) (Object) this, v.x, v.y, v.z, out);
    }
}
