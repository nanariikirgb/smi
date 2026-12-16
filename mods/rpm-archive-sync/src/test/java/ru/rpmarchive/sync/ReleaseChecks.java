package ru.rpmarchive.sync;

import com.google.gson.JsonParser;

import net.minecraft.nbt.*;

import java.nio.file.*;
import java.util.*;

final class ReleaseChecks {
    static void run() throws Exception {
        titles();
        prices();
        route();
        restart();
        System.out.println(
                "PASS 2.1 names, colors, rarity precedence, session restart, catalog persistence"
                        + " and RPMDelivery menus");
    }

    private static ItemReader.Reading read(String material, String json, String... lore) {
        NbtCompound d = new NbtCompound();
        d.putString("Name", json);
        NbtList lines = new NbtList();
        for (String text : lore) lines.add(NbtString.of(CacheFiles.JSON.toJson(text)));
        d.put("Lore", lines);
        return ItemReader.parse(material, 1, d, new NbtCompound());
    }

    private static void prices() throws Exception {
        String name = "\"§6Куртка\"";
        String standard = "❙ §bСТАНДАРТНАЯ цена: §f350.000$";
        String plain = "Цена: 900.000$";
        var a = read("paper", name, standard, plain);
        var b = read("paper", name, plain, standard);
        var market = read("paper", name, plain);
        var zero = read("paper", name, "Стандартная цена: 0$", plain);
        assert a.equals(b) && a.standardPrice() && a.item().price() == 350000L;
        assert market.item().price() == 900000L && !market.standardPrice();
        assert zero.item().price() == 0 && zero.standardPrice();
        assert read("paper", name, plain, "Стандартная цена: неизвестна").equals(market);
        assert read("paper", name, "Стандартная цена: 1000000000001$", plain).equals(market);
        assert read("paper", name, "Государственная цена: 45.000$").item().price() == 45000L;
        var wire = JsonParser.parseString(CacheFiles.JSON.toJson(a.item())).getAsJsonObject();
        assert wire.keySet()
                .equals(
                        Set.of(
                                "name",
                                "price",
                                "material",
                                "customModelData",
                                "collection",
                                "rarity"));
        String server = ArchiveConfig.DEFAULT.servers().get(0);
        var initial = Finding.first(server, market, 1, true);
        var conflicting = initial.observe(market.item().withPrice(42L), 2, 1);
        assert conflicting.conflict();
        var upgraded = conflicting.observe(a, 3, 1);
        assert upgraded.hasStandardPrice()
                && upgraded.item().equals(a.item())
                && !upgraded.conflict()
                && !upgraded.done();
        assert upgraded.original().equals(a.item());
        var again = upgraded.acknowledge(a.item()).observe(market, 4, 1);
        assert again.done() && !again.conflict() && again.item().equals(a.item());
        assert again.observe(zero, 5, 1).conflict();
        var manual = initial.resolve(market.item().withPrice(123L), true).observe(a, 2, 1);
        assert manual.item().price() == 123L && !manual.hasStandardPrice();
        assert manual.resolve(manual.original(), false).hasStandardPrice();
        assert upgraded.merge(initial).item().equals(a.item())
                && !initial.merge(upgraded).conflict();
        var legacy = JsonParser.parseString(CacheFiles.JSON.toJson(initial)).getAsJsonObject();
        legacy.remove("standardPrice");
        assert CacheFiles.JSON
                .fromJson(legacy, Finding.class)
                .observe(a, 3, 1)
                .item()
                .equals(a.item());
        var mixed =
                initial.observe(read("paper", "\"§6Пальто\"", "Цена: 32$"), 2, 1).observe(a, 3, 1);
        assert mixed.conflict() && mixed.alternatives().get(0).price() == null;
        var dir = Files.createTempDirectory("rpm-standard");
        try (var store = new ArchiveStore(dir, ArchiveConfig.DEFAULT)) {
            ArchiveChecks.until(() -> store.view().ready());
            store.offer(server, market);
            store.offer(server, a);
            ArchiveChecks.until(
                    () ->
                            store.view().items().size() == 1
                                    && store.view().items().get(0).count() == 2);
            assert store.view().items().get(0).hasStandardPrice();
            for (boolean csv : new boolean[] {true, false}) {
                var file = dir.resolve(csv ? "prices.csv" : "prices.json");
                ArchiveTransfer.export(file, List.of(upgraded), csv, store.endpointId());
                var result = ArchiveTransfer.inspect(file, List.of(initial), store.endpointId());
                assert result.conflicts() == 0 && result.items().get(0).equals(upgraded);
                if (csv) {
                    var old =
                            Files.readAllLines(file).stream()
                                    .map(s -> s.substring(0, s.lastIndexOf(',')))
                                    .toList();
                    Files.write(file, old);
                    assert !ArchiveTransfer.inspect(file, List.of(), store.endpointId())
                            .items()
                            .get(0)
                            .standardPrice();
                }
            }
        }
        Thread.sleep(300);
        try (var store = new ArchiveStore(dir, ArchiveConfig.DEFAULT)) {
            ArchiveChecks.until(() -> store.view().ready());
            store.offer(server, market);
            ArchiveChecks.until(() -> store.view().items().get(0).count() == 3);
            var row = store.view().items().get(0);
            assert row.item().equals(a.item()) && !row.conflict() && row.hasStandardPrice();
        }
        System.out.println(
                "PASS standard price priority, zero, malformed lines, legacy cache, imports, manual"
                    + " edits, persistence and API fields");
    }

