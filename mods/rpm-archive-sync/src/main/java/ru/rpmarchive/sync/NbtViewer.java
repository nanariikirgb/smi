package ru.rpmarchive.sync;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Style;

import org.lwjgl.glfw.GLFW;

import java.util.*;

/** In a container this is a modal overlay, so vanilla never closes or replaces its handler. */
public final class NbtViewer extends ArchiveScreen {
    private static NbtViewer overlay;
    private final String raw;
    private final List<String> lines = new ArrayList<>();
    private int offset;

    private NbtViewer(Screen parent, String raw) {
        super(parent, "NBT  /  Снимок предмета");
        this.raw = raw;
        notice = "Локальный просмотр. В NBT могут быть личные данные.";
    }

    static boolean show(MinecraftClient mc, ItemStack stack) {
        if (stack.isEmpty()) return false;
        String raw = stack.writeNbt(new NbtCompound()).asString();
        var viewer = new NbtViewer(mc.currentScreen, raw);
        if (mc.currentScreen == null) mc.setScreen(viewer);
        else {
            overlay = viewer;
            viewer.init(mc, viewer.parent.width, viewer.parent.height);
        }
        return true;
    }

    public static void cleanup(MinecraftClient mc) {
        if (overlay != null && mc.currentScreen != overlay.parent) clear();
    }

    public static void clear() {
        overlay = null;
    }

    public static boolean showing() {
        return overlay != null;
    }

    public static void draw(Screen screen, DrawContext ctx, int x, int y, float d) {
        var v = overlay;
        if (v == null || v.parent != screen) return;
        if (v.width != screen.width || v.height != screen.height)
            v.init(v.client, screen.width, screen.height);
        ctx.getMatrices().push();
        ctx.getMatrices().translate(0, 0, 600);
        v.render(ctx, x, y, d);
        ctx.getMatrices().pop();
    }

    static boolean onKey(MinecraftClient mc, int key, int mods) {
        cleanup(mc);
        if (overlay == null) return false;
        overlay.keyPressed(key, 0, mods);
        return true;
    }

    public static boolean click(MinecraftClient mc, int button, int action) {
        cleanup(mc);
        if (overlay == null) return false;
        var win = mc.getWindow();
        if (action == GLFW.GLFW_PRESS)
            overlay.mouseClicked(
                    mc.mouse.getX() * win.getScaledWidth() / win.getWidth(),
                    mc.mouse.getY() * win.getScaledHeight() / win.getHeight(),
                    button);
        return true;
    }

    public static boolean scroll(double delta) {
        if (overlay == null) return false;
        overlay.mouseScrolled(0, 0, 0, delta);
        return true;
    }

    @Override
    public void close() {
        if (this == overlay) clear();
        else super.close();
    }

    @Override
    protected void init() {
        button("Закрыть", width - 74, 4, 64, this::close);
        button("Копировать всё   Ctrl+C", 10, height - 40, 155, this::copy);
        button("‹", width - 69, height - 40, 27, () -> move(-page()));
        button("›", width - 39, height - 40, 29, () -> move(page()));
        lines.clear();
        StringBuilder line = new StringBuilder();
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                line.append(c);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == quote) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') quote = c;
            if (c == '}' || c == ']') {
                flush(line, depth);
                depth = Math.max(0, depth - 1);
            }
            line.append(c);
            if (c == '{' || c == '[') flush(line, depth++);
            else if (c == ',') flush(line, depth);
        }
        flush(line, depth);
        move(0);
    }

    private void flush(StringBuilder buf, int depth) {
        if (buf.length() == 0) return;
        String prefix = "  ".repeat(Math.min(10, depth));
        int available = width - 46 - textRenderer.getWidth(prefix);
        String s = buf.toString();
        int start = 0, used = 0;
        for (int i = 0; i < s.length(); ) {
            int next = i + Character.charCount(s.codePointAt(i));
            int w = textRenderer.getWidth(s.substring(i, next));
            if (used + w > available) {
                lines.add(prefix + s.substring(start, i));
                start = i;
                used = 0;
            }
            used += w;
            i = next;
        }
        lines.add(prefix + s.substring(start));
        buf.setLength(0);
    }

    private void copy() {
        client.keyboard.setClipboard(raw);
        notice = "Полный SNBT скопирован · " + raw.length() + " символов";
    }

    private int page() {
        return Math.max(1, (height - 88) / 11);
    }

    private void move(int n) {
        offset = Math.max(0, Math.min(offset + n, lines.size() - page()));
    }

    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (key == GLFW.GLFW_KEY_C && hasControlDown()) copy();
        else if (key == GLFW.GLFW_KEY_ESCAPE || key == ui().nbtKey()) close();
        else if (key == GLFW.GLFW_KEY_DOWN) move(1);
        else if (key == GLFW.GLFW_KEY_UP) move(-1);
        else if (key == GLFW.GLFW_KEY_PAGE_DOWN) move(page());
        else if (key == GLFW.GLFW_KEY_PAGE_UP) move(-page());
        else if (key == GLFW.GLFW_KEY_HOME) move(-lines.size());
        else if (key == GLFW.GLFW_KEY_END) move(lines.size());
        else return super.keyPressed(key, scan, mods);
        return true;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double h, double v) {
        move(-3 * (int) Math.signum(v));
        return true;
    }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        paint(ctx);
        title(ctx);
        panel(ctx, 10, 30, width - 20, height - 76, surface());
        for (int i = 0; i < page() && offset + i < lines.size(); i++) {
            String s = lines.get(offset + i);
            ctx.drawText(
                    textRenderer,
                    OrderedText.styledForwardsVisitedString(s, Style.EMPTY),
                    17,
                    36 + 11 * i,
                    0xff000000 | (s.contains(":") ? foreground() : muted()),
                    false);
        }
        line(
                ctx,
                (offset + 1) + "–" + Math.min(offset + page(), lines.size()) + " / " + lines.size(),
                174,
                height - 34,
                width - 248,
                muted());
        super.render(ctx, mx, my, delta);
        feedback(ctx);
    }
}
