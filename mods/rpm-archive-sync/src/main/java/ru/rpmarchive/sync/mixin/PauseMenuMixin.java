package ru.rpmarchive.sync.mixin;

import net.minecraft.client.gui.screen.GameMenuScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import ru.rpmarchive.sync.ArchiveScreens;

@Mixin(GameMenuScreen.class)
abstract class PauseMenuMixin extends Screen {
    protected PauseMenuMixin(Text title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void rpmArchiveMenu(CallbackInfo ci) {
        addDrawableChild(
                ButtonWidget.builder(
                                Text.literal("RPM / ARCHIVE"),
                                b -> client.setScreen(ArchiveScreens.menu(this)))
                        .dimensions(6, 6, 99, 20)
                        .build());
    }
}
