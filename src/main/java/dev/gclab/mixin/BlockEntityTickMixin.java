package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Measures allocation made by one block entity tick. */
@Mixin(BlockEntity.class)
public abstract class BlockEntityTickMixin {

    static {
        Phases.attach(Phases.BLOCK_ENTITY);
    }

    @Inject(method = "tick", at = @At("HEAD"), require = 0)
    private void gclab$enterBlockEntityTick(CallbackInfo ci) {
        Phases.enter(Phases.BLOCK_ENTITY);
    }

    @Inject(method = "tick", at = @At("RETURN"), require = 0)
    private void gclab$exitBlockEntityTick(CallbackInfo ci) {
        Phases.exit(Phases.BLOCK_ENTITY);
    }
}