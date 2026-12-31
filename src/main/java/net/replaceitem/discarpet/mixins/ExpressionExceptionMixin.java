package net.replaceitem.discarpet.mixins;

import carpet.script.Context;
import carpet.script.Expression;
import carpet.script.ScriptHost;
import carpet.script.Token;
import carpet.script.exception.ExpressionException;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.replaceitem.discarpet.script.events.SystemMessageLoopGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

@Mixin(value = ExpressionException.class, remap = false)
public abstract class ExpressionExceptionMixin {
    @WrapOperation(
            method = "makeMessage",
            at = @At(
                    value = "INVOKE",
                    target = "Lcarpet/script/ScriptHost$ErrorSnooper;apply(Lcarpet/script/Expression;Lcarpet/script/Token;Lcarpet/script/Context;Ljava/lang/String;)Ljava/util/List;"
            )
    )
    private static List<String> wrapErrorSnooper(ScriptHost.ErrorSnooper instance, Expression expression, Token token, Context context, String message, Operation<List<String>> original) {
        return SystemMessageLoopGuard.INSTANCE.runInErrorReport(() -> original.call(instance, expression, token, context, message));
    }
}
