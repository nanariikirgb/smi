package ru.rpmarchive.sync;

import java.util.Locale;

enum Rarity {
    COMMON("Common", 0xAAAAAA),
    UNCOMMON("Uncommon", 0x55AA55),
    RARE("Rare", 0x8EAAFF),
    EPIC("Epic", 0xC483F8),
    LEGENDARY("Legendary", 0xFFAA00),
    ULTRA("Ultra", 0xAA55FF),
    SECRET("Secret", 0xFF5555),
    LIMITED("Limited", 0x55FF55),
    EVENT("Event", 0xFF55FF),
    SEASON("Season", 0xFFFF55),
    PASS("RPMPass", 0x55FFFF),
    COLLAB("Collab", 0xFF5555),
    COLLECTION("Collection", 0x00AAAA);

    final String label;
    final int color;

    Rarity(String label, int color) {
        this.label = label;
        this.color = color;
    }

    static String canonical(String label) {
        if (label == null) return "";
        String lower = label.strip().toLowerCase(Locale.ROOT);
        if (lower.equals("premium")) return RARE.label;
        for (var rarity : values())
            if (rarity.label.equalsIgnoreCase(lower)) return rarity.label;
        return "";
    }

    /** Match legacy metadata as the website displays it. */
    static String inCatalog(String label) {
        return switch (label.strip().toLowerCase(Locale.ROOT)) {
            case "basic" -> COMMON.label;
            case "luxury" -> LEGENDARY.label;
            case "ultimate" -> ULTRA.label;
            default -> canonical(label);
        };
    }

    static int colorOf(String label, int fallback) {
        for (var rarity : values()) if (rarity.label.equals(label)) return rarity.color;
        return fallback;
    }
}
