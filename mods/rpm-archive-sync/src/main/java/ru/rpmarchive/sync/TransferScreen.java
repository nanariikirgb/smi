package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

import java.io.IOException;
import java.time.Instant;

final class TransferScreen extends ArchiveScreen {
    private String filename = "rpm-cache.json";
    private ArchiveTransfer.Preview preview;
    private boolean busy;

    TransferScreen(Screen parent) {
        super(parent, "Импорт и экспорт кэша");
    }

    @Override
    protected void init() {
        int w = Math.min(400, width - 20), x = (width - w) / 2;
        button("Назад", width - 70, 5, 61, this::close);
        button("Экспорт JSON", x, 37, w / 2 - 2, () -> export(false));
        button("Экспорт CSV", x + w / 2, 37, w / 2, () -> export(true));
        field(
                "Имя файла",
                filename,
                x,
                63,
                w,
                100,
                text -> {
                    filename = text;
                    preview = null;
                });
        button("Проверить импорт", x, 88, w / 2 - 2, this::inspect);
        button("Объединить", x + w / 2, 88, w / 2, this::merge);
    }

    private void export(boolean csv) {
        var store = ArchiveSyncClient.store();
        if (store == null || busy) return;
        var file =
                store.exports()
                        .resolve(
                                "rpm-cache-"
                                        + Instant.now().toEpochMilli()
                                        + (csv ? ".csv" : ".json"));
        run(
                store,
                () -> {
                    ArchiveTransfer.export(file, store.view().items(), csv, store.endpointId());
                    return "Готово · " + file.getFileName();
                });
    }

    private void inspect() {
        var store = ArchiveSyncClient.store();
        if (store == null || busy) return;
        var input = filename.strip();
        if (!input.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,90}\\.(?:json|csv)")) {
            notice = "Введите имя файла .json или .csv";
            return;
        }
        preview = null;
        run(
                store,
                () -> {
                    var checked =
                            ArchiveTransfer.inspect(
                                    store.exports().resolve(input),
                                    store.view().items(),
                                    store.endpointId());
                    client.execute(
                            () -> {
                                if (filename.strip().equals(input)) preview = checked;
                            });
                    return "Проверка завершена";
                });
    }

    private void merge() {
        var store = ArchiveSyncClient.store();
        if (store == null || busy || preview == null) {
            notice = "Сначала проверьте файл";
            return;
        }
        notice = store.merge(preview.items()) ? "Объединение запущено" : "Хранилище занято";
        preview = null;
    }

    private interface Work {
        String run() throws IOException;
    }

    private void run(ArchiveStore store, Work work) {
        busy =
                store.task(
                        () -> {
                            String message;
                            try {
                                message = work.run();
                            } catch (IOException | RuntimeException e) {
                                message = "Ошибка файла. Проверьте имя и формат.";
                            }
                            String result = message;
                            client.execute(
                                    () -> {
                                        notice = result;
                                        busy = false;
                                    });
                        });
        notice = busy ? "Работа с файлом…" : "Хранилище занято";
    }

    @Override
    public void render(DrawContext ctx, int x, int y, float d) {
        paint(ctx);
        title(ctx);
        line(ctx, "Папка игры · rpm-archive-sync/exports", 10, 116, width - 20, muted());
        if (preview != null) {
            line(
                    ctx,
                    "Новые: " + preview.added() + " · существующие: " + preview.existing(),
                    10,
                    134,
                    width - 20,
                    foreground());
            line(ctx, "Конфликты: " + preview.conflicts(), 10, 148, width - 20, foreground());
        }
        super.render(ctx, x, y, d);
        feedback(ctx);
    }
}
