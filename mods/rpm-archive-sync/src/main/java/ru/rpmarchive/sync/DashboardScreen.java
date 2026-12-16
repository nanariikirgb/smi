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
    private Set<String> deliveryIds = Set.of();

    DashboardScreen(Screen parent, Set<String> ids) {
        this(parent, Tab.ITEMS);
        deliveryIds = ids;
    }

    private Tab tab;
    private boolean timeline = true;
    private List<Finding> recent = List.of();
    private ArchiveStore.View timelineView;
    private String timelineSearch = "", timelineDate = "";

    private int toolbar() {
        return width >= 570 ? 57 : 79;
    }

    private String query = "", historyQuery = "", date = "";
    private String rarity = "", collection = "", scope = "";
    private int names, prices, rarities, conflicts, sort;
    private boolean grid;
    private boolean savedGrid;
    private int offset;
    private String anchor = "";
    private List<Finding> visible = List.of();
    private ArchiveStore.View lastView;
    private long lastCatalog;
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
        super(parent, "RPM  /  ARCHIVE    2.1");
        this.tab = tab;
        grid = savedGrid = ui().grid();
    }

    @Override
    protected void init() {
        if (savedGrid != ui().grid()) grid = savedGrid = ui().grid();
        button("Закрыть", width - 61, 5, 52, this::close);
        int across = width >= 570 ? 8 : 4;
        int col = (width - 18) / across;
        for (int i = 0; i < 8; i++) {
            int x = 10 + (i % across) * col, y = 31 + (i / across) * 22;
            if (i < 6) {
                Tab dest = Tab.values()[i];
                nav(dest.title, x, y, col - 3, tab == dest, () -> go(dest));
            } else if (i == 6)
                button("Delivery", x, y, col - 3, () -> open(new DeliveryScreen(this)));
            else button("Настройки", x, y, col - 3, () -> open(new SettingsScreen(this)));
        }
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
                    "RPM Delivery",
                    10 + w * 2,
                    height - 38,
                    w - 2,
                    () -> open(new DeliveryScreen(this)));
        }
        if (tab == Tab.ITEMS || tab == Tab.QUEUE) {
            search =
                    field(
                            "Название, материал или CMD",
                            query,
                            10,
                            toolbar(),
                            width - 76,
                            100,
                            value -> {
                                query = value;
                                changeFilter();
                            });
            button("Фильтры", width - 64, toolbar(), 54, () -> open(new FilterScreen(this)));
            if (tab == Tab.ITEMS) {
                button(
                        grid ? "Список" : "Плитки",
                        10,
                        toolbar() + 23,
                        58,
                        () -> {
                            grid = !grid;
                            offset = 0;
                            clearAndInit();
                        });
                button(
                        "Импорт · экспорт",
                        71,
                        toolbar() + 23,
                        113,
                        () -> open(new TransferScreen(this)));
                button("Удалить", width - 67, toolbar() + 23, 57, this::remove);
                button("Снять", width - 114, toolbar() + 23, 45, () -> selected.clear());
            } else {
                int w = (width - 20) / 4;
                button("Все", 10, toolbar() + 23, w - 2, () -> preview("Все серверы", row -> true));
                button(
                        "Выбранные",
                        10 + w,
                        toolbar() + 23,
                        w - 2,
                        () -> preview("Выбранные", row -> selected.contains(row.id())));
                button(
                        "Текущий",
                        10 + 2 * w,
                        toolbar() + 23,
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
                        toolbar() + 23,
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
                    timeline ? "Название, CMD, сервер" : "Поиск по отчётам",
                    historyQuery,
                    10,
                    toolbar(),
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
                    toolbar(),
                    width / 2 - 10,
                    10,
                    text -> {
                        date = text;
                        offset = 0;
                    });
            int third = (width - 20) / 3;
            nav("Находки", 10, toolbar() + 23, third - 3, timeline, () -> switchHistory(true));
            nav(
                    "Отправки",
                    10 + third,
                    toolbar() + 23,
                    third - 3,
                    !timeline,
                    () -> switchHistory(false));
            if (!timeline) {
                button(
                        "Экспорт",
                        10 + third * 2,
                        toolbar() + 23,
                        third / 2 - 2,
                        this::exportHistory);
                button(
                        "Очистить",
                        10 + third * 2 + third / 2,
                        toolbar() + 23,
                        third / 2,
                        () ->
                                confirm(
                                        "Очистить историю отправок?",
                                        () -> {
                                            var store = ArchiveSyncClient.store();
                                            if (store != null) store.clearHistory();
                                        }));
            } else
                button(
                        date.isEmpty() ? "Сегодня" : "Все даты",
                        10 + third * 2,
                        toolbar() + 23,
                        third,
                        () -> {
                            date = date.isEmpty() ? LocalDate.now().toString() : "";
                            offset = 0;
                            clearAndInit();
                        });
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
        deliveryIds = Set.of();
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
            Set<String> deliveryIds,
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
                if (!deliveryIds.isEmpty() && !deliveryIds.contains(row.id())) continue;
                var item = row.item();
                if (tab == Tab.QUEUE
                        && (ArchiveSyncClient.catalog() == null
                                || !ArchiveSyncClient.catalog().sendable(row))) continue;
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
        long version =
                ArchiveSyncClient.catalog() == null ? 0 : ArchiveSyncClient.catalog().fetched();
        if (invalidated || view != lastView || version != lastCatalog) {
            lastCatalog = version;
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
                        deliveryIds,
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
        return toolbar() + 62;
    }

    private int rowHeight() {
        int base = tab == Tab.ITEMS && grid ? 60 : 43;
        return Math.min(
                height - top() - 18, Math.max(34, base * ui().cards() * ui().scale() / 10_000));
    }

    private int columns() {
        return tab == Tab.ITEMS && grid
                ? Math.max(1, (width - 20) / Math.max(98, 151 * ui().cards() / 100))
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
            case HISTORY -> offset = clamp(offset + motion, historyCount(), historyShown(), 1);
            case STATS -> offset = Math.max(0, Math.min(statsLines.size(), offset + motion));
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
        if (button == 0
                && tab == Tab.HISTORY
                && x >= 10
                && x < width - 10
                && y >= top()
                && y < top() + historyShown() * 43) {
            int i = offset + (int) (y - top()) / 43;
            if (i >= historyCount()) return false;
            if (timeline) {
                var f = discoveries().get(i);
                open(new FindingScreen(this, f, f.item()));
            } else open(new ReportScreen(this, reports().get(i)));
            return true;
        }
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
        if (width > 360)
            line(
                    ctx,
                    deliveryIds.isEmpty() ? tab.title : "RPM Delivery",
                    width - 154,
                    9,
                    86,
                    accent());
        update();
        var state = view();
        switch (tab) {
            case HOME -> home(ctx, state);
            case ITEMS, QUEUE -> items(ctx, mx, my);
            case HISTORY -> history(ctx, mx, my);
            case STATS -> statistics(ctx, state);
            case DIAG -> drawLines(ctx, diagnostics(), toolbar() + 6, height - 45, 0);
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
        var newest = new PriorityQueue<Finding>(Comparator.comparingLong(Finding::last));
        for (var row : items) {
            if (newest.size() < 8 || newest.peek().last() < row.last()) {
                newest.add(row);
                if (newest.size() > 8) newest.remove();
            }
        }
        latest =
                newest.stream().sorted(Comparator.comparingLong(Finding::last).reversed()).toList();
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
        int y = toolbar(), w = (width - 18) / 3;
        boolean on = ArchiveSyncClient.collecting();
        panel(ctx, 10, y, width - 20, 23, surface());
        int dot = on ? 0x62DCAD : muted();
        panel(ctx, 17, y + 8, 7, 7, 0xff000000 | dot);
        line(ctx, on ? "Сбор активен" : "Сбор выключен", 29, y + 8, 100, dot);
        String server = ArchiveSyncClient.server();
        line(ctx, server.isEmpty() ? "Вне сервера" : server, 130, y + 8, width - 146, muted());
        y += 28;
        int h = height > 290 ? 52 : 35;
        String[] labels = {"Модели", "К отправке", "Обработано"};
        long[] counts = {modelCount, pendingCount, doneCount};
        for (int i = 0; i < 3; i++) {
            int x = 10 + i * w;
            panel(ctx, x, y, w - 3, h, i == 1 ? mix(surface(), accent(), 18) : surface());
            line(ctx, labels[i], x + 8, y + 6, w - 12, muted());
            float scale = h > 40 ? 1.75f : 1.18f;
            ctx.getMatrices().push();
            ctx.getMatrices().translate(x + 8, y + (h > 40 ? 23 : 18), 0);
            ctx.getMatrices().scale(scale, scale, 1);
            line(ctx, Long.toString(counts[i]), 0, 0, w / 2, i == 1 ? accent() : foreground());
            ctx.getMatrices().pop();
        }
        y += h + 6;
        int bottom = height - 44;
        panel(ctx, 10, y, width - 20, bottom - y, surface());
        line(ctx, "Отправка   " + time(lastSuccess), 18, y + 6, width - 120, foreground());
        line(ctx, humanSize(state.bytes()), width - 90, y + 6, 75, muted());
        String status = api == null ? state.status() : api.progress().status();
        if (api != null && api.progress().total() == 0 && !state.history().isEmpty())
            status = state.history().get(0).result();
        line(ctx, status, 18, y + 19, width - 36, muted());
        if (bottom - y > 55) {
            ctx.fill(18, y + 34, width - 18, y + 35, mix(surface(), accent(), 18));
            line(ctx, DeliveryRun.result(), 18, y + 42, width - 36, accent());
        }
        if (bottom - y > 85) {
            line(ctx, "Последние находки", 18, y + 63, width - 36, muted());
            int i = 0;
            for (var f : latest) {
                if (y + 99 + i * 20 > bottom) break;
                int yy = y + 78 + i++ * 20;
                ctx.drawItem(
                        models.computeIfAbsent(
                                f.item().key(), k -> FindingScreen.preview(f.item())),
                        18,
                        yy);
                line(ctx, name(f.item()), 40, yy + 4, width - 190, foreground());
                line(ctx, time(f.last()), width - 119, yy + 4, 100, muted());
            }
        }
    }

    private List<Finding> latest = List.of();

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
            line(ctx, head, 10, top() - 14, width - 20, muted());
            return;
        }
        if (tab == Tab.QUEUE && progress != null && (progress.busy() || progress.total() > 0))
            head =
                    progress.status()
                            + " · "
                            + progress.completed()
                            + "/"
                            + progress.total()
                            + " · "
                            + head;
        line(ctx, head, 10, top() - 14, width - 20, muted());
        if (tab == Tab.QUEUE && progress != null && progress.busy() && progress.total() > 0)
            ctx.fill(
                    10,
                    top() - 3,
                    10 + (width - 20) * progress.completed() / progress.total(),
                    top() - 1,
                    0xFF000000 | accent());
        ctx.enableScissor(10, top(), width - 10, height - 15);
        int cols = columns(), w = (width - 20) / cols, h = rowHeight();
        for (int index = offset; index < Math.min(offset + capacity(), visible.size()); index++) {
            var row = visible.get(index);
            var item = row.item();
            int i = index - offset, x = 10 + i % cols * w, y = top() + i / cols * h;
            var state = status(row);
            int color = Rarity.colorOf(item.rarity(), muted());
            boolean hover = mx >= x && mx < x + w - 3 && my >= y && my < y + h - 3;
            boolean picked = selected.contains(row.id());
            int fill = mix(surface(), accent(), picked ? 25 : hover ? 13 : 0);
            panel(
                    ctx,
                    x,
                    y,
                    w - 3,
                    h - 3,
                    picked
                            ? 0xff000000 | accent()
                            : ui().borders() && !item.rarity().isEmpty()
                                    ? mix(surface(), color, 62)
                                    : fill);
            panel(ctx, x + 1, y + 1, w - 5, h - 5, fill);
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
            if (h >= 42 && (h >= 54 || !hover))
                line(
                        ctx,
                        (item.collection().isEmpty()
                                ? time(row.first())
                                : item.collection() + " · " + time(row.first())),
                        x + 8,
                        y + 29,
                        w - 16,
                        muted());
            if (h >= 54)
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
            if (hover && h >= 42 && h < 54)
                line(ctx, state.text, x + 8, y + h - 13, w - 16, accent());
        }
        ctx.disableScissor();
        rail(ctx, top(), height - 17, offset, capacity(), visible.size());
        if (visible.isEmpty())
            line(
                    ctx,
                    view().ready() ? "Подходящих записей пока нет" : view().status(),
                    12,
                    top() + 7,
                    width - 24,
                    muted());
    }

    private void switchHistory(boolean items) {
        timeline = items;
        historyQuery = "";
        offset = 0;
        clearAndInit();
    }

    private int historyShown() {
        return Math.max(1, (height - top() - 16) / 43);
    }

    private int historyCount() {
        return timeline ? discoveries().size() : reports().size();
    }

    private List<Finding> discoveries() {
        var v = view();
        if (v == timelineView && timelineSearch.equals(historyQuery) && date.equals(timelineDate))
            return recent;
        timelineView = v;
        timelineSearch = historyQuery;
        timelineDate = date;
        String q = lower(historyQuery.strip());
        return recent =
                v.items().stream()
                        .filter(
                                f ->
                                        date.isBlank()
                                                || f.last() > 0
                                                        && localDate(f.last())
                                                                .toString()
                                                                .equals(date))
                        .filter(
                                f ->
                                        q.isEmpty()
                                                || lower(
                                                                f.item().name()
                                                                        + " "
                                                                        + f.item().key()
                                                                        + " "
                                                                        + f.server())
                                                        .contains(q))
                        .sorted(Comparator.comparingLong(Finding::last).reversed())
                        .toList();
    }

    private void history(DrawContext ctx, int mx, int my) {
        int count = historyCount(), shown = historyShown();
        offset = clamp(offset, count, shown, 1);
        String title = timeline ? "Последние наблюдения" : "Отправки в API";
        line(
                ctx,
                title + "   /   " + count + "     ·     Нажмите для подробностей",
                10,
                top() - 14,
                width - 20,
                muted());
        if (count == 0)
            line(ctx, "Нет записей за этот период", 14, top() + 10, width - 28, muted());
        for (int i = offset; i < Math.min(offset + shown, count); i++) {
            int y = top() + (i - offset) * 43;
            boolean hover = mx >= 10 && mx < width - 10 && my >= y && my < y + 40;
            panel(ctx, 10, y, width - 20, 39, hover ? mix(surface(), accent(), 14) : surface());
            if (timeline) {
                var f = recent.get(i);
                var item = f.item();
                int color = Rarity.colorOf(item.rarity(), accent());
                ctx.fill(11, y + 5, 13, y + 34, 0xff000000 | color);
                ctx.drawItem(
                        models.computeIfAbsent(item.key(), k -> FindingScreen.preview(item)),
                        20,
                        y + 10);
                line(ctx, name(item), 44, y + 4, width - 175, foreground());
                line(ctx, time(f.last()), width - 119, y + 4, 102, muted());
                line(
                        ctx,
                        item.key() + "   /   " + price(item.price()) + "   " + item.rarity(),
                        44,
                        y + 15,
                        width - 62,
                        color);
                line(
                        ctx,
                        "×" + f.count() + "   ·   " + status(f).text + "   ·   " + f.server(),
                        44,
                        y + 26,
                        width - 62,
                        muted());
            } else {
                var r = filteredReports.get(i);
                int c = r.result().startsWith("Выполнено") ? 0x56C9A5 : 0xF0A465;
                ctx.fill(11, y + 5, 13, y + 34, 0xff000000 | c);
                line(ctx, r.result(), 19, y + 4, width - 147, c);
                line(ctx, time(r.time()), width - 119, y + 4, 102, muted());
                line(
                        ctx,
                        "Обработано "
                                + r.sent()
                                + "    Заявок "
                                + r.queued()
                                + "    Дублей "
                                + r.duplicates(),
                        19,
                        y + 15,
                        width - 36,
                        foreground());
                line(
                        ctx,
                        r.server() + "    /    " + r.duration() / 1000.0 + " с",
                        19,
                        y + 26,
                        width - 36,
                        muted());
            }
        }
        rail(ctx, top(), height - 17, offset, shown, count);
    }

    private void statistics(DrawContext ctx, ArchiveStore.View view) {
        metrics(view);
        int y = toolbar(), per = Math.max(1, (height - y - 15) / 17);
        offset = clamp(offset, statsLines.size(), per, 1);
        for (int i = offset; i < Math.min(statsLines.size(), offset + per); i++) {
            int yy = y + (i - offset) * 17;
            if (i % 2 == 0) panel(ctx, 10, yy, width - 20, 16, surface());
            String text = statsLines.get(i);
            line(
                    ctx,
                    text,
                    17,
                    yy + 4,
                    width - 32,
                    Rarity.colorOf(text.split(" · ")[0], foreground()));
        }
        rail(ctx, y, height - 16, offset, per, statsLines.size());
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
