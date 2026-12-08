package ru.rpmarchive.sync;

import net.minecraft.client.gui.screen.Screen;

public final class ArchiveScreens {
    private ArchiveScreens() {}

    public static Screen menu(Screen parent) {
        return new DashboardScreen(parent, DashboardScreen.Tab.HOME);
    }
}
