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
 * <p>Only active when {@code -Dgclab.optimize=true}, so the same jar can measure
 * the server with the optimization off and on, and the difference between the two
 * runs is the only evidence that counts.
 *
 * <p>Whole blocks only. Collision scanning asks "what does this floor block look
 * like one block down" over and over, which repeats exactly; entity motion asks
 * for fractional offsets that never repeat. Restricting to whole numbers keeps
 * the cache from ever being a net loss.
 *
 * <p>State is per thread and depth-guarded. {@code move} runs on chunk worker
 * threads as well as the server thread, and a disjoint shape's {@code move}
 * re-enters {@code move} for its parts — with both whole and fractional offsets.
 * So every entry bumps a depth counter, and only the outermost frame that passed
 * the whole-block filter owns the key and is allowed to store the result. Getting
 * this wrong would store a child shape's result under the parent's key, which is
 * a silent wrong-answer bug rather than a slow one.
 *
 * <p>{@code require = 1} on purpose. This is an optimization, not a measurement
 * hook, so if the target method changes shape the mod must fail at load instead
 * of quietly doing nothing while the log still claims an improvement.
 */
@Mixin(VoxelShape.class)
public abstract class VoxelShapeMoveMixin {

    /** [0..2] pending key, [3] live depth, [4] owner depth or -1. */
    @Unique
    private static final ThreadLocal<int[]> GCLAB_STATE = ThreadLocal.withInitial(() -> new int[] {0, 0, 0, 0, -1});

    @Unique
    private static final ThreadLocal<VoxelShape> GCLAB_SELF = new ThreadLocal<>();

    @Inject(method = "move(DDD)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void gclab$moveHead(double x, double y, double z, CallbackInfoReturnable<VoxelShape> cir) {
        if (!Opt.enabled()) return;

        int[] state = GCLAB_STATE.get();
        int depth = ++state[3];

        if (depth != 1) return;
        if (x != Math.floor(x) || y != Math.floor(y) || z != Math.floor(z)) return;
        if (!ShapeMoveCache.inRange(x, y, z)) return;

        VoxelShape self = (VoxelShape) (Object) this;
        int ix = (int) x;
        int iy = (int) y;
        int iz = (int) z;

        VoxelShape cached = ShapeMoveCache.get(self, ix, iy, iz);
        if (cached != null) {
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