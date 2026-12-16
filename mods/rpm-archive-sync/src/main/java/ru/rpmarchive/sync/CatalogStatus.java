package ru.rpmarchive.sync;

import com.google.gson.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class CatalogStatus {
    enum State {
        NEW("Новый предмет"),
        MISSING("Есть недостающие характеристики"),
        FILLED("Уже заполнен"),
        CONFLICT("Конфликт данных"),
        HIDDEN("Скрытый предмет"),
        CHECK("Требуется проверка"),
        PENDING("Ожидает отправки"),
        DONE("Обработан сервером");
        final String text;

        State(String text) {
            this.text = text;
        }
    }

    private record Fields(
            String name, boolean price, String rarity, String collection, boolean hidden) {
        static final Fields EMPTY = new Fields("", false, "", "", false);
    }

    private final Map<String, Fields> base = new HashMap<>();
    private volatile Map<String, JsonObject> publicItems = Map.of();
    private volatile long fetched;

    private final java.nio.file.Path cache;

    CatalogStatus() {
        this(null);
    }

    CatalogStatus(java.nio.file.Path cache) {
        this.cache = cache;
        JsonObject custom = resource("custom-items.json"), extra = resource("catalog-extra.json");
        for (var value : array(custom, "items")) {
            var row = value.getAsJsonObject();
            if (row.has("customModelData"))
                metadata(
                        string(row, "material").toLowerCase(Locale.ROOT)
                                + ":"
                                + row.get("customModelData").getAsInt(),
                        row,
                        "lore");
        }
        for (var value : array(extra, "vehicle-stats")) {
            var row = value.getAsJsonObject();
            metadata(
                    string(row, "item").replace("minecraft:", "") + ":" + row.get("cmd").getAsInt(),
                    row,
                    "description");
        }
        if (extra.has("rewards"))
            extra.getAsJsonObject("rewards")
                    .entrySet()
                    .forEach(
                            e -> {
                                if (e.getValue().isJsonArray()
                                        && e.getValue().getAsJsonArray().size() == 1)
                                    metadata(
                                            e.getKey(),
                                            e.getValue().getAsJsonArray().get(0).getAsJsonObject(),
                                            "lore");
                            });
        if (cache != null && java.nio.file.Files.isRegularFile(cache)) {
            try {
                // Restored metadata informs the queue immediately. Refresh on the next manual sync.
                update(CacheFiles.read(cache, JsonObject.class), 0);
            } catch (IOException | RuntimeException ignored) {
                publicItems = Map.of();
            }
        }
    }

    private void metadata(String key, JsonObject row, String loreKey) {
        Fields old = base.getOrDefault(key, Fields.EMPTY);
        String name = old.name.isEmpty() ? plain(string(row, "name")) : old.name;
        if (ItemText.technical(name)) name = "";
        String rarity = old.rarity.isEmpty() ? Rarity.inCatalog(string(row, "rarity")) : old.rarity;
        String collection = old.collection;
        boolean price = old.price || populated(row, "price");
        var lines = array(row, loreKey);
        if (populated(row, loreKey) && row.get(loreKey).isJsonPrimitive())
            for (String line : row.get(loreKey).getAsString().split("\n")) lines.add(line);
        for (var element : lines) {
            String line = plain(element.getAsString());
            if (line.matches(
                    "(?iu)^(?:(?:стандартная|государственная|гос\\.?)\\s+)?цена\\s*:.*[0-9].*"))
                price = true;
            if (rarity.isEmpty() && line.startsWith("[") && line.endsWith("]"))
                rarity = Rarity.inCatalog(line.substring(1, line.length() - 1));
            if (collection.isEmpty()) collection = ItemReader.collectionLabel(line);
        }
        if (collection.isEmpty())
            collection =
                    switch (string(row, "id").replaceFirst("\\d+$", "").toLowerCase(Locale.ROOT)) {
                        case "japan" -> "Японская коллекция";
                        case "cyber" -> "Киберпанк";
                        case "xmas" -> "Новый год";
                        case "ahal", "bhal", "chal", "nhal" -> "Хэллоуин";
                        case "valet" -> "День святого Валентина";
                        case "vesna" -> "Весенняя коллекция";
                        case "alter" -> "Alter";
                        case "bomj" -> "Old Style";
                        default -> "";
                    };
        base.put(key, new Fields(name, price, rarity, collection, false));
    }

    String baseName(String key) {
        String name = base.getOrDefault(key, Fields.EMPTY).name;
        return ItemReader.safeName(name) ? name : "";
    }

    String knownRarity(String key) {
        var remote = publicItems.get(key);
        String rarity = remote == null ? "" : Rarity.inCatalog(string(remote, "rarity"));
        return rarity.isEmpty() ? base.getOrDefault(key, Fields.EMPTY).rarity : rarity;
    }

    void update(JsonObject document, long at) {
        var items = document.getAsJsonObject("items");
        if (items == null) throw new IllegalArgumentException("items");
        var copy = new HashMap<String, JsonObject>();
        items.entrySet()
                .forEach(
                        e -> {
                            if (e.getValue().isJsonObject())
                                copy.put(e.getKey(), e.getValue().getAsJsonObject());
                        });
        publicItems = Map.copyOf(copy);
        fetched = at;
        if (at > 0 && cache != null) {
            JsonObject root = new JsonObject(), rows = new JsonObject();
            root.add("items", rows);
            publicItems.forEach(
                    (key, value) -> {
                        if (!key.matches("[a-z_]{1,64}:[0-9]{1,9}")) return;
                        JsonObject out = new JsonObject();
                        for (String field :
                                List.of("name", "rarity", "collection", "hidden", "price")) {
                            if (value.has(field)
                                    && (value.get(field).isJsonNull()
                                            || value.get(field).isJsonPrimitive()))
                                out.add(field, value.get(field));
                        }
                        if (!out.keySet().isEmpty()) rows.add(key, out);
                    });
            try {
                CacheFiles.write(cache, root);
            } catch (IOException ignored) {
            }
        }
    }

    long fetched() {
        return fetched;
    }

    private Fields fields(ArchiveItem item) {
        Fields original = base.getOrDefault(item.key(), Fields.EMPTY);
        JsonObject remote = publicItems.get(item.key());
        return remote == null
                ? original
                : new Fields(
                        remote.has("name") && !ItemText.technical(string(remote, "name"))
                                ? plain(string(remote, "name"))
                                : original.name,
                        remote.has("price") ? populated(remote, "price") : original.price,
                        remote.has("rarity")
                                ? Rarity.inCatalog(string(remote, "rarity"))
                                : original.rarity,
                        string(remote, "collection").isBlank()
                                ? original.collection
                                : string(remote, "collection"),
                        "true".equals(string(remote, "hidden")));
    }

    State state(Finding row) {
        if (row.conflict()) return State.CONFLICT;
        if (row.done()) return State.DONE;
        ArchiveItem item = row.item();
        Fields known = fields(item);
        if (known.hidden) return State.HIDDEN;
        if (known.name.isEmpty()) {
            if (item.name().isEmpty() || fetched == 0) return State.CHECK;
            return State.NEW;
        }
        if (item.price() != null && !known.price
                || !item.rarity().isEmpty() && known.rarity.isEmpty()
                || !item.collection().isEmpty() && known.collection.isEmpty()) return State.MISSING;
        // A positive known field is useful even when the public endpoint is unavailable.
        return State.FILLED;
    }

    boolean sendable(Finding row) {
        if (!row.item().valid()) return false;
        var state = state(row);
        return state == State.NEW || state == State.MISSING || state == State.CHECK;
    }

    Set<String> collections() {
        var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        base.values()
                .forEach(
                        f -> {
                            if (!f.collection.isEmpty()) names.add(f.collection);
                        });
        publicItems
                .values()
                .forEach(
                        f -> {
                            if (!string(f, "collection").isBlank())
                                names.add(string(f, "collection"));
                        });
        return names;
    }

    private static JsonObject resource(String name) {
        try (var in = CatalogStatus.class.getResourceAsStream("/rpm-catalog/" + name)) {
            return in == null
                    ? new JsonObject()
                    : JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8))
                            .getAsJsonObject();
        } catch (IOException | RuntimeException ex) {
            return new JsonObject();
        }
    }

    static boolean populated(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull();
    }

    static String string(JsonObject object, String key) {
        return populated(object, key) && object.get(key).isJsonPrimitive()
                ? object.get(key).getAsString()
                : "";
    }

    private static JsonArray array(JsonObject object, String key) {
        return populated(object, key) && object.get(key).isJsonArray()
                ? object.getAsJsonArray(key)
                : new JsonArray();
    }

    private static String plain(String raw) {
        return raw.replaceAll("(?i)[§&][0-9a-fk-orx]", "").replaceFirst("^\\s*❙\\s*", "").strip();
    }
}
