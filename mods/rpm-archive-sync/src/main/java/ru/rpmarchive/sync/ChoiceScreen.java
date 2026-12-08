package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

final class ChoiceScreen extends ArchiveScreen {
    private final List<String> options;
    private final Consumer<String> select;
    private String query = "";
    private int offset;

    ChoiceScreen(Screen parent, String label, List<String> options, Consumer<String> select) {
        super(parent, label);
        this.options = options;
        this.select = select;
    }

    @Override
    protected void init() {
        int w = Math.min(320, width - 20), x = (width - w) / 2;
        field(
                "Найти",
                query,
                x,
                33,
                w,
                100,
                value -> {
                    query = value;
                    offset = 0;
                });
        button("Назад", x, height - 26, w, this::close);
    }

    private List<String> filtered() {
        return options.stream()
                .filter(v -> v.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT)))
                .toList();
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double delta) {
        offset =
                Math.max(
                        0,
                        Math.min(
                                Math.max(0, filtered().size() - visible()),
                                offset - (int) Math.signum(delta) * 3));
        return true;
    }

    private int visible() {
        return Math.max(1, (height - 86) / 19);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        if (super.mouseClicked(x, y, button)) return true;
        int index = offset + (int) (y - 57) / 19;
        var values = filtered();
        if (button == 0
                && x > 10
                && x < width - 10
                && y >= 57
                && y < 57 + visible() * 19
                && index < values.size()) {
            select.accept(values.get(index));
            close();
            return true;
        }
        return false;
    }

    @Override
    public void render(DrawContext ctx, int x, int y, float delta) {
        paint(ctx);
        title(ctx);
        var values = filtered();
        for (int i = 0; i < visible() && i + offset < values.size(); i++) {
            int pos = 57 + i * 19;
            panel(
                    ctx,
                    10,
                    pos,
                    width - 20,
                    17,
                    y >= pos && y < pos + 17 ? 0xFF000000 | accent() : surface());
            line(
                    ctx,
                    values.get(i + offset).isEmpty() ? "Без значения" : values.get(i + offset),
                    16,
                    pos + 5,
                    width - 34,
                    foreground());
        }
        if (values.isEmpty()) line(ctx, "Нет вариантов", 12, 63, width - 24, muted());
        super.render(ctx, x, y, delta);
    }
}
