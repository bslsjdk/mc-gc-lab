package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures allocation made by one entity tick.
 *
 * <p>{@code require = 0} on purpose: if the target build renames or removes the
 * method, this hook must not crash the game. Instead it never reports, and
 * {@code Phases} prints {@code (hook not attached)} for that phase, which is a
 * loud, visible failure of the measurement rather than a silent one.
 */
@Mixin(Entity.class)
public abstract class EntityTickMixin {

    static {
        Phases.attach(Phases.ENTITY);
    }

    @Inject(method = "tick", at = @At("HEAD"), require = 0)
    private void gclab$enterEntityTick(CallbackInfo ci) {
        Phases.enter(Phases.ENTITY);
    }

    @Inject(method = "tick", at = @At("RETURN"), require = 0)
    private void gclab$exitEntityTick(CallbackInfo ci) {
        Phases.exit(Phases.ENTITY);
    }
}