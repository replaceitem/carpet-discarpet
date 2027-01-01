package net.replaceitem.discarpet.mixins;

import carpet.script.CarpetScriptHost;
import carpet.script.exception.ExpressionException;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.replaceitem.discarpet.script.events.SystemMessageLoopGuard;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = CarpetScriptHost.class, remap = false)
public abstract class CarpetScriptHostMixin {
    @WrapMethod(method = "handleExpressionException")
    private void wrapHandleExpressionException(String message, ExpressionException exc, Operation<Void> original) {
        SystemMessageLoopGuard.INSTANCE.runInErrorReport(() -> original.call(message, exc));
    }

    @WrapMethod(method = "handleErrorWithStack")
    private void wrapHandleErrorWithStack(String intro, Throwable exception, Operation<Void> original) {
        SystemMessageLoopGuard.INSTANCE.runInErrorReport(() -> original.call(intro, exception));
    }
}
