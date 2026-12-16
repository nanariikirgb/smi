package ru.rpmarchive.sync;

import com.google.gson.*;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public final class ArchiveChecks {
    public static void main(String[] args) throws Exception {
        configAndParsing();
        localCredentials();
        nbtDisplay();
        ReleaseChecks.run();
        migrationAndTransfer();
        protocol();
        benchmark();
        System.out.println(
                "PASS configuration, parser, migration, conflicts, persistence, backup, JSON/CSV,"
                        + " API limits and retry");
    }

    private static void configAndParsing() throws Exception {
        var path = Files.createTempDirectory("rpm-settings").resolve("config.json");
        var servers = List.of("play.rpmserver.com:25565", "mc.rpmserver.com:25565");
        String token = "test".repeat(10);
        CacheFiles.write(
                path,
                Map.of(
                        "enabled",
                        true,
                        "servers",
                        servers,
                        "endpoint",
                        ArchiveConfig.DEFAULT.endpoint().toString(),
                        "token",
                        token,
                        "menuKey",
                        297));
        var config = ArchiveConfig.load(path);
        assert config.servers().equals(servers)
                && config.token().equals(token)
                && config.menuKey() == 297;
        assert config.ui().equals(UiPreferences.DEFAULT);
        config.save(path);
        assert ArchiveConfig.load(path).equals(config);
        assert ArchiveConfig.DEFAULT.token().isEmpty();
        assert Rarity.canonical("rare").equals("Rare");
        assert Rarity.canonical(" pReMiUm ").equals("Rare");
        assert Rarity.canonical("Uncommon").equals("Uncommon");
        for (var alias : List.of("Basic", "Luxury", "Ultimate", "Elite")) {
            assert Rarity.canonical(alias).isEmpty();
        }
        assert Rarity.inCatalog("Basic").equals("Common");
        assert Rarity.inCatalog("Luxury").equals("Legendary");
        assert Rarity.inCatalog("Ultimate").equals("Ultra");
        assert ItemReader.collectionLabel("Коллекция «Old Style»").equals("Old Style");
        assert ItemReader.collectionLabel("[Collection]").isEmpty();
        assert !ItemReader.safeName("example@domain.org");
        assert !ItemReader.safeCollection("https://example.org");
        assert new ArchiveItem("paper", 1, "", 0L, "", "").valid();
        assert !new ArchiveItem("stone", 1, "Образец", null, "", "").valid();
        var literal = ItemReader.class.getDeclaredMethod("literal", String.class, boolean.class);
        literal.setAccessible(true);
        assert literal.invoke(null, "\"Переименование\"", true).equals("");
        assert literal.invoke(null, "{\"text\":\"§x§a§b§c§d§e§f[CoLlAb]\",\"italic\":false}", false)
                .equals("[CoLlAb]");
        assert literal.invoke(
                        null, "{\"text\":\"Цена\",\"clickEvent\":{\"value\":\"ignored\"}}", false)
                .equals("");
    }

    private static void localCredentials() throws Exception {
        Path directory = Files.createTempDirectory("rpm-credentials");
        Path file = directory.resolve(ArchiveCredentials.LOCAL_FILE);
        String fallback = "local-default-token-".repeat(2);
        assert ArchiveCredentials.loadDefault(directory).isEmpty();
        Files.writeString(file, fallback + System.lineSeparator());
        assert ArchiveCredentials.loadDefault(directory).equals(fallback);
        assert ArchiveCredentials.forUpload(ArchiveConfig.DEFAULT, fallback).equals(fallback);
        var defaults = ArchiveConfig.DEFAULT;
        String custom = "configured".repeat(4);
        var configured =
                new ArchiveConfig(
                        false,
                        defaults.servers(),
                        defaults.endpoint(),
                        custom,
                        defaults.menuKey(),
                        defaults.ui());
        assert ArchiveCredentials.forUpload(configured, fallback).equals(custom);
        assert !configured.toString().contains(custom);
        var other =
                new ArchiveConfig(
                        false,
                        defaults.servers(),
                        URI.create("https://smi-pearl.vercel.app.example.org/api/game-items"),
                        custom,
                        defaults.menuKey(),
                        defaults.ui());
        assert ArchiveCredentials.forUpload(other, fallback).isEmpty();
        for (String invalid : List.of("invalid", fallback + "\n" + fallback, "a".repeat(1025))) {
            Files.writeString(file, invalid);
            try {
                ArchiveCredentials.loadDefault(directory);
                throw new AssertionError("Invalid token file accepted");
            } catch (IOException expected) {
                assert !expected.getMessage().contains(fallback);
            }
        }
    }

    private static void nbtDisplay() {
        var lore = new net.minecraft.nbt.NbtList();
        lore.add(net.minecraft.nbt.NbtString.of("\"§7Государственная цена: 0$\""));
        lore.add(net.minecraft.nbt.NbtString.of("\"§d[pReMiUm]\""));
        lore.add(net.minecraft.nbt.NbtString.of("\"Коллекция «Old Style»\""));
        var display = new net.minecraft.nbt.NbtCompound();
        display.put("Lore", lore);
        display.putString("Name", "{\"text\":\"Предмет RPM\",\"italic\":false}");
        var copy = display.copy();
        var read = ItemReader.parseDisplay("paper", 1, display);
        assert read != null
                && read.price() == 0
                && read.name().equals("Предмет RPM")
                && read.rarity().equals("Rare")
                && read.collection().equals("Old Style");
        assert display.equals(copy);
        display.putString("Name", "{\"text\":\"Моё переименование\"}");
        assert ItemReader.parseDisplay("paper", 1, display).name().isEmpty();
        for (var entry :
                Map.of(
                                "Rare",
                                "Rare",
                                "Premium",
                                "Rare",
                                "Uncommon",
                                "Uncommon",
                                "Basic",
                                "",
                                "Luxury",
                                "",
                                "Ultimate",
                                "")
                        .entrySet()) {
            var lines = new net.minecraft.nbt.NbtList();
            lines.add(
                    net.minecraft.nbt.NbtString.of(
                            CacheFiles.JSON.toJson("§a[" + entry.getKey() + "]")));
            lines.add(net.minecraft.nbt.NbtString.of(CacheFiles.JSON.toJson("Цена: 0$")));
            display.put("Lore", lines);
            ArchiveItem observed = ItemReader.parseDisplay("paper", 1, display);
            var payload =
                    com.google.gson.JsonParser.parseString(CacheFiles.JSON.toJson(observed))
                            .getAsJsonObject();
            assert payload.get("rarity").getAsString().equals(entry.getValue()) : entry.getKey();
        }
        assert new ArchiveItem("paper", 1, "", null, "Uncommon", "")
                .normalized()
                .rarity()
                .equals("Uncommon");
    }

    private static void migrationAndTransfer() throws Exception {
        var game = Files.createTempDirectory("rpm-migrate");
        var config = ArchiveConfig.DEFAULT;
        var one = config.servers().get(0);
        var oldRoot = game.resolve("rpm-archive-sync");
        var a = item(1, "Первая", null);
        var b = item(2, "Вторая", 0L);
        var shared = item(4, "Ранее отправленная", 200L);
        CacheFiles.write(
                oldRoot.resolve(CacheFiles.digest(one + "\n" + config.endpoint()))
                        .resolve("state.json"),
                Map.of("version", 1, "pending", List.of(a), "confirmed", List.of()));
        CacheFiles.write(
                oldRoot.resolve("shared-" + CacheFiles.digest(config.endpoint().toString()))
                        .resolve("state.json"),
                Map.of(
                        "version",
                        2,
                        "pending",
                        List.of(b),
                        "sent",
                        List.of(shared),
                        "confirmed",
                        List.of()));
        List<Finding> cached;
        var store = new ArchiveStore(game, config);
        try {
            until(() -> store.view().ready() && store.view().items().size() == 3);
            assert store.view().items().stream().filter(Finding::done).count() == 1;
            store.offer(one, item(1, "Первая", 0L));
            until(() -> store.view().items().get(0).item().price() != null);
            store.offer(one, item(1, "Иное название", 100L));
            until(() -> store.view().items().get(0).conflict());
            var changed = store.view().items().get(0);
            assert changed.first() == 0 && changed.last() > 0 && changed.count() == 3;
            assert changed.item().price() == 0 && changed.alternatives().get(0).price() == 100;
            store.edit(changed.id(), changed.alternatives().get(0), true);
            until(() -> !store.view().items().get(0).conflict());
            cached = store.view().items();
            for (boolean csv : new boolean[] {false, true}) {
                var file = game.resolve(csv ? "export.csv" : "export.json");
                ArchiveTransfer.export(file, cached, csv, store.endpointId());
                var result = ArchiveTransfer.inspect(file, cached, store.endpointId());
                assert result.items().equals(cached)
                        && result.existing() == 3
                        && result.added() == 0;
            }
        } finally {
            store.close();
        }
        var state =
                oldRoot.resolve("v3-" + CacheFiles.digest(config.endpoint().toString()))
                        .resolve("cache.json");
        until(() -> Files.exists(state.resolveSibling("cache.bak.json")));
        // The writer releases its lock asynchronously during shutdown.
        Thread.sleep(300);
        Files.writeString(state, "bad", StandardCharsets.UTF_8);
        try (var restored = new ArchiveStore(game, config)) {
            until(() -> restored.view().ready() && restored.view().items().size() == 3);
            assert restored.view().status().contains("восстановлен");
        }
    }

    private static void protocol() throws Exception {
        var models = new ArrayList<Finding>();
        for (int i = 0; i < 67; i++)
            models.add(
                    Finding.first(
                            "mc.rpmserver.com:25565", item(1, "Проверка " + i, null), 1, false));
        assert ArchiveApi.batches(models).stream()
                .map(List::size)
                .toList()
                .equals(List.of(32, 32, 3));
        assert CacheFiles.JSON.toJson(models.get(0).item()).contains("\"price\":null");
        assert ArchiveApi.retryAfter("61") == 61;
        try {
            ArchiveApi.acknowledgement(
                    "{\"ok\":true,\"processed\":0}".getBytes(StandardCharsets.UTF_8), 1);
            throw new AssertionError();
        } catch (ArchiveApi.ApiFailure expected) {
        }
        var count = new AtomicInteger();
        var posted = new AtomicInteger();
        var code = new AtomicInteger(503);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var redirected = new AtomicInteger();
        server.createContext(
                "/untrusted",
                ex -> {
                    redirected.incrementAndGet();
                    reply(ex, 200, "{}");
                });
        server.createContext(
                "/api/catalog",
                ex -> {
                    assert ex.getRequestHeaders().getFirst("Authorization") == null;
                    reply(ex, 200, "{\"items\":{}}");
                });
        server.createContext(
                "/api/game-items",
                ex -> {
                    int attempt = count.incrementAndGet();
                    assert "manual".equals(ex.getRequestHeaders().getFirst("X-RPM-Submission"));
                    assert ("Bearer " + "test-token".repeat(4))
                            .equals(ex.getRequestHeaders().getFirst("Authorization"));
                    var request =
                            JsonParser.parseString(
                                    new String(
                                            ex.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8));
                    assert request.getAsJsonObject()
                            .getAsJsonArray("items")
                            .get(0)
                            .getAsJsonObject()
                            .has("price");
                    posted.incrementAndGet();
                    if (code.get() == 503 && attempt == 1) reply(ex, 503, "{}");
                    else if (code.get() == 307) {
                        ex.getResponseHeaders().set("Location", "/untrusted");
                        reply(ex, 307, "{}");
                    } else if (code.get() == 401 || code.get() == 409) reply(ex, code.get(), "{}");
                    else if (code.get() == 429 && attempt == 5) {
                        ex.getResponseHeaders().set("Retry-After", "1");
                        reply(ex, 429, "{}");
                    } else
                        reply(
                                ex,
                                200,
                                "{\"ok\":true,\"processed\":1,\"queued\":1,\"logNotified\":true}");
                });
        server.start();
        var endpoint =
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/game-items");
        var config = ArchiveConfig.DEFAULT;
        try (var store = new ArchiveStore(Files.createTempDirectory("rpm-http"), config);
                var api = new ArchiveApi(store, endpoint, new CatalogStatus(), true);
                var untrusted = new ArchiveApi(store, endpoint, new CatalogStatus())) {
            until(() -> store.view().ready());
            String host = config.servers().get(0);
            store.offer(host, item(48, "Новый образец", 500L));
            until(() -> store.view().items().size() == 1);
            var selection =
                    new ArchiveApi.Submission("Проверка", store.view().items(), Map.of(host, 1));
            assert !untrusted.check();
            assert !untrusted.submit(selection, "test-token".repeat(4), () -> true);
            assert count.get() == 0;
            assert api.submit(selection, "test-token".repeat(4), () -> true);
            until(() -> store.view().history().size() == 1 && !api.progress().busy());
            assert count.get() == 2 && posted.get() == 2 && store.view().items().get(0).done();
            assert store.view().history().get(0).queued() == 1
                    && store.view().history().get(0).logNotified();
            code.set(401);
            store.offer(host, item(49, "Вторая модель", 0L));
            until(() -> store.view().items().size() == 2);
            assert api.submit(
                    new ArchiveApi.Submission(
                            "Проверка", List.of(store.view().items().get(1)), Map.of(host, 1)),
                    "test-token".repeat(4),
                    () -> true);
            until(() -> store.view().history().size() == 2 && !api.progress().busy());
            assert count.get() == 3
                    && api.diagnostics().code() == 401
                    && !store.view().items().get(1).done();
            code.set(409);
            assert api.submit(
                    new ArchiveApi.Submission(
                            "Проверка", List.of(store.view().items().get(1)), Map.of(host, 1)),
                    "test-token".repeat(4),
                    () -> true);
            until(() -> store.view().history().size() == 3 && !api.progress().busy());
            assert count.get() == 4
                    && api.diagnostics().code() == 409
                    && !store.view().items().get(1).done();
            code.set(429);
            assert api.submit(
                    new ArchiveApi.Submission(
                            "Проверка", List.of(store.view().items().get(1)), Map.of(host, 1)),
                    "test-token".repeat(4),
                    () -> true);
            until(() -> store.view().history().size() == 4 && !api.progress().busy());
            assert count.get() == 6 && store.view().items().get(1).done();
            code.set(307);
            store.offer(host, item(50, "Третья модель", 1L));
            until(() -> store.view().items().size() == 3);
            assert api.submit(
                    new ArchiveApi.Submission(
                            "Проверка", List.of(store.view().items().get(2)), Map.of(host, 1)),
                    "test-token".repeat(4),
                    () -> true);
            until(() -> store.view().history().size() == 5 && !api.progress().busy());
            assert count.get() == 7 && redirected.get() == 0;
            assert api.diagnostics().code() == 307 && !store.view().items().get(2).done();
        } finally {
            server.stop(0);
        }
    }

    private static void benchmark() throws Exception {
        var config = ArchiveConfig.DEFAULT;
        var game = Files.createTempDirectory("rpm-benchmark");
        var catalog = new CatalogStatus();
        var entries = new ArrayList<Finding>();
        for (int i = 0; i < 6000; i++) {
            String scope = "rpm" + i + ".example:25565";
            entries.add(Finding.first(scope, item(1, "Тестовая модель", null), 1, false));
        }
        try (var store = new ArchiveStore(game, config)) {
            until(() -> store.view().ready());
            long start = System.nanoTime();
            assert store.merge(entries);
            until(() -> store.view().items().size() == entries.size());
            long saved = System.nanoTime();
            long pending = store.view().items().stream().filter(catalog::sendable).count();
            assert pending == entries.size() && store.view().bytes() > 0;
            System.out.printf(
                    Locale.ROOT,
                    "6000 rows: merge+atomic save %.1f ms, status calculation %.1f ms, %d B%n",
                    (saved - start) / 1e6,
                    (System.nanoTime() - saved) / 1e6,
                    store.view().bytes());
        }
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int status, String payload)
            throws java.io.IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static ArchiveItem item(int cmd, String name, Long price) {
        return new ArchiveItem("paper", cmd, name, price, "", "");
    }

    static void until(BooleanSupplier yes) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!yes.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assert yes.getAsBoolean() : "Timed out";
    }
}