    private static void titles() {
        var codes = "abce3d5f76";
        var names =
                List.of(
                        "green",
                        "aqua",
                        "red",
                        "yellow",
                        "dark_aqua",
                        "light_purple",
                        "dark_purple",
                        "white",
                        "gray",
                        "gold");
        var rarities =
                List.of(
                        "Limited",
                        "RPMPass",
                        "Collab",
                        "Season",
                        "Collection",
                        "Event",
                        "Epic",
                        "Uncommon",
                        "Common",
                        "Legendary");
        for (int i = 0; i < codes.length(); i++) {
            String c = "" + codes.charAt(i);
            for (String mat :
                    List.of(
                            "diamond_horse_armor",
                            "golden_horse_armor",
                            "golden_chestplate",
                            "golden_leggings")) {
                for (String title :
                        List.of(
                                "\"§" + c + "§lХуди\"",
                                "\"&" + c + "&oХуди\"",
                                "{\"text\":\"Ху\",\"extra\":[{\"text\":\"ди\",\"underlined\":true}],\"color\":\""
                                        + names.get(i)
                                        + "\"}")) {
                    var r = read(mat, title, "§6Цена: 0$", "§cОписание");
                    assert r.inferred()
                                    && r.item().name().equals("Худи")
                                    && r.item().rarity().equals(rarities.get(i))
                            : title;
                    assert r.item().price() == 0;
                }
            }
        }
        String mat = "golden_chestplate";
        for (String raw :
                List.of(
                        "\"§x§5§5§F§F§5§5Куртка\"",
                        "\"&#55FF55Куртка\"",
                        "\"§6Тёплая §3куртка\"",
                        "{\"text\":\"Куртка\",\"color\":\"#55FF55\"}",
                        "{\"text\":\"Куртка\",\"italic\":false}",
                        "[{\"text\":\"Часть\",\"color\":\"red\"},{\"text\":\"две\",\"color\":\"gold\"}]")) {
            var r = read(mat, raw, "§cЦена: 0$", "§dОписание");
            assert !r.item().name().isEmpty() && r.item().rarity().isEmpty() : raw;
        }
        assert read("paper", "\"§6Картина\"").item().rarity().isEmpty();
        assert read(mat, "\"§6Худи\"", "Коллекция: Collab").item().rarity().equals("Collab");
        assert read(mat, "\"§6Худи\"", "[Secret]").item().rarity().equals("Secret");
        assert read(mat, "\"§6Худи\"", "[Premium]").item().rarity().equals("Rare");
        assert read(mat, "\"§6Худи\"", "[Ultra]").item().rarity().equals("Ultra");
        var inline = read(mat, "\"§c[Collab] §6Худи\"");
        assert inline.item().rarity().equals("Collab") && inline.item().name().equals("Худи");
        for (String id :
                List.of(
                        "t448 · 448",
                        "t616 · 616",
                        "T1024",
                        "t448 · 448",
                        "item/golden_chestplate/t448")) {
            var r = read(mat, "\"§6" + id + "\"", "Гос. цена: 50$");
            assert r.item().name().isEmpty()
                    && r.item().price() == 50
                    && r.item().rarity().isEmpty();
            assert !CacheFiles.JSON.toJson(r.item()).contains(id);
            assert read(mat, "\"§6" + id + "\"", "Название: Куртка").item().name().equals("Куртка");
        }
        assert !read(mat, "\"§6t123\"").item().valid();
        assert read(mat, "", "Цена: 0$").item().name().isEmpty();
        assert read(mat, "") == null;
        var d = new NbtCompound();
        d.putString("Name", "\"§6t448\"");
        var tag = new NbtCompound();
        tag.putString("ItemName", "Настоящее название");
        assert ItemReader.parse(mat, 1, d, tag).item().name().equals("Настоящее название");
        var guessed = read(mat, "\"§6Худи\"").item();
        var fact = guessed.withRarity("Collab");
        Finding f =
                Finding.first("A", guessed, 1, false, true)
                        .observe(fact, 2, 1, false)
                        .observe(guessed, 3, 1, true);
        assert !f.inferred() && !f.conflict() && f.item().equals(fact);
        var fixed = f.resolve(fact.withRarity("Secret"), true).observe(guessed, 4, 1, true);
        assert fixed.item().rarity().equals("Secret");
        var legacy =
                CacheFiles.JSON.fromJson(
                        "{\"material\":\"paper\",\"customModelData\":1,\"name\":\"t448 ·"
                                + " 448\",\"price\":10}",
                        ArchiveItem.class);
        assert legacy.name().isEmpty() && legacy.valid();
        assert new ArchiveItem("paper", 1, "Книга", null, "", "")
                .fill(legacy)
                .name()
                .equals("Книга");
        assert ItemReader.safeName("T1000 Edition");
    }

