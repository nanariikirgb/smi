package ru.rpmarchive.sync;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Util;

import java.util.*;

/** Explicit session only. No scheduled commands, packet changes, purchase or cart actions. */
public final class DeliveryRun {
    private static DeliveryRun run;
    private static String result = "Обход ещё не запускался";
    private static final Set<String> models = new LinkedHashSet<>();
    private final DeliveryRoute route = new DeliveryRoute();
    private final String host = ArchiveSyncClient.server();
    private final long delay = ArchiveSyncClient.settings().ui().deliveryDelay() * 1000L;
    private long next = Util.getMeasuringTimeMs() + delay, deadline = next + 12000;
    private DeliveryRoute.Page previous, candidate;
    private GenericContainerScreenHandler stable;

    private DeliveryRun() {}

    public static boolean active() {
        return run != null;
    }

    static String result() {
        return result;
    }

    static Set<String> models() {
        return Set.copyOf(models);
    }

    static boolean ready(MinecraftClient mc) {
        return mc.player != null
                && mc.interactionManager != null
                && mc.getNetworkHandler() != null
                && ArchiveSyncClient.collecting()
                && ArchiveSyncClient.store() != null
                && ArchiveSyncClient.store().view().ready()
                && mc.player.currentScreenHandler == mc.player.playerScreenHandler
                && mc.player.currentScreenHandler.getCursorStack().isEmpty();
    }

    static boolean start(MinecraftClient mc) {
        if (!ready(mc) || active()) return false;
        mc.setScreen(null);
        models.clear();
        run = new DeliveryRun();
        mc.getNetworkHandler().sendChatCommand("rpmdelivery");
        run.message(mc, "Ждём RPMDelivery");
        return true;
    }

    static void reset() {
        run = null;
        models.clear();
        result = "Обход ещё не запускался";
    }

    public static void abort(String why) {
        if (run == null) return;
        var old = run;
        run = null;
        result =
                why
                        + " · магазинов "
                        + old.route.shops
                        + " · страниц "
                        + old.route.pages
                        + " · моделей "
                        + models.size();
        old.message(MinecraftClient.getInstance(), result);
    }

    private void message(MinecraftClient mc, String s) {
        if (mc.player != null)
            mc.player.sendMessage(
                    Text.literal("RPM  /  " + s + (active() ? "   ·   Esc — стоп" : "")), true);
    }

    public static void tick(MinecraftClient mc) {
        if (run != null) run.advance(mc);
    }

    private static DeliveryRoute.Page snapshot(GenericContainerScreen screen) {
        var h = screen.getScreenHandler();
        int n = h.getRows() * 9;
        var cells = new ArrayList<DeliveryRoute.Cell>(n);
        for (int i = 0; i < n; i++) {
            ItemStack stack = h.getSlot(i).getStack();
            if (stack.isEmpty()) {
                cells.add(DeliveryRoute.Cell.EMPTY);
                continue;
            }
            var tag = stack.getNbt();
            int cmd = tag == null ? 0 : tag.getInt("CustomModelData");
            var label = ItemText.strip(stack.getName().getString());
            cells.add(
                    new DeliveryRoute.Cell(
                            stack.isOf(Items.SCUTE) ? cmd : 0, label, stack.getItem() + ":" + cmd));
        }
        return new DeliveryRoute.Page(
                ItemText.strip(screen.getTitle().getString()), List.copyOf(cells));
    }

    private void advance(MinecraftClient mc) {
        long now = Util.getMeasuringTimeMs();
        if (!ArchiveSyncClient.collecting()
                || !host.equals(ArchiveSyncClient.server())
                || mc.player == null
                || !mc.isWindowFocused()
                || mc.interactionManager == null
                || mc.getOverlay() != null) {
            abort("Обход остановлен");
            return;
        }
        if (now >= deadline) {
            abort("Нет ответа от меню");
            return;
        }
        if (mc.currentScreen == null) return;
        if (!(mc.currentScreen instanceof GenericContainerScreen menu)
                || menu.getScreenHandler() != mc.player.currentScreenHandler) {
            abort("Другое окно");
            return;
        }
        // Vanilla predicts PICKUP on the client until the menu plugin replies.
        if (now < next) return;
        if (!mc.player.currentScreenHandler.getCursorStack().isEmpty()) {
            abort("Курсор занят");
            return;
        }
        var h = menu.getScreenHandler();
        var page = snapshot(menu);
        next = now + 500;
        if (page.equals(previous)
                || page.cells().stream().allMatch(DeliveryRoute.Cell.EMPTY::equals)) {
            candidate = null;
            return;
        }
        if (stable != h || !page.equals(candidate)) {
            candidate = page;
            stable = h;
            return;
        }
        int slot = route.step(page);
        if (slot < 0) {
            abort(route.status);
            return;
        }
        if (route.reading) {
            // The normal slot listener already queues each observation. Only keep result IDs here.
            for (int i = 0; i < 45; i++) {
                ArchiveItem item = ItemReader.read(h.getSlot(i).getStack());
                if (item != null) models.add(host + "\n" + item.key());
            }
        }
        if (!h.getSlot(slot).isEnabled() || !h.getSlot(slot).hasStack()) {
            abort("Кнопка недоступна");
            return;
        }
        previous = page;
        candidate = null;
        stable = null;
        next = now + delay;
        deadline = next + 12000;
        message(mc, route.status);
        mc.interactionManager.clickSlot(h.syncId, slot, 0, SlotActionType.PICKUP, mc.player);
    }
}
