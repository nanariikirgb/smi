package ru.rpmarchive.sync.mixin;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Mouse;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import ru.rpmarchive.sync.DeliveryRun;
import ru.rpmarchive.sync.NbtViewer;

@Mixin(Mouse.class)
abstract class MouseMixin {
    @Inject(method = "onMouseButton", at = @At("HEAD"), cancellable = true)
    private void rpmButton(long window, int button, int action, int mods, CallbackInfo ci) {
        if (DeliveryRun.active() && action == 1) DeliveryRun.abort("Остановлено мышью");
        if (NbtViewer.showing() && NbtViewer.click(MinecraftClient.getInstance(), button, action))
            ci.cancel();
    }

    @Inject(method = "onMouseScroll", at = @At("HEAD"), cancellable = true)
    private void rpmWheel(long window, double dx, double dy, CallbackInfo ci) {
        if (NbtViewer.scroll(dy)) ci.cancel();
    }
}
