package dev.gclab.mixin;

import dev.gclab.core.Opt;
import dev.gclab.core.ShapeMoveCache;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Reuses the result of {@code VoxelShape.move} for repeated whole-block offsets.
 *
 * <p>Counted on a real server before being written: 8,203,305 whole-block
 * {@code move} calls in 2400 ticks, and 53 fractional ones. That is about 3400
 * calls per tick asking for a shape that vanilla rebuilds from scratch every time.
 *
 * <p>Only active when {@code -Dgclab.optimize=true}, so the same jar can measure
 * the server with the optimization off and on, and the difference between the two
 * runs is the only evidence that counts.
 *
 * <p>The depth counter exists because a disjoint shape's {@code move} re-enters
 * {@code move} for its parts. Only the outermost frame that passed the whole-block
 * filter may record the key or store a result; an inner frame doing so would file a
 * child shape under the parent's key, which is a wrong-answer bug, not a slow one.
 *
 * <p>The hit path decrements the depth counter by hand. {@code setReturnValue}
 * returns from the method immediately, so the {@code @At("RETURN")} injector never
 * runs for that invocation — and an earlier version of this class forgot that,
 * leaving the depth counter stuck at 1 after the first hit. Every later call then
 * bailed out at {@code depth != 1}, the cache served exactly one hit out of
 * fourteen lookups, and the optimization was written off as useless when it had
 * simply been switched off by its own bookkeeping.
 *
 * <p>{@code require = 1} on purpose. This is an optimization, not a measurement
 * hook, so if the target method changes shape the mod must fail at load instead of
 * quietly doing nothing while the log still claims an improvement.
 */
@Mixin(VoxelShape.class)
public abstract class VoxelShapeMoveMixin {

    /** [0..2] pending key, [3] live depth, [4] depth that owns the pending key or -1. */
    @Unique
    private static final ThreadLocal<int[]> GCLAB_STATE =
            ThreadLocal.withInitial(() -> new int[] {0, 0, 0, 0, -1});

    @Unique
    private static final ThreadLocal<VoxelShape> GCLAB_SELF = new ThreadLocal<>();

    @Inject(method = "move(DDD)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void gclab$moveHead(double x, double y, double z, CallbackInfoReturnable<VoxelShape> cir) {
        if (!Opt.enabled()) return;

        int[] state = GCLAB_STATE.get();
        int depth = ++state[3];

        // Nested calls only keep the depth counter honest.
        if (depth != 1) return;
        if (x != Math.floor(x) || y != Math.floor(y) || z != Math.floor(z)) return;
        if (!ShapeMoveCache.inRange(x, y, z)) return;

        VoxelShape self = (VoxelShape) (Object) this;
        int ix = (int) x;
        int iy = (int) y;
        int iz = (int) z;

        VoxelShape cached = ShapeMoveCache.get(self, ix, iy, iz);
        if (cached != null) {
            // This invocation returns right here, so the RETURN injector will not
            // run: undo our own depth increment before handing the value back.
            state[3]--;
            cir.setReturnValue(cached);
            return;
        }

        state[0] = ix;
        state[1] = iy;
        state[2] = iz;
        state[4] = depth;
        GCLAB_SELF.set(self);
    }

    @Inject(method = "move(DDD)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("RETURN"), require = 1)
    private void gclab$moveReturn(double x, double y, double z, CallbackInfoReturnable<VoxelShape> cir) {
        if (!Opt.enabled()) return;

        int[] state = GCLAB_STATE.get();
        if (state[3] <= 0) return;

        if (state[4] == state[3]) {
            state[4] = -1;
            VoxelShape self = GCLAB_SELF.get();
            GCLAB_SELF.remove();
            if (self != null) {
                ShapeMoveCache.put(self, state[0], state[1], state[2], cir.getReturnValue());
            }
        }
        state[3]--;
    }
}