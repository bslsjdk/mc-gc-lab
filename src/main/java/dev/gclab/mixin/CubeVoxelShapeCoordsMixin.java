package dev.gclab.mixin;

import dev.gclab.core.CoordsCache;
import dev.gclab.core.Opt;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Serves {@code CubeVoxelShape#getCoords} from a per-thread memo.
 *
 * <p>Why here: {@code OffsetDoubleList} and {@code CubePointRange} are 15.9% of
 * allocation samples combined, and {@code getCoords} is what creates them — one
 * {@code new OffsetDoubleList(range, offset)} per call, per axis, per query. The
 * value is a pure function of the shape instance and the axis, and the returned
 * list is read-only over immutable data, so the same instance can be handed out
 * again.
 *
 * <p>{@code require = 0}: this is an optimization, so on a version where the method
 * has a different shape it must stay out of the way. The CI job asserts the cache
 * actually served, so a silent no-op cannot pass as an improvement.
 */
@Mixin(CubeVoxelShape.class)
public abstract class CubeVoxelShapeCoordsMixin {

    @Inject(method = "getCoords", at = @At("HEAD"), cancellable = true, require = 0)
    private void gclab$coordsHead(Direction.Axis axis, CallbackInfoReturnable<DoubleList> cir) {
        if (!Opt.enabled()) return;

        DoubleList cached = CoordsCache.get((CubeVoxelShape) (Object) this, axis);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "getCoords", at = @At("RETURN"), require = 0)
    private void gclab$coordsReturn(Direction.Axis axis, CallbackInfoReturnable<DoubleList> cir) {
        if (!Opt.enabled()) return;
        CoordsCache.put((CubeVoxelShape) (Object) this, axis, cir.getReturnValue());
    }
}
