package net.replaceitem.discarpet.mixins;

import carpet.script.value.ThreadValue;
import carpet.script.value.Value;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.replaceitem.discarpet.script.events.SystemMessageLoopGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

@Mixin(value = ThreadValue.class, remap = false)
public abstract class ThreadValueMixin {
    @WrapOperation(
            method = "getCompletableFutureFromFunction",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private CompletableFuture<Value> wrapTaskSupplier(Supplier<Value> supplier, Executor executor, Operation<CompletableFuture<Value>> original) {
        return original.call(SystemMessageLoopGuard.INSTANCE.wrapAsyncSupplier(supplier), executor);
    }
}
