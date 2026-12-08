package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

final class SubmitScreen extends ArchiveScreen {
    private final ArchiveApi.Submission selection;
    private int offset;
    private final int packages;

    SubmitScreen(Screen parent, ArchiveApi.Submission selection) {
        super(parent, "Предварительный просмотр");
        this.selection = selection;
        int unique = (int) selection.rows().stream().map(Finding::item).distinct().count();
        packages = (unique + 31) / 32;
    }

    @Override
    protected void init() {
        button("Отправить", 10, height - 36, (width - 24) / 2, this::send);
        button("Назад", width / 2 + 2, height - 36, (width - 24) / 2, this::close);
    }

    private void send() {
        var api = ArchiveSyncClient.api();
        if (api != null
                && api.submit(
                        selection, ArchiveSyncClient.uploadToken(), ArchiveSyncClient::allowed)) {
            close();
            if (parent instanceof DashboardScreen dashboard) dashboard.showQueue();
        } else notice = "Проверьте токен и текущее подключение";
    }

    private int visible() {
        return Math.max(1, (height - 96) / 14);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double amount) {
        offset =
                Math.max(
                        0,
                        Math.min(
                                offset - (int) Math.signum(amount) * 3,
                                Math.max(0, selection.rows().size() - visible())));
        return true;
    }

    @Override
    public void render(DrawContext ctx, int x, int y, float d) {
        paint(ctx);
        title(ctx);
        int count = selection.rows().size();
        line(
                ctx,
                count + " записей · пакетов: " + packages + " · " + selection.label(),
                10,
                34,
                width - 20,
                foreground());
        line(
                ctx,
                "После сравнения с каталогом часть записей может быть пропущена.",
                10,
                48,
                width - 20,
                muted());
        for (int i = offset; i < Math.min(count, offset + visible()); i++) {
            var row = selection.rows().get(i);
            var item = row.item();
            line(
                    ctx,
                    (i + 1) + ". " + name(item) + " · " + item.key() + " · " + row.server(),
                    12,
                    64 + (i - offset) * 14,
                    width - 24,
                    foreground());
        }
        super.render(ctx, x, y, d);
        feedback(ctx);
    }
}
