package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

import java.text.NumberFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Consumer;

abstract class ArchiveScreen extends Screen {
    static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final NumberFormat PRICE = NumberFormat.getIntegerInstance(Locale.GERMANY);
    final Screen parent;
    String notice = "";
    private final long opened = System.nanoTime();

    ArchiveScreen(Screen parent, String title) {
        super(Text.literal(title));
        this.parent = parent;
    }

    UiPreferences ui() {
        return ArchiveSyncClient.settings().ui();
    }

    int accent() {
        return ui().accent();
    }

    boolean light() {
        return ui().theme().equals("Светлая");
    }

    int foreground() {
        return light() ? 0x211A36 : 0xF5F6FF;
    }

    int muted() {
        return light() ? 0x504664 : 0xAAB1CB;
    }

    int surface() {
        return light() ? 0xFFFCFBFF : ui().theme().equals("AMOLED") ? 0xFF0C0A12 : 0xFF1B1E30;
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // Each RPM screen paints its themed background before drawing its contents.
    }

    @Override
    public boolean shouldPause() {
        return parent != null && parent.shouldPause();
    }

    @Override
    public void close() {
        client.setScreen(parent);
    }

    void open(Screen screen) {
        client.setScreen(screen);
    }

    ButtonWidget button(String title, int x, int y, int width, Runnable action) {
        return addDrawableChild(new ArchiveButton(title, x, y, Math.max(16, width), action));
    }

    final class ArchiveButton extends ButtonWidget {
        boolean highlighted;

        ArchiveButton(String label, int x, int y, int width, Runnable action) {
            super(
                    x,
                    y,
                    width,
                    Math.max(15, Math.min(20, 18 * ui().scale() / 100)),
                    Text.literal(label),
                    button -> action.run(),
                    DEFAULT_NARRATION_SUPPLIER);
            if (textRenderer.getWidth(label) > width - 8)
                setTooltip(Tooltip.of(Text.literal(label)));
        }

        @Override
        protected void renderWidget(DrawContext ctx, int mx, int my, float delta) {
            int fill =
                    highlighted
                            ? mix(surface(), accent(), 46)
                            : !active
                                    ? surface()
                                    : isHovered() || isFocused()
                                            ? mix(surface(), accent(), 48)
                                            : mix(surface(), accent(), light() ? 15 : 10);
            panel(ctx, getX(), getY(), getWidth(), getHeight(), fill);
            if (highlighted || isFocused())
                ctx.fill(
                        getX() + 3,
                        getY() + getHeight() - 1,
                        getX() + getWidth() - 3,
                        getY() + getHeight(),
                        0xFF000000 | accent());
            String caption = textRenderer.trimToWidth(getMessage().getString(), getWidth() - 8);
            ctx.drawText(
                    textRenderer,
                    caption,
                    getX() + (getWidth() - textRenderer.getWidth(caption)) / 2,
                    getY() + (getHeight() - 8) / 2,
                    0xFF000000 | (active || highlighted ? foreground() : muted()),
                    false);
        }
    }

    static int mix(int background, int accent, int alpha) {
        int r = ((background >> 16 & 255) * (100 - alpha) + (accent >> 16 & 255) * alpha) / 100;
        int g = ((background >> 8 & 255) * (100 - alpha) + (accent >> 8 & 255) * alpha) / 100;
        int b = ((background & 255) * (100 - alpha) + (accent & 255) * alpha) / 100;
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    void nav(String title, int x, int y, int w, boolean current, Runnable action) {
        var b = (ArchiveButton) button(title, x, y, w, action);
        b.highlighted = current;
        b.active = !current;
    }

    void rail(DrawContext ctx, int top, int bottom, int offset, int perPage, int total) {
        if (total <= perPage || bottom <= top) return;
        int h = bottom - top, size = Math.max(8, h * perPage / total);
        int y = top + (h - size) * offset / Math.max(1, total - perPage);
        ctx.fill(width - 7, top, width - 5, bottom, surface());
        ctx.fill(width - 7, y, width - 5, y + size, 0xff000000 | accent());
    }

    TextFieldWidget field(
            String label, String value, int x, int y, int w, int max, Consumer<String> changed) {
        var field = new TextFieldWidget(textRenderer, x, y, w, 18, Text.literal(label));
        field.setMaxLength(max);
        field.setText(value);
        field.setPlaceholder(Text.literal(label));
        field.setChangedListener(changed);
        return addDrawableChild(field);
    }

    void paint(DrawContext ctx) {
        int color = light() ? 0xEDF0FA : ui().theme().equals("AMOLED") ? 0 : 0xFF0D0F1A;
        long elapsed = (System.nanoTime() - opened) / 1_000_000;
        int a =
                ui().effects() && ui().animation() > 0
                        ? 210 + (int) (45 * Math.min(1, (double) elapsed / ui().animation()))
                        : 255;
        ctx.fill(0, 0, width, height, a << 24 | (color & 0xFFFFFF));
        ctx.fill(0, 0, width, 26, surface());
        ctx.fill(0, 25, width, 26, mix(surface(), accent(), 29));
        ctx.fill(10, 7, 13, 19, accent() | 0xff000000);
        ctx.fill(15, 7, 18, 15, accent() | 0xff000000);
        ctx.fill(20, 7, 23, 11, accent() | 0xff000000);
        ctx.draw();
    }

    void panel(DrawContext ctx, int x, int y, int w, int h, int color) {
        ctx.fill(x + 3, y, x + w - 3, y + h, color);
        ctx.fill(x, y + 3, x + w, y + h - 3, color);
        ctx.fill(x + 1, y + 1, x + w - 1, y + h - 1, color);
    }

    void line(DrawContext ctx, String value, int x, int y, int w, int color) {
        if (w <= 0) return;
        ctx.getMatrices().push();
        ctx.getMatrices().translate(0, 0, 25);
        ctx.drawText(
                textRenderer, textRenderer.trimToWidth(value, w), x, y, 0xFF000000 | color, false);
        ctx.getMatrices().pop();
    }

    void title(DrawContext ctx) {
        line(ctx, title.getString(), 30, 9, width - 110, foreground());
    }

    void feedback(DrawContext ctx) {
        line(ctx, notice, 10, height - 13, width - 20, muted());
    }

    static String time(long value) {
        return value <= 0
                ? "—"
                : DATE.format(Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()));
    }

    static String price(Long value) {
        return value == null ? "—" : PRICE.format(value) + "$";
    }

    static String name(ArchiveItem item) {
        return item.name().isEmpty() ? "Без названия" : item.name();
    }

    static String humanSize(long bytes) {
        return String.format(Locale.ROOT, "%.1f КБ", bytes / 1024.0);
    }

    static ArchiveStore.View view() {
        var store = ArchiveSyncClient.store();
        return store == null
                ? new ArchiveStore.View(
                        false, "Загрузка…", java.util.List.of(), java.util.List.of(), 0, 0)
                : store.view();
    }

    static CatalogStatus.State status(Finding row) {
        var catalog = ArchiveSyncClient.catalog();
        return catalog == null ? CatalogStatus.State.CHECK : catalog.state(row);
    }
}
