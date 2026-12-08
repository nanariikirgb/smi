package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;

import org.lwjgl.glfw.GLFW;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

final class DashboardScreen extends ArchiveScreen {
    enum Tab {
        HOME("Главная"),
        ITEMS("Предметы"),
        QUEUE("Очередь"),
        HISTORY("История"),
        STATS("Статистика"),
        DIAG("Диагностика");
        final String title;

        Tab(String title) {
            this.title = title;
        }
    }

    private final Set<String> selected = new LinkedHashSet<>();
    private final Map<String, ItemStack> models =
            new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ItemStack> entry) {
                    return size() > 128;
                }
            };
    private Tab tab;
    private String query = "", historyQuery = "", date = "";
    private String rarity = "", collection = "", scope = "";
    private int names, prices, rarities, conflicts, sort;
    private boolean grid;
    private boolean savedGrid;
    private int offset;
    private String anchor = "";
    private List<Finding> visible = List.of();
    private ArchiveStore.View lastView;
    private boolean invalidated = true;
    private long filterRevision, shownRevision = -1, runningRevision;
    private java.util.concurrent.CompletableFuture<List<Finding>> filterJob;
    private TextFieldWidget search;
    private ArchiveStore.View metricsView;
    private long metricsCatalog = -1;
    private long modelCount, pendingCount, doneCount, lastSuccess;
    private List<String> statsLines = List.of();
    private LocalDate statsDay;
    private ArchiveStore.View reportsView;
    private String reportsQuery = "", reportsDate = "";
    private List<ArchiveStore.Report> filteredReports = List.of();

    DashboardScreen(Screen parent, Tab tab) {
        super(parent, "RPM / ARCHIVE 2.0");
        this.tab = tab;
        grid = savedGrid = ui().grid();
    }

    @Override
    protected void init() {
        if (savedGrid != ui().grid()) grid = savedGrid = ui().grid();
        button("Закрыть", width - 61, 5, 52, this::close);
        int col = (width - 20) / 4;
        for (int i = 0; i < Tab.values().length; i++) {
            Tab dest = Tab.values()[i];
            button(dest.title, 10 + (i % 4) * col, 32 + (i / 4) * 21, col - 2, () -> go(dest))
                            .active =
                    tab != dest;
        }
        button("Настройки", 10 + 2 * col, 53, col - 2, () -> open(new SettingsScreen(this)));
        if (tab == Tab.HOME) {
            int w = (width - 20) / 3;
            button("Просмотреть кэш", 10, height - 38, w - 2, () -> go(Tab.ITEMS));
            button(
                    "Отправить из кэша",
                    10 + w,
                    height - 38,
                    w - 2,
                    () -> preview("Все серверы", row -> true));
            button(
                    "Настройки",
                    10 + w * 2,
                    height - 38,
                    w - 2,
                    () -> open(new SettingsScreen(this)));
        }
        if (tab == Tab.ITEMS || tab == Tab.QUEUE) {
            search =
                    field(
                            "Название, материал или CMD",
                            query,
                            10,
                            80,
                            width - 76,
                            100,
                            value -> {
                                query = value;
                                changeFilter();
                            });
            button("Фильтры", width - 64, 80, 54, () -> open(new FilterScreen(this)));
            if (tab == Tab.ITEMS) {
                button(
                        grid ? "Список" : "Плитки",
                        10,
                        103,
                        58,
                        () -> {
                            grid = !grid;
                            offset = 0;
                            clearAndInit();
                        });
                button("Импорт · экспорт", 71, 103, 93, () -> open(new TransferScreen(this)));
                button("Удалить", width - 67, 103, 57, this::remove);
                button("Снять", width - 114, 103, 45, () -> selected.clear());
            } else {
                int w = (width - 20) / 4;
                button("Все", 10, 103, w - 2, () -> preview("Все серверы", row -> true));
                button(
                        "Выбранные",
                        10 + w,
                        103,
                        w - 2,
                        () -> preview("Выбранные", row -> selected.contains(row.id())));
                button(
                        "Текущий",
                        10 + 2 * w,
                        103,
                        w - 2,
                        () -> {
                            if (ArchiveSyncClient.server().isEmpty())
                                notice = "Откройте разрешённый сервер";
                            else
                                preview(
                                        ArchiveSyncClient.server(),
                                        row -> row.server().equals(ArchiveSyncClient.server()));
                        });
                button(
                        "Стоп",
                        10 + 3 * w,
                        103,
                        w - 2,
                        () -> {
                            var api = ArchiveSyncClient.api();
                            if (api != null && api.progress().busy()) {
                                api.cancel();
                                notice = "Последующие пакеты отменены";
                            }
                        });
            }
        } else search = null;
        if (tab == Tab.HISTORY) {
            field(
                    "Поиск по отчётам",
                    historyQuery,
                    10,
                    80,
                    width / 2 - 16,
                    100,
                    text -> {
                        historyQuery = text;
                        offset = 0;
                    });
            field(
                    "Дата: ГГГГ-ММ-ДД",
                    date,
                    width / 2,
                    80,
                    width / 2 - 10,
                    10,
                    text -> {
                        date = text;
                        offset = 0;
                    });
            button("Экспорт отчёта", 10, 103, 104, this::exportHistory);
            button(
                    "Очистить историю",
                    width - 114,
                    103,
                    104,
                    () ->
                            confirm(
                                    "Очистить историю отправок?",
                                    () -> {
                                        var store = ArchiveSyncClient.store();
                                        if (store != null) store.clearHistory();
                                    }));
        }
        if (tab == Tab.DIAG) {
            button(
                    "Проверить соединение",
                    10,
                    height - 37,
                    130,
                    () -> {
                        var api = ArchiveSyncClient.api();
                        if (!ArchiveCredentials.OFFICIAL_API.equals(
                                ArchiveSyncClient.settings().endpoint())) {
                            notice = ArchiveSyncClient.credentialsStatus();
                        } else {
                            notice =
                                    api != null && api.check()
                                            ? "Проверяем публичный каталог…"
                                            : "Подождите завершения запроса";
                        }
                    });
            button(
                    "Скопировать диагностику",
                    width - 155,
                    height - 37,
                    145,
                    () -> {
                        client.keyboard.setClipboard(String.join("\n", diagnostics()));
                        notice = "Отчёт скопирован";
                    });
        }
    }

    void showQueue() {
        go(Tab.QUEUE);
    }

    private void go(Tab to) {
        tab = to;
        offset = 0;
        invalidated = true;
        notice = "";
        clearAndInit();
    }

    private void changeFilter() {
        offset = 0;
        invalidated = true;
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    private static boolean has(int setting, boolean value) {
        return setting == 0 || value == (setting == 1);
    }

    private record Filter(
            Tab tab,
            String query,
            String scope,
            String rarity,
            String collection,
            int names,
            int prices,
            int rarities,
            int conflicts,
            int sort) {
        List<Finding> apply(List<Finding> source) {
            var terms = lower(query).trim().split("\\s+");
            var rows = new ArrayList<Finding>();
            for (var row : source) {
                var item = row.item();
                if (tab == Tab.QUEUE && row.done() && !row.conflict()) continue;
                if (!scope.isEmpty() && !scope.equals(row.server())
                        || !rarity.isEmpty() && !rarity.equals(item.rarity())
                        || !collection.isEmpty() && !collection.equalsIgnoreCase(item.collection())
                        || !has(names, !item.name().isEmpty())
                        || !has(prices, item.price() != null)
                        || !has(rarities, !item.rarity().isEmpty())
                        || !has(conflicts, row.conflict())) continue;
                String searchable =
                        lower(
                                item.name()
                                        + " "
                                        + item.material()
                                        + " "
                                        + item.customModelData()
                                        + " "
                                        + item.key());
                boolean matches = true;
                for (String term : terms)
                    if (!searchable.contains(term)) {
                        matches = false;
                        break;
                    }
                if (matches) rows.add(row);
            }
            rows.sort(
                    switch (sort) {
                        case 1 ->
                                Comparator.comparing(
                                        row -> name(row.item()), String.CASE_INSENSITIVE_ORDER);
                        case 2 ->
                                Comparator.comparing(
                                        row -> row.item().price(),
                                        Comparator.nullsLast(Comparator.naturalOrder()));
                        default ->
                                Comparator.comparingLong((Finding row) -> row.first()).reversed();
                    });
            return List.copyOf(rows);
        }
    }

    private void update() {
        var view = view();
        if (invalidated || view != lastView) {
            invalidated = false;
            lastView = view;
            filterRevision++;
        }
        if (filterJob != null && filterJob.isDone()) {
            if (runningRevision == filterRevision) {
                try {
                    visible = filterJob.join();
                } catch (java.util.concurrent.CompletionException ex) {
                    visible = List.of();
                    notice = "Ошибка сортировки кэша";
                }
                shownRevision = filterRevision;
            }
            filterJob = null;
        }
        if ((tab != Tab.ITEMS && tab != Tab.QUEUE)
                || shownRevision == filterRevision
                || filterJob != null) return;
        var filter =
                new Filter(
                        tab,
                        query,
                        scope,
                        rarity,
                        collection,
                        names,
                        prices,
                        rarities,
                        conflicts,
                        sort);
        runningRevision = filterRevision;
        filterJob =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> filter.apply(view.items()));
    }

    private int top() {
        return 142;
    }

    private int rowHeight() {
        int base = tab == Tab.ITEMS && grid ? 53 : 41;
        return Math.max(32, base * ui().cards() * ui().scale() / 10_000);
    }

    private int columns() {
        return tab == Tab.ITEMS && grid
                ? Math.max(1, (width - 20) / Math.max(98, 132 * ui().cards() / 100))
                : 1;
    }

    private int shown() {
        return Math.max(1, (height - top() - 18) / rowHeight());
    }

    private int capacity() {
        return columns() * shown();
    }

    private int clamp(int pos, int count, int perPage, int step) {
        int max = Math.max(0, ((count + step - 1) / step) * step - perPage);
        return Math.max(0, Math.min(pos, max));
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double delta) {
        if (tab == Tab.ITEMS || tab == Tab.QUEUE || tab == Tab.HISTORY || tab == Tab.STATS) {
            refreshOffset((int) -Math.signum(delta));
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, delta);
    }

    private void refreshOffset(int motion) {
        update();
        switch (tab) {
            case HISTORY ->
                    offset =
                            clamp(
                                    offset + motion,
                                    reports().size(),
                                    Math.max(1, (height - 155) / 37),
                                    1);
            case STATS -> offset = Math.max(0, Math.min(12, offset + motion));
            default ->
                    offset =
                            clamp(
                                    offset + motion * columns(),
                                    visible.size(),
                                    capacity(),
                                    columns());
        }
    }

    @Override
    public boolean keyPressed(int key, int scan, int modifiers) {
        if ((tab == Tab.ITEMS || tab == Tab.QUEUE)
                && key == GLFW.GLFW_KEY_A
                && hasControlDown()
                && (search == null || !search.isFocused())) {
            update();
            if (shownRevision == filterRevision) visible.forEach(row -> selected.add(row.id()));
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_DOWN || key == GLFW.GLFW_KEY_PAGE_UP) {
            refreshOffset(key == GLFW.GLFW_KEY_PAGE_DOWN ? shown() : -shown());
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        if (super.mouseClicked(x, y, button)) return true;
        if ((tab != Tab.ITEMS && tab != Tab.QUEUE)
                || x < 10
                || x >= width - 10
                || y < top()
                || y >= Math.min(top() + shown() * rowHeight(), height - 15)) return false;
        update();
        if (shownRevision != filterRevision) return false;
        int column = Math.min(columns() - 1, (int) (x - 10) / ((width - 20) / columns()));
        int index = offset + (int) (y - top()) / rowHeight() * columns() + column;
        if (index >= visible.size()) return false;
        var row = visible.get(index);
        if (button == 0 && hasShiftDown() && !anchor.isEmpty()) {
            int begin = -1;
            for (int i = 0; i < visible.size(); i++)
                if (visible.get(i).id().equals(anchor)) {
                    begin = i;
                    break;
                }
            if (begin < 0) begin = index;
            for (int i = Math.min(begin, index); i <= Math.max(begin, index); i++)
                selected.add(visible.get(i).id());
        } else if (button == 1
                || hasControlDown()
                || (x - 10) - column * ((width - 20) / columns()) < 22) {
            if (!selected.remove(row.id())) selected.add(row.id());
            anchor = row.id();
        } else if (button == 0) open(new FindingScreen(this, row, row.item()));
        return true;
    }

    private void confirm(String message, Runnable accepted) {
        open(
                new ConfirmScreen(
                        ok -> {
                            open(this);
                            if (ok) accepted.run();
                        },
                        Text.literal(message),
                        Text.empty()));
    }

    private void remove() {
        var store = ArchiveSyncClient.store();
        if (store == null || selected.isEmpty()) {
            notice = "Выберите записи";
            return;
        }
        Set<String> ids =
                store.view().items().stream()
                        .map(Finding::id)
                        .filter(selected::contains)
                        .collect(Collectors.toSet());
        if (ids.isEmpty()) return;
        confirm(
                "Удалить записей: " + ids.size() + "?",
                () -> {
                    store.remove(ids);
                    selected.removeAll(ids);
                });
    }

    private void preview(String label, Predicate<Finding> filter) {
        var api = ArchiveSyncClient.api();
        var store = ArchiveSyncClient.store();
        var catalog = ArchiveSyncClient.catalog();
        if (api == null || store == null || catalog == null || api.progress().busy()) {
            notice = "Дождитесь завершения текущей операции";
            return;
        }
        if (!ArchiveSyncClient.allowed()) {
            notice = "Войдите на разрешённый сервер";
            return;
        }
        if (ArchiveSyncClient.uploadToken().isEmpty()) {
            notice = ArchiveSyncClient.credentialsStatus();
            return;
        }
        var rows =
                store.view().items().stream()
                        .filter(filter)
                        .filter(catalog::sendable)
                        .filter(r -> r.item().valid())
                        .toList();
        if (rows.isEmpty()) {
            notice = "Нет записей к отправке. Проверьте статусы и конфликты.";
            return;
        }
        var counts = new TreeMap<String, Integer>();
        rows.forEach(r -> counts.merge(r.server(), 1, Integer::sum));
        open(new SubmitScreen(this, new ArchiveApi.Submission(label, rows, counts)));
    }

    private List<ArchiveStore.Report> reports() {
        var state = view();
        if (reportsView == state && reportsQuery.equals(historyQuery) && reportsDate.equals(date))
            return filteredReports;
        reportsView = state;
        reportsQuery = historyQuery;
        reportsDate = date;
        LocalDate day = null;
        if (!date.isBlank())
            try {
                day = LocalDate.parse(date);
            } catch (DateTimeParseException e) {
                return filteredReports = List.of();
            }
        var wanted = day;
        return filteredReports =
                state.history().stream()
                        .filter(
                                r ->
                                        (wanted == null || localDate(r.time()).equals(wanted))
                                                && lower(
                                                                r.server()
                                                                        + " "
                                                                        + r.result()
                                                                        + " "
                                                                        + time(r.time()))
                                                        .contains(lower(historyQuery)))
                        .toList();
    }

    private static LocalDate localDate(long time) {
        return Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    private void exportHistory() {
        var store = ArchiveSyncClient.store();
        if (store == null) return;
        var rows = reports();
        boolean queued =
                store.task(
                        () -> {
                            String status;
                            try {
                                var target =
                                        store.exports()
                                                .resolve(
                                                        "rpm-history-"
                                                                + System.currentTimeMillis()
                                                                + ".json");
                                ArchiveTransfer.history(target, rows);
                                status = "Готово · " + target.getFileName();
                            } catch (java.io.IOException e) {
                                status = "Ошибка записи отчёта";
                            }
                            String msg = status;
                            client.execute(() -> notice = msg);
                        });
        notice = queued ? "Экспорт…" : "Хранилище занято";
    }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        paint(ctx);
        title(ctx);
        update();
        var state = view();
        switch (tab) {
            case HOME -> home(ctx, state);
            case ITEMS, QUEUE -> items(ctx, mx, my);
            case HISTORY -> history(ctx);
            case STATS -> statistics(ctx, state);
            case DIAG -> drawLines(ctx, diagnostics(), 84, height - 45, 0);
        }
        super.render(ctx, mx, my, delta);
        feedback(ctx);
    }

    private List<String> diagnostics() {
        var loader = net.fabricmc.loader.api.FabricLoader.getInstance();
        var api = ArchiveSyncClient.api();
        var d = api == null ? new ArchiveApi.Diagnostics(0, 0, "Загрузка") : api.diagnostics();
        return List.of(
                "RPM Archive Sync " + version(loader, "rpm_archive_sync"),
                "Minecraft "
                        + version(loader, "minecraft")
                        + " · Fabric Loader "
                        + version(loader, "fabricloader"),
                ArchiveSyncClient.configuration() + " · " + ArchiveSyncClient.credentialsStatus(),
                api == null ? "Публичный каталог ещё не проверялся" : api.availability(),
                d.status(),
                view().status(),
                "HTTP " + (d.code() == 0 ? "—" : d.code()) + " · " + time(d.time()),
                "Ожидают отправки: " + pending(view()) + " · " + humanSize(view().bytes()));
    }

    private static String version(net.fabricmc.loader.api.FabricLoader loader, String id) {
        return loader.getModContainer(id)
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("—");
    }

    private long pending(ArchiveStore.View state) {
        metrics(state);
        return pendingCount;
    }

    private void metrics(ArchiveStore.View state) {
        var catalog = ArchiveSyncClient.catalog();
        long version = catalog == null ? 0 : catalog.fetched();
        LocalDate today = LocalDate.now();
        if (metricsView == state && metricsCatalog == version && today.equals(statsDay)) return;
        metricsView = state;
        metricsCatalog = version;
        statsDay = today;
        var items = state.items();
        var unique = new HashSet<String>();
        var distribution = new HashMap<String, Integer>();
        pendingCount = 0;
        doneCount = 0;
        int todayCount = 0, noPrice = 0, noName = 0, noRarity = 0, conflictCount = 0;
        for (var row : items) {
            var item = row.item();
            unique.add(item.key());
            if (catalog != null && catalog.sendable(row)) pendingCount++;
            if (row.done()) doneCount++;
            if (row.first() > 0 && localDate(row.first()).equals(today)) todayCount++;
            if (item.price() == null) noPrice++;
            if (item.name().isEmpty()) noName++;
            if (item.rarity().isEmpty()) noRarity++;
            if (row.conflict()) conflictCount++;
            distribution.merge(item.rarity(), 1, Integer::sum);
        }
        modelCount = unique.size();
        lastSuccess =
                state.history().stream()
                        .filter(r -> r.sent() > 0)
                        .mapToLong(ArchiveStore.Report::time)
                        .findFirst()
                        .orElse(0);
        long successes =
                state.history().stream()
                        .filter(r -> r.sent() > 0 && r.result().startsWith("Выполнено"))
                        .count();
        var lines =
                new ArrayList<>(
                        List.of(
                                "Уникальных находок: "
                                        + items.size()
                                        + " · за сессию: "
                                        + state.session(),
                                "Сегодня: " + todayCount,
                                "Без цены: " + noPrice + " · без названия: " + noName,
                                "Без редкости: " + noRarity + " · конфликтов: " + conflictCount,
                                "Успешных отправок: "
                                        + successes
                                        + " · "
                                        + humanSize(state.bytes())));
        for (var r : Rarity.values())
            lines.add(r.label + " · " + distribution.getOrDefault(r.label, 0));
        statsLines = List.copyOf(lines);
    }

    private void home(DrawContext ctx, ArchiveStore.View state) {
        metrics(state);
        var api = ArchiveSyncClient.api();
        panel(ctx, 10, 80, width - 20, Math.max(1, height - 124), surface());
        drawLines(
                ctx,
                List.of(
                        "Сбор " + (ArchiveSyncClient.collecting() ? "активен" : "выключен"),
                        "Сервер: "
                                + (ArchiveSyncClient.server().isEmpty()
                                        ? "—"
                                        : ArchiveSyncClient.server()),
                        "Моделей: " + modelCount + " · к отправке: " + pendingCount,
                        "Обработано: " + doneCount + " · кэш: " + humanSize(state.bytes()),
                        "Последняя отправка: " + time(lastSuccess),
                        api == null ? state.status() : api.progress().status()),
                88,
                height - 41,
                0);
    }

    private void drawLines(DrawContext ctx, List<String> lines, int y, int bottom, int skip) {
        for (int i = skip;
                i < lines.size() && y + 9 < bottom;
                i++, y += Math.max(9, 11 * ui().scale() / 100))
            line(ctx, lines.get(i), 16, y, width - 32, foreground());
    }

    private void items(DrawContext ctx, int mx, int my) {
        offset = clamp(offset, visible.size(), capacity(), columns());
        var progress = ArchiveSyncClient.api() == null ? null : ArchiveSyncClient.api().progress();
        String head =
                shownRevision == filterRevision
                        ? "Записи: " + visible.size() + " · выбрано: " + selected.size()
                        : "Обновление списка…";
        if (shownRevision != filterRevision && visible.isEmpty()) {
            line(ctx, head, 10, 128, width - 20, muted());
            return;
        }
        if (tab == Tab.QUEUE && progress != null)
            head =
                    progress.status()
                            + " · "
                            + progress.completed()
                            + "/"
                            + progress.total()
                            + " · "
                            + head;
        line(ctx, head, 10, 128, width - 20, muted());
        if (tab == Tab.QUEUE && progress != null && progress.busy() && progress.total() > 0)
            ctx.fill(
                    10,
                    139,
                    10 + (width - 20) * progress.completed() / progress.total(),
                    141,
                    0xFF000000 | accent());
        ctx.enableScissor(10, top(), width - 10, height - 15);
        int cols = columns(), w = (width - 20) / cols, h = rowHeight();
        for (int index = offset; index < Math.min(offset + capacity(), visible.size()); index++) {
            var row = visible.get(index);
            var item = row.item();
            int i = index - offset, x = 10 + i % cols * w, y = top() + i / cols * h;
            var state = status(row);
            int color = Rarity.colorOf(item.rarity(), muted());
            if (ui().borders() && !item.rarity().isEmpty())
                panel(ctx, x, y, w - 3, h - 3, 0xFF000000 | color);
            panel(ctx, x + 1, y + 1, w - 5, h - 5, surface());
            if (state == CatalogStatus.State.NEW
                    || state == CatalogStatus.State.MISSING
                    || state == CatalogStatus.State.CONFLICT)
                ctx.fill(x + 2, y + 3, x + 4, y + h - 6, 0xFF000000 | accent());
            line(
                    ctx,
                    selected.contains(row.id()) ? "■" : "□",
                    x + 7,
                    y + 5,
                    12,
                    selected.contains(row.id()) ? accent() : muted());
            ctx.drawItem(
                    models.computeIfAbsent(item.key(), k -> FindingScreen.preview(item)),
                    x + 20,
                    y + 4);
            line(ctx, name(item), x + 39, y + 5, w - 46, foreground());
            line(
                    ctx,
                    price(item.price()) + (item.rarity().isEmpty() ? "" : " · " + item.rarity()),
                    x + 39,
                    y + 16,
                    w - 46,
                    color);
            if (h >= 39)
                line(
                        ctx,
                        (item.collection().isEmpty()
                                ? time(row.first())
                                : item.collection() + " · " + time(row.first())),
                        x + 8,
                        y + 29,
                        w - 16,
                        muted());
            if (h >= 51)
                line(
                        ctx,
                        tab == Tab.QUEUE
                                        && ArchiveSyncClient.catalog() != null
                                        && ArchiveSyncClient.catalog().sendable(row)
                                ? CatalogStatus.State.PENDING.text + " · " + state.text
                                : state.text,
                        x + 8,
                        y + 40,
                        w - 16,
                        accent());
            if (mx >= x && mx < x + w && my >= y && my < y + h - 3 && h < 51)
                line(ctx, state.text, x + 8, y + h - 13, w - 16, accent());
        }
        ctx.disableScissor();
        if (visible.isEmpty())
            line(
                    ctx,
                    view().ready() ? "Подходящих записей пока нет" : view().status(),
                    12,
                    150,
                    width - 24,
                    muted());
    }

    private void history(DrawContext ctx) {
        var found = reports();
        int shown = Math.max(1, (height - 143) / 37);
        offset = clamp(offset, found.size(), shown, 1);
        line(ctx, "Операции: " + found.size(), 10, 128, width - 20, muted());
        for (int i = offset; i < Math.min(offset + shown, found.size()); i++) {
            var r = found.get(i);
            int y = 142 + (i - offset) * 37;
            panel(ctx, 10, y, width - 20, 34, surface());
            line(
                    ctx,
                    time(r.time()) + " · " + r.server() + " · " + r.duration() / 1000.0 + " с",
                    15,
                    y + 3,
                    width - 30,
                    foreground());
            line(
                    ctx,
                    "Обработано "
                            + r.sent()
                            + " · заявок "
                            + r.queued()
                            + " · известных "
                            + r.known()
                            + " · дублей "
                            + r.duplicates()
                            + " · пропущено "
                            + r.skipped(),
                    15,
                    y + 13,
                    width - 30,
                    muted());
            line(
                    ctx,
                    r.result()
                            + " · опубликовано "
                            + r.published()
                            + " · уведомление "
                            + (r.logNotified() ? "да" : "—"),
                    15,
                    y + 23,
                    width - 30,
                    accent());
        }
    }

    private void statistics(DrawContext ctx, ArchiveStore.View view) {
        metrics(view);
        drawLines(ctx, statsLines, 85, height - 15, Math.min(offset, statsLines.size() - 1));
    }

    private static final class FilterScreen extends ArchiveScreen {
        private final DashboardScreen target;

        FilterScreen(DashboardScreen target) {
            super(target, "Фильтры находок");
            this.target = target;
        }

        @Override
        protected void init() {
            int w = (width - 24) / 2, x = 10;
            var labels = List.of("Все", "Есть", "Нет");
            button(
                    "Название · " + labels.get(target.names),
                    x,
                    61,
                    w,
                    () -> {
                        target.names = (target.names + 1) % 3;
                        refresh();
                    });
            button(
                    "Цена · " + labels.get(target.prices),
                    x + w + 4,
                    61,
                    w,
                    () -> {
                        target.prices = (target.prices + 1) % 3;
                        refresh();
                    });
            button(
                    "Редкость · " + labels.get(target.rarities),
                    x,
                    83,
                    w,
                    () -> {
                        target.rarities = (target.rarities + 1) % 3;
                        refresh();
                    });
            button(
                    "Конфликт · " + labels.get(target.conflicts),
                    x + w + 4,
                    83,
                    w,
                    () -> {
                        target.conflicts = (target.conflicts + 1) % 3;
                        refresh();
                    });
            var all = new ArrayList<String>();
            all.add("");
            for (var r : Rarity.values()) all.add(r.label);
            button(
                    target.rarity.isEmpty() ? "Все редкости" : target.rarity,
                    x,
                    39,
                    w,
                    () -> pick("Редкость", all, v -> target.rarity = v));
            button(
                    target.collection.isEmpty() ? "Все коллекции" : target.collection,
                    x + w + 4,
                    39,
                    w,
                    () -> {
                        var names = new TreeSet<String>();
                        view().items().forEach(r -> names.add(r.item().collection()));
                        names.add("");
                        pick("Коллекция", List.copyOf(names), v -> target.collection = v);
                    });
            button(
                    "Сортировка · " + List.of("Дата", "Название", "Цена").get(target.sort),
                    x,
                    105,
                    w,
                    () -> {
                        target.sort = (target.sort + 1) % 3;
                        refresh();
                    });
            button(
                    target.scope.isEmpty() ? "Все серверы" : "Сервер",
                    x + w + 4,
                    105,
                    w,
                    () -> {
                        var servers = new TreeSet<String>();
                        view().items().forEach(r -> servers.add(r.server()));
                        servers.add("");
                        pick("Сервер", List.copyOf(servers), v -> target.scope = v);
                    });
            button("Готово", x, height - 33, width - 20, this::close);
        }

        void pick(String title, List<String> values, java.util.function.Consumer<String> select) {
            open(
                    new ChoiceScreen(
                            this,
                            title,
                            values,
                            v -> {
                                select.accept(v);
                                target.changeFilter();
                            }));
        }

        void refresh() {
            target.changeFilter();
            clearAndInit();
        }

        @Override
        public void render(DrawContext ctx, int x, int y, float d) {
            paint(ctx);
            title(ctx);
            super.render(ctx, x, y, d);
        }
    }
}
