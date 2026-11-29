package dev.gclab.mixin;

import dev.gclab.core.Phases;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures allocation made by one entity tick.
 *
 * <p>This used to hook {@code Entity#tick}. That was wrong and it was wrong
 * silently: {@code Entity#tick} is overridden by {@code LivingEntity},
 * {@code Mob} and every concrete mob, so an {@code @Inject} on the base class only
 * ever sees entities that did not override it. The zombies in the load never
 * matched, the entity phase reported a fraction of the real work, and the
 * remainder showed up as 80% "unattributed" — a number that looks like a finding
 * but was an artefact of the hook.
 *
 * <p>{@code ServerLevel#tickNonPassenger} is the loop the server actually drives
 * every entity through, whatever its class hierarchy looks like. Hooking there
 * counts every entity exactly once.
 *
 * <p>{@code require = 0} on purpose: if the target build renames or removes the
 * method, this hook must not crash the game. Instead it never reports, and
 * {@code Phases} prints {@code (hook not attached)} for that phase, which is a
 * loud, visible failure of the measurement rather than a silent one.
 */
@Mixin(ServerLevel.class)
public abstract class EntityTickMixin {

    static {
        Phases.attach(Phases.ENTITY);
    }

    @Inject(method = "tickNonPassenger", at = @At("HEAD"), require = 0)
    private void gclab$enterEntityTick(Entity entity, CallbackInfo ci) {
        Phases.enter(Phases.ENTITY);
    }

    @Inject(method = "tickNonPassenger", at = @At("RETURN"), require = 0)
    private void gclab$exitEntityTick(Entity entity, CallbackInfo ci) {
        Phases.exit(Phases.ENTITY);
    }
}