package dev.gclab.mixin;

import dev.gclab.core.Counters;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts {@code Shapes.create(AABB)} calls.
 *
 * <p>Second ranked allocation site in a real tick at 8.8% of samples. Unlike
 * {@code move}, this one is called with boxes that repeat within a tick — entity
 * bounding boxes inflated by the same amount, block shapes for the same
 * coordinates — so a memo table is plausible here. The counter decides whether it
 * is worth building: if the call count is high, the cache has something to serve.
 */
@Mixin(Shapes.class)
public abstract class ShapesCreateCounterMixin {

    @Inject(method = "create(Lnet/minecraft/world/phys/AABB;)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("HEAD"), require = 0)
    private static void gclab$countCreate(AABB box, CallbackInfoReturnable<VoxelShape> cir) {
        Counters.shapesCreateAabb++;
    }
}