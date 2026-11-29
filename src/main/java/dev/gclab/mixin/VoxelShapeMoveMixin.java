package dev.gclab.mixin;

import dev.gclab.core.Opt;
import dev.gclab.core.ShapeMoveCache;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Serves {@code VoxelShape#move} from a per-thread memo instead of rebuilding the
 * shape every time.
 *
 * <p>Vanilla allocates a fresh {@code ArrayVoxelShape} and three
 * {@code OffsetDoubleList}s per call, and collision scanning calls it for every
 * block under every moving entity. The allocation profile ranks those classes in
 * the top fifteen, which is why this is the first real optimization and not a
 * guess.
 *
 * <p>Off by default: with {@code -Dgclab.optimize=false} the mixin returns
 * immediately, so the same build measures both the baseline and the optimized
 * run.
 */
@Mixin(VoxelShape.class)
public abstract class VoxelShapeMoveMixin {

    @Inject(method = "move(DDD)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private void gclab$cachedMove(double x, double y, double z, CallbackInfoReturnable<VoxelShape> cir) {
        if (!Opt.enabled()) return;
        VoxelShape self = (VoxelShape) (Object) this;
        VoxelShape hit = ShapeMoveCache.get(self, x, y, z);
        if (hit != null) {
            cir.setReturnValue(hit);
        }
    }

    @Inject(method = "move(DDD)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("RETURN"), require = 0)
    private void gclab$storeMove(double x, double y, double z, CallbackInfoReturnable<VoxelShape> cir) {
        if (!Opt.enabled()) return;
        ShapeMoveCache.put((VoxelShape) (Object) this, x, y, z, cir.getReturnValue());
    }
}