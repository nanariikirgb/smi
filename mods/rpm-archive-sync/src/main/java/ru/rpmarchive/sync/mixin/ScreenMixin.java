package ru.rpmarchive.sync.mixin;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import ru.rpmarchive.sync.NbtViewer;

@Mixin(Screen.class)
abstract class ScreenMixin {
    @Inject(method = "renderWithTooltip", at = @At("TAIL"))
    private void rpmNbt(DrawContext ctx, int mx, int my, float delta, CallbackInfo ci) {
        if (NbtViewer.showing()) NbtViewer.draw((Screen) (Object) this, ctx, mx, my, delta);
    }
}
