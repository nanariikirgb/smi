package ru.rpmarchive.sync;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.CreativeInventoryScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

public final class ArchiveSyncClient implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("rpm-archive-sync");
    private static volatile ArchiveConfig config = ArchiveConfig.DEFAULT;
    private static volatile ArchiveStore store;
    private static volatile ArchiveApi api;
    private static volatile CatalogStatus catalog;
    private static volatile String localDefaultToken = "";
    private static volatile String tokenState = "";
    private static volatile String configuration = "Чтение настроек…";
    private static volatile String server = "";
    private static volatile boolean allowed;
    private static ClientPlayNetworkHandler activeHandler;
    // Full container updates include the player's unchanged inventory. Retain only parsed fields.
    private static final java.util.Map<Integer, ItemReader.Reading> playerSlots =
            new java.util.HashMap<>();
    private static java.nio.file.Path game;
    private static java.nio.file.Path settingsFile;
    private static volatile boolean stopped;

    @Override
    public void onInitializeClient() {
        FabricLoader loader = FabricLoader.getInstance();
        game = loader.getGameDir();
        settingsFile = loader.getConfigDir().resolve("rpm-archive-sync.json");
        java.util.concurrent.CompletableFuture.runAsync(
                () -> {
                    ArchiveConfig loaded = ArchiveConfig.DEFAULT;
                    try {
                        loaded = ArchiveConfig.load(settingsFile);
                        configuration = "Настройки загружены";
                    } catch (IOException | RuntimeException ex) {
                        configuration = "Ошибка чтения настроек";
                        LOG.warn("Cannot load RPM Archive Sync configuration");
                    }
                    try {
                        localDefaultToken = ArchiveCredentials.loadDefault(loader.getConfigDir());
                    } catch (IOException | RuntimeException ex) {
                        tokenState = "Проверьте формат локального файла токена";
                        LOG.warn("Cannot load local RPM Archive Sync token file");
                    }
                    CatalogStatus metadata = new CatalogStatus(catalogPath(loaded));
                    ArchiveConfig next = loaded;
                    MinecraftClient client = MinecraftClient.getInstance();
                    client.execute(
                            () -> {
                                if (stopped) return;
                                config = next;
                                catalog = metadata;
                                store = new ArchiveStore(game, next);
                                api = new ArchiveApi(store, next.endpoint(), catalog);
                                joined(client.getNetworkHandler());
                            });
                });
    }

    private static java.nio.file.Path catalogPath(ArchiveConfig settings) {
        return game.resolve("rpm-archive-sync")
                .resolve("v3-" + CacheFiles.digest(settings.endpoint().toASCIIString()))
                .resolve("catalog.json");
    }

    static ArchiveConfig settings() {
        return config;
    }

    static String uploadToken() {
        return ArchiveCredentials.forUpload(config, localDefaultToken);
    }

    static String credentialsStatus() {
        if (!ArchiveCredentials.OFFICIAL_API.equals(config.endpoint())) {
            return "Сетевой доступ разрешён только к официальному API RPM";
        }
        if (!uploadToken().isEmpty()) return "Токен задан";
        return tokenState.isEmpty() ? "Токен отсутствует" : tokenState;
    }

    static ArchiveStore store() {
        return store;
    }

    static ArchiveApi api() {
        return api;
    }

    static CatalogStatus catalog() {
        return catalog;
    }

    static String configuration() {
        return configuration;
    }

    static String server() {
        return server;
    }

    static boolean allowed() {
        return allowed;
    }

    static boolean collecting() {
        return allowed && config.enabled();
    }

    static boolean save(ArchiveConfig next, java.util.function.Consumer<String> completed) {
        var target = store;
        if (target == null) return false;
        return target.task(
                () -> {
                    try {
                        next.save(settingsFile);
                        var nextCatalog =
                                next.endpoint().equals(config.endpoint())
                                        ? catalog
                                        : new CatalogStatus(catalogPath(next));
                        MinecraftClient client = MinecraftClient.getInstance();
                        client.execute(
                                () -> {
                                    if (stopped) return;
                                    boolean endpointChanged =
                                            !next.endpoint().equals(config.endpoint());
                                    if (!next.token().equals(config.token()) && api != null)
                                        api.cancel();
                                    boolean rescan =
                                            next.enabled() != config.enabled()
                                                    || !next.servers().equals(config.servers());
                                    config = next;
                                    configuration = "Настройки сохранены";
                                    if (endpointChanged) {
                                        api.close();
                                        target.close();
                                        catalog = nextCatalog;
                                        store = new ArchiveStore(game, next);
                                        api = new ArchiveApi(store, next.endpoint(), catalog);
                                    } else target.importOld(next.servers());
                                    if (rescan || endpointChanged)
                                        joined(client.getNetworkHandler());
                                    completed.accept("");
                                });
                    } catch (IOException | RuntimeException e) {
                        MinecraftClient.getInstance()
                                .execute(() -> completed.accept("Не удалось сохранить настройки"));
                    }
                });
    }

    public static void joined(ClientPlayNetworkHandler handler) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (handler == null || handler != client.getNetworkHandler() || client.isInSingleplayer()) {
            disconnected();
            return;
        }
        ServerInfo info = handler.getServerInfo();
        String host = info == null ? null : ArchiveConfig.normalizeServer(info.address);
        if (api != null && !java.util.Objects.equals(server, host)) api.cancel();
        server = host == null ? "" : host;
        allowed = !server.isEmpty() && config.servers().contains(server);
        playerSlots.clear();
        activeHandler = collecting() ? handler : null;
        if (activeHandler == null
                || store == null
                || client.player == null
                || client.currentScreen instanceof CreativeInventoryScreen) return;
        PlayerInventory inv = client.player.getInventory();
        for (int slot = 0; slot < inv.size(); slot++) observe(inv.getStack(slot), slot);
        if (client.currentScreen instanceof HandledScreen<?> screen) {
            ScreenHandler open = screen.getScreenHandler();
            if (open == client.player.currentScreenHandler
                    && open != client.player.playerScreenHandler)
                inventoryUpdated(handler, open.syncId, open.slots.size());
        }
    }

    public static void disconnected() {
        DeliveryRun.reset();
        NbtViewer.clear();
        playerSlots.clear();
        activeHandler = null;
        server = "";
        allowed = false;
        if (api != null) api.cancel();
    }

    public static void stopped() {
        stopped = true;
        disconnected();
        if (api != null) api.close();
        if (store != null) store.close();
    }

    // Vanilla has already applied the update. Read the resulting inventory, never the packet stack.
    public static void inventoryUpdated(ClientPlayNetworkHandler source, int syncId, int count) {
        if (source != activeHandler) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.currentScreen instanceof CreativeInventoryScreen)
            return;
        ScreenHandler handler = readableHandler(client, syncId);
        if (handler == null) return;
        int end = Math.min(count, handler.slots.size());
        for (int i = 0; i < end; i++) observeSlot(handler, i);
    }

    public static void slotUpdated(ClientPlayNetworkHandler source, int syncId, int slot) {
        if (source != activeHandler || slot < 0) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.currentScreen instanceof CreativeInventoryScreen)
            return;
        if (syncId == -2) {
            PlayerInventory inventory = client.player.getInventory();
            if (slot < inventory.size()) observe(inventory.getStack(slot), slot);
            return;
        }
        if (syncId == 0
                && client.player.currentScreenHandler != client.player.playerScreenHandler
                && !PlayerScreenHandler.isInHotbar(slot)) return;
        ScreenHandler handler = readableHandler(client, syncId);
        if (handler != null && slot < handler.slots.size()) observeSlot(handler, slot);
    }

    private static ScreenHandler readableHandler(MinecraftClient client, int syncId) {
        if (syncId == 0) return client.player.playerScreenHandler;
        ScreenHandler current = client.player.currentScreenHandler;
        if (current.syncId == syncId
                && client.currentScreen instanceof HandledScreen<?> screen
                && screen.getScreenHandler() == current) return current;
        return null;
    }

    private static void observeSlot(ScreenHandler handler, int index) {
        Slot slot = handler.getSlot(index);
        if (slot.isEnabled())
            observe(
                    slot.getStack(),
                    slot.inventory instanceof PlayerInventory ? slot.getIndex() : -1);
    }

    private static void observe(ItemStack stack, int playerSlot) {
        var item = ItemReader.inspect(stack);
        if (playerSlot >= 0) {
            if (item == null) {
                playerSlots.remove(playerSlot);
                return;
            }
            if (item.equals(playerSlots.put(playerSlot, item))) return;
        }
        if (item != null && store != null) store.offer(server, item.item(), item.inferred());
    }
}