    private static DeliveryRoute.Page page(String title, Object... cells) {
        var list =
                new ArrayList<>(
                        Collections.nCopies(
                                title.equals("RPMDelivery") ? 9 : 54, DeliveryRoute.Cell.EMPTY));
        for (int i = 0; i < cells.length; i += 3)
            list.set(
                    (int) cells[i],
                    new DeliveryRoute.Cell((int) cells[i + 1], (String) cells[i + 2], "test"));
        return new DeliveryRoute.Page(title, List.copyOf(list));
    }

    private static void route() {
        var r = new DeliveryRoute();
        var home = page("RPMDelivery", 3, 71, "✓ Оформить доставку");
        var list = page("Магазины", 0, 72, "Магазин A", 1, 72, "Магазин B", 53, 52, "Далее");
        var a =
                page(
                        "Магазин A",
                        0,
                        0,
                        "Товар",
                        45,
                        51,
                        "◁ Вернуться к магазинам",
                        53,
                        52,
                        "Далее");
        var b = page("Магазин B", 0, 0, "Товар", 45, 51, "Вернуться к магазинами");
        assert r.step(home) == 3 && r.step(list) == 0 && r.step(a) == 53 && r.reading;
        assert r.step(page("Магазин A", 0, 0, "Товар 2", 45, 51, "Назад")) == 45;
        assert r.step(a) == 45 && !r.reading;
        assert r.step(list) == 1 && r.step(b) == 45 && r.step(list) == 53;
        var last = page("Магазины", 0, 72, "Магазин C");
        assert r.step(last) == 0
                && r.step(page("Магазин C", 45, 51, "Вернуться к магазинам")) == 45;
        assert r.step(list) == 53
                && r.step(last) == -1
                && r.complete
                && r.shops == 3
                && r.pages == 4;
        assert new DeliveryRoute().step(page("RPMDelivery", 3, 69, "Подтвердить")) == -1;
        assert new DeliveryRoute().step(page("Магазины", 0, 70, "Магазин тест")) == -1;
        var unsafe = new DeliveryRoute();
        assert unsafe.step(list) == 0
                && unsafe.step(page("Магазин A", 45, 51, "Вернуться к магазинам", 53, 69, "Купить"))
                        == -1;
        var stuck = new DeliveryRoute();
        assert stuck.step(list) == 0 && stuck.step(a) == 53 && stuck.step(a) == -1;
    }

    private static void restart() throws Exception {
        var root = Files.createTempDirectory("rpm-session");
        var cfg = ArchiveConfig.DEFAULT;
        var item = new ArchiveItem("paper", 48, "Модель", 100L, "Rare", "");
        var cat = root.resolve("catalog.json");
        var status = new CatalogStatus(cat);
        status.update(
                JsonParser.parseString(
                                "{\"items\":{\"paper:48\":{\"name\":\"Модель\",\"price\":100,\"rarity\":\"Rare\"}}}")
                        .getAsJsonObject(),
                1);
        assert !new CatalogStatus(cat).sendable(Finding.first("A", item, 1, false));
        try (var store = new ArchiveStore(root, cfg)) {
            ArchiveChecks.until(() -> store.view().ready());
            store.offer(cfg.servers().get(0), item);
            ArchiveChecks.until(() -> store.view().items().size() == 1);
            assert store.acknowledge(Map.of(store.view().items().get(0).id(), item));
        }
        Thread.sleep(300);
        try (var store = new ArchiveStore(root, cfg)) {
            ArchiveChecks.until(() -> store.view().ready());
            store.offer(cfg.servers().get(0), item);
            store.offer(cfg.servers().get(1), new ArchiveItem("paper", 48, "", 100L, "", ""));
            ArchiveChecks.until(() -> store.view().items().size() == 2);
            assert store.view().items().stream().allMatch(Finding::done);
            store.offer(
                    cfg.servers().get(1), new ArchiveItem("paper", 48, "", 100L, "", "Old Style"));
            ArchiveChecks.until(() -> !store.view().items().get(1).done());
        }
    }
}
