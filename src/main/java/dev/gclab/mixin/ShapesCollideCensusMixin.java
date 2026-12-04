package dev.gclab.mixin;

import dev.gclab.core.CollideCensus;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Measures the real shape count per collision query. Observation only.
 *
 * <p>The iterable is passed through untouched: this hook never calls
 * {@code iterator()} on it, because {@code BlockCollisions} hands out a one-shot
 * iterable and walking it here would silently skip a block for the real caller.
 *
 * <p>{@code require = 0}: if the mapped name changes, the hook does not attach and
 * the census reports zero calls, which the CI gate treats as a failure. A missing
 * measurement must look like a missing measurement.
 */
@Mixin(Shapes.class)
public abstract class ShapesCollideCensusMixin {

    @Inject(method = "collide(Lnet/minecraft/core/Direction$Axis;Lnet/minecraft/world/phys/AABB;Ljava/lang/Iterable;D)D",
            at = @At("HEAD"), require = 0)
    private static void gclab$censusEnter(Direction.Axis axis, AABB box, Iterable<VoxelShape> shapes,
                                          double motion, CallbackInfoReturnable<Double> cir) {
        CollideCensus.enter(shapes);
    }

    @Inject(method = "collide(Lnet/minecraft/core/Direction$Axis;Lnet/minecraft/world/phys/AABB;Ljava/lang/Iterable;D)D",
            at = @At("RETURN"), require = 0)
    private static void gclab$censusExit(Direction.Axis axis, AABB box, Iterable<VoxelShape> shapes,
                                         double motion, CallbackInfoReturnable<Double> cir) {
        CollideCensus.exit();
    }
}
