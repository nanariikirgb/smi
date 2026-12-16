package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

final class ReportScreen extends ArchiveScreen {
    private final ArchiveStore.Report report;

    ReportScreen(Screen parent, ArchiveStore.Report report) {
        super(parent, "Отправка  /  " + time(report.time()));
        this.report = report;
    }

    @Override
    protected void init() {
        button("Назад", width - 72, 4, 62, this::close);
    }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        paint(ctx);
        title(ctx);
        var r = report;
        int w = Math.min(width - 20, 420), x = (width - w) / 2;
        line(ctx, r.result(), x, 36, w, accent());
        line(ctx, r.server(), x, 51, w, muted());
        String[] labels = {
            "Обработано",
            "Заявки",
            "Уже известны",
            "Дубликаты",
            "Пропущены",
            "Опубликовано",
            "Уведомление",
            "Длительность"
        };
        Object[] values = {
            r.sent(),
            r.queued(),
            r.known(),
            r.duplicates(),
            r.skipped(),
            r.published(),
            r.logNotified() ? "Да" : "Нет",
            r.duration() + " мс"
        };
        for (int i = 0; i < labels.length; i++) {
            int y = 68 + i * 18;
            if (i % 2 == 0) panel(ctx, x, y, w, 17, surface());
            line(ctx, labels[i], x + 7, y + 4, w - 95, foreground());
            line(ctx, values[i].toString(), x + w - 83, y + 4, 80, accent());
        }
        line(ctx, "Итоги пакетов. Одобрение проверяется на сайте.", x, height - 18, w, muted());
        super.render(ctx, mx, my, delta);
    }
}
