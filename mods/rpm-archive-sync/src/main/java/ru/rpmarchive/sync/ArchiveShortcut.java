package ru.rpmarchive.sync;

import net.minecraft.client.MinecraftClient;

import org.lwjgl.glfw.GLFW;

public final class ArchiveShortcut {
    private ArchiveShortcut() {}

    static boolean bindable(int key) {
        // GLFW reports physical keys independently of the selected text input layout.
        return key == GLFW.GLFW_KEY_SPACE
                || key == GLFW.GLFW_KEY_APOSTROPHE
                || (key >= GLFW.GLFW_KEY_COMMA && key <= GLFW.GLFW_KEY_9)
                || key == GLFW.GLFW_KEY_SEMICOLON
                || key == GLFW.GLFW_KEY_EQUAL
                || (key >= GLFW.GLFW_KEY_A && key <= GLFW.GLFW_KEY_RIGHT_BRACKET)
                || key == GLFW.GLFW_KEY_GRAVE_ACCENT
                || key == GLFW.GLFW_KEY_WORLD_1
                || key == GLFW.GLFW_KEY_WORLD_2
                || (key >= GLFW.GLFW_KEY_ENTER && key <= GLFW.GLFW_KEY_END)
                || (key >= GLFW.GLFW_KEY_F1 && key <= GLFW.GLFW_KEY_F25)
                || (key >= GLFW.GLFW_KEY_KP_0 && key <= GLFW.GLFW_KEY_KP_EQUAL);
    }

    public static boolean onKey(
            MinecraftClient client, long window, int key, int action, int modifiers) {
        if (window != client.getWindow().getHandle()) return false;
        if (action != GLFW.GLFW_PRESS) return action == GLFW.GLFW_REPEAT && NbtViewer.showing();
        if (client.currentScreen instanceof SettingsScreen settings && settings.capturingKey()) {
            settings.chooseKey(key);
            return true;
        }
        if (NbtViewer.onKey(client, key, modifiers)) return true;
        if (DeliveryRun.active()) DeliveryRun.abort("Остановлено с клавиатуры");
        int chord =
                GLFW.GLFW_MOD_SHIFT
                        | GLFW.GLFW_MOD_ALT
                        | GLFW.GLFW_MOD_CONTROL
                        | GLFW.GLFW_MOD_SUPER;
        if ((modifiers & chord) != 0
                || client.getOverlay() != null
                || client.getNetworkHandler() == null) return false;
        ArchiveConfig config = ArchiveSyncClient.settings();
        if (key > 0
                && key == config.ui().nbtKey()
                && key != config.menuKey()
                && !(client.currentScreen != null
                        && client.currentScreen.getFocused()
                                instanceof net.minecraft.client.gui.widget.TextFieldWidget)) {
            if (client.currentScreen
                    instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                var slot =
                        ((ru.rpmarchive.sync.mixin.HandledScreenAccess) client.currentScreen)
                                .rpmArchiveFocusedSlot();
                if (slot != null && slot.hasStack()) return NbtViewer.show(client, slot.getStack());
            } else if (client.currentScreen == null && client.player != null)
                return NbtViewer.show(client, client.player.getMainHandStack());
        }
        if (key > 0
                && key == config.ui().detailKey()
                && client.currentScreen
                        instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            var slot =
                    ((ru.rpmarchive.sync.mixin.HandledScreenAccess) client.currentScreen)
                            .rpmArchiveFocusedSlot();
            ArchiveItem item = slot == null ? null : ItemReader.read(slot.getStack());
            if (item != null) {
                var parent = client.currentScreen;
                var store = ArchiveSyncClient.store();
                var row =
                        store == null
                                ? null
                                : store.view().items().stream()
                                        .filter(
                                                f ->
                                                        f.server()
                                                                        .equals(
                                                                                ArchiveSyncClient
                                                                                        .server())
                                                                && f.item()
                                                                        .key()
                                                                        .equals(item.key()))
                                        .findFirst()
                                        .orElse(null);
                client.setScreen(new FindingScreen(parent, row, item));
                return true;
            }
        }
        if (client.currentScreen != null) return false;
        if (key == config.menuKey())
            client.setScreen(new DashboardScreen(null, DashboardScreen.Tab.HOME));
        else if (key == config.ui().cacheKey())
            client.setScreen(new DashboardScreen(null, DashboardScreen.Tab.ITEMS));
        else if (key == config.ui().settingsKey()) client.setScreen(new SettingsScreen(null));
        else return false;
        return true;
    }
}
