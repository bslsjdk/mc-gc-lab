package dev.gclab.mixin;

import dev.gclab.core.Counters;
import dev.gclab.core.Opt;
import dev.gclab.core.ShapeCreateCache;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts {@code Shapes.create(AABB)} and, when enabled, serves repeated boxes from
 * {@link ShapeCreateCache}.
 *
 * <p>Second ranked allocation site on a real server at 8.8% of samples and
 * 1,119,705 calls in 2400 ticks. The counter stays active in both A/B runs so the
 * two runs prove they did the same amount of work; only the cache is behind the
 * flag.
 *
 * <p>The hit path returns before the {@code @At("RETURN")} injector would run, so
 * it must not leave any state behind — and it does not, because the cache stores on
 * a miss only and the miss path falls through to vanilla and stores on return.
 */
@Mixin(Shapes.class)
public abstract class ShapesCreateCounterMixin {

    @Inject(method = "create(Lnet/minecraft/world/phys/AABB;)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void gclab$countCreate(AABB box, CallbackInfoReturnable<VoxelShape> cir) {
        Counters.shapesCreateAabb++;
        if (!Opt.enabled()) return;
        VoxelShape cached = ShapeCreateCache.get(box);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "create(Lnet/minecraft/world/phys/AABB;)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("RETURN"), require = 0)
    private static void gclab$storeCreate(AABB box, CallbackInfoReturnable<VoxelShape> cir) {
        if (!Opt.enabled()) return;
        ShapeCreateCache.put(box, cir.getReturnValue());
    }
}