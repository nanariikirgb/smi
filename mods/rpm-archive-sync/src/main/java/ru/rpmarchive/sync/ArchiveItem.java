package ru.rpmarchive.sync;

import java.util.List;
import java.util.Objects;

/** Exactly the fields expected by the game-items API. */
public record ArchiveItem(
        String material,
        int customModelData,
        String name,
        Long price,
        String rarity,
        String collection) {
    public ArchiveItem {
        if (name == null) name = "";
        if (rarity == null) rarity = "";
        if (collection == null) collection = "";
    }

    String key() {
        return material + ":" + customModelData;
    }

    boolean useful() {
        return !name.isEmpty() || price != null || !rarity.isEmpty() || !collection.isEmpty();
    }

    ArchiveItem normalized() {
        return new ArchiveItem(
                material,
                customModelData,
                name.strip(),
                price,
                Rarity.canonical(rarity),
                collection.strip());
    }

    boolean valid() {
        return material != null
                && CatalogModels.contains(material, customModelData)
                && useful()
                && (name.isEmpty() || ItemReader.safeName(name))
                && (price == null || price >= 0 && price <= 1_000_000_000_000L)
                && (rarity.isEmpty() || !Rarity.canonical(rarity).isEmpty())
                && ItemReader.safeCollection(collection);
    }

    List<String> conflicts(ArchiveItem other) {
        var fields = new java.util.ArrayList<String>(4);
        if (different(name, other.name)) fields.add("название");
        if (price != null && other.price != null && !Objects.equals(price, other.price))
            fields.add("цена");
        if (different(rarity, other.rarity)) fields.add("редкость");
        if (different(collection, other.collection)) fields.add("коллекция");
        return fields;
    }

    ArchiveItem fill(ArchiveItem other) {
        return new ArchiveItem(
                material,
                customModelData,
                name.isEmpty() ? other.name : name,
                price == null ? other.price : price,
                rarity.isEmpty() ? other.rarity : rarity,
                collection.isEmpty() ? other.collection : collection);
    }

    private static boolean different(String first, String second) {
        return !first.isEmpty() && !second.isEmpty() && !first.equalsIgnoreCase(second);
    }
}
