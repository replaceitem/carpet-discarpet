package net.replaceitem.discarpet.mixins;

import carpet.script.CarpetContext;
import carpet.script.CarpetEventServer;
import carpet.script.value.FunctionValue;
import carpet.script.value.Value;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.replaceitem.discarpet.script.events.SystemMessageLoopGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(value = CarpetEventServer.ScheduledCall.class, remap = false)
public abstract class ScheduledCallMixin {
    @Unique
    private int discarpet$systemMessageDispatchDepth;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void captureSystemMessageDispatchDepth(CarpetContext context, FunctionValue function, List<Value> args, long dueTime, CallbackInfo ci) {
        this.discarpet$systemMessageDispatchDepth = SystemMessageLoopGuard.INSTANCE.currentDispatchDepth();
    }

    @WrapMethod(method = "execute")
    private void wrapExecute(Operation<Void> original) {
        if (this.discarpet$systemMessageDispatchDepth <= 0) {
            original.call();
            return;
        }
        SystemMessageLoopGuard.INSTANCE.runWithDispatchDepth(this.discarpet$systemMessageDispatchDepth, () -> {
            original.call();
        });
    }
}
