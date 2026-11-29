package dev.gclab.mixin;

import dev.gclab.core.Counters;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts {@code VoxelShape.move} calls, split by offset kind.
 *
 * <p>This exists because the first optimization attempt was aimed at the wrong
 * shape of hot spot. The JFR profile put {@code VoxelShape.move} at 12.7% of
 * allocation samples, so a memo table was built for it — and on a real server it
 * matched 14 times in 2400 ticks. The samples come from a handful of calls that
 * each build a large shape (fractional offsets from entity motion), not from many
 * repeated identical calls. A cache can only help the second kind.
 *
 * <p>So the counter separates the two cases. {@code move_whole} is what a memo
 * table could ever serve; {@code move_fractional} is the part it cannot. If whole
 * calls are rare, no cache belongs here and the effort goes elsewhere.
 *
 * <p>Counting only, no cancellation, no state: it cannot change behaviour and it
 * cannot allocate.
 */
@Mixin(VoxelShape.class)
public abstract class ShapeCallCounterMixin {

    @Inject(method = "move(DDD)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            at = @At("HEAD"), require = 0)
    private void gclab$countMove(double x, double y, double z, CallbackInfoReturnable<VoxelShape> cir) {
        if (x == Math.floor(x) && y == Math.floor(y) && z == Math.floor(z)) {
            Counters.moveWhole++;
        } else {
            Counters.moveFractional++;
        }
    }
}