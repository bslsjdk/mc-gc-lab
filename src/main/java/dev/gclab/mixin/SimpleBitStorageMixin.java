package dev.gclab.mixin;

import dev.gclab.core.BitStorageFast;
import dev.gclab.core.BitStorageParity;
import net.minecraft.util.SimpleBitStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Runs {@code SimpleBitStorage.get(int)} as the same arithmetic, minus the range
 * check on the hot path.
 *
 * <p>Measured, not assumed: the JFR CPU profile of the real dedicated server ranks
 * {@code SimpleBitStorage.get} at the top of self samples and
 * {@code PalettedContainer.get} right behind it, both under
 * {@code ServerChunkCache.tickChunks} — the random-tick block read. The method is
 * six instructions of arithmetic plus
 * {@code Validate.inclusiveBetween(0, size - 1, index)}.
 *
 * <p>The check is not deleted, it is bypassed only where the bound is already
 * guaranteed: the fast path requires {@code 0 <= index < size}. Anything else falls
 * through to vanilla and throws exactly what vanilla throws, so no caller sees a
 * different result and no exception changes type or message.
 *
 * <p>Modes are in {@link BitStorageParity}: {@code parity} (vanilla answers, ours is
 * compared on every call — the CI gate), {@code fast} (default, ours answers, the
 * sampled indices still go through vanilla and are compared), {@code off} (hook does
 * nothing, and it is forced off whenever {@code gclab.optimize=false} so the A/B
 * baseline stays cold).
 *
 * <p>The sampling decision is a pure function of the index, so the head and return
 * hooks agree without per-call state: no ThreadLocal, no field, no allocation. In
 * fast mode the unsampled path does no bookkeeping at all, because a shared counter
 * on a method called millions of times would cost more than the check it replaces.
 *
 * <p>{@code require = 0} plus a CI gate on the counters: if the mapped signature ever
 * changes the hook detaches and the gate fails on {@code calls=0} instead of quietly
 * reporting a win that no code produced.
 */
@Mixin(SimpleBitStorage.class)
public abstract class SimpleBitStorageMixin {

    @Shadow @Final private long[] data;
    @Shadow @Final private int bits;
    @Shadow @Final private long mask;
    @Shadow @Final private int size;
    @Shadow @Final private int valuesPerLong;
    @Shadow @Final private int divideMul;
    @Shadow @Final private int divideAdd;
    @Shadow @Final private int divideShift;

    @Inject(method = "get(I)I", at = @At("HEAD"), cancellable = true, require = 0)
    private void gclab$getHead(int index, CallbackInfoReturnable<Integer> cir) {
        if (BitStorageParity.off()) return;
        if (BitStorageParity.parity()) {
            BitStorageParity.called();
            return; // vanilla answers, the return hook compares
        }
        if (BitStorageParity.sampled(index)) return; // ditto, for one index in 64
        if (index >= 0 && index < size) {
            cir.setReturnValue(BitStorageFast.get(index, data, bits, mask, valuesPerLong,
                    divideMul, divideAdd, divideShift));
        }
        // Out of range: fall through, vanilla throws the same exception it always did.
    }

    @Inject(method = "get(I)I", at = @At("RETURN"), require = 0)
    private void gclab$getReturn(int index, CallbackInfoReturnable<Integer> cir) {
        if (BitStorageParity.off()) return;
        if (!BitStorageParity.sampled(index)) return;
        if (index < 0 || index >= size) return;
        int fast = BitStorageFast.get(index, data, bits, mask, valuesPerLong,
                divideMul, divideAdd, divideShift);
        BitStorageParity.compared();
        int vanilla = cir.getReturnValue();
        if (fast != vanilla) {
            BitStorageParity.mismatch(index, fast, vanilla);
        }
    }
}