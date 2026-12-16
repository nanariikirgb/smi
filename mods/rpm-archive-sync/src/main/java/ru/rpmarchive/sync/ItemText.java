package ru.rpmarchive.sync;

import com.google.gson.*;

import java.util.*;
import java.util.regex.*;

/** Literal components only. Never resolve selectors, translations, events or arbitrary NBT. */
final class ItemText {
    private static final Set<String> KEYS =
            Set.of(
                    "text",
                    "extra",
                    "color",
                    "bold",
                    "italic",
                    "underlined",
                    "strikethrough",
                    "obfuscated",
                    "font");
    private static final String[] COLORS = {
        "black",
        "dark_blue",
        "dark_green",
        "dark_aqua",
        "dark_red",
        "dark_purple",
        "gold",
        "gray",
        "dark_gray",
        "blue",
        "green",
        "aqua",
        "red",
        "light_purple",
        "yellow",
        "white"
    };
    private static final Pattern FORMAT =
            Pattern.compile("(?i)[§&](?:x(?:[§&][0-9a-f]){6}|#[0-9a-f]{6}|[0-9a-fk-or])");
    private static final Pattern TECH =
            Pattern.compile(
                    "(?iuU)^(?:(?:minecraft:)?(?:item/)?[a-z_]+/)?t[0-9]+(?:\\s*[·•|:/#–—-]\\s*#?[0-9]+)?$");
    private final StringBuilder value = new StringBuilder();
    private final StringBuilder colors = new StringBuilder();
    private boolean styled;
    private int parts;
    private static final char RGB = '?', NONE = ' ';

    record Title(String name, String badge, String inferred) {}

    private static final Pattern BADGE =
            Pattern.compile("(?iu)^\\[([^\\]]{1,20})\\]\\s*|\\s*\\[([^\\]]{1,20})\\]$");

    static String strip(String text) {
        return FORMAT.matcher(text).replaceAll("").strip();
    }

    static boolean technical(String name) {
        if (name == null || name.isEmpty()) return false;
        String text = strip(name);
        if (text.startsWith("❙")) text = text.substring(1).strip();
        return TECH.matcher(text).matches();
    }

    static ItemText parse(String json) {
        var out = new ItemText();
        if (json.isBlank() || json.length() > 2048) return out;
        try {
            out.append(JsonParser.parseString(json), NONE, 0);
            return out;
        } catch (RuntimeException ignored) {
            return new ItemText();
        }
    }

    String text(boolean requireStyle) {
        return requireStyle && !styled ? "" : value.toString().strip();
    }

    Title title(boolean requireStyle) {
        String full = value.toString(), badge = "";
        int start = 0, end = full.length();
        for (int i = 0; i < 2; i++) {
            String part = full.substring(start, end).strip();
            if (part.isEmpty()) break;
            start = full.indexOf(part, start);
            end = start + part.length();
            var m = BADGE.matcher(part);
            if (!m.find()) break;
            String label = m.group(1) == null ? m.group(2) : m.group(1);
            String known = Rarity.canonical(label);
            if (known.isEmpty()) {
                if (Rarity.inCatalog(label).isEmpty()) break;
                return new Title(
                        requireStyle && !styled || !ItemReader.safeName(part) ? "" : part, "", "");
            }
            if (badge.isEmpty()) badge = known;
            if (m.start() == 0) start += m.end();
            else end = start + m.start();
        }
        String name = full.substring(start, end).strip();
        if ((requireStyle && !styled) || !ItemReader.safeName(name))
            return new Title("", badge, "");
        char color = 0;
        for (int i = start; i < end; i++) {
            if (!Character.isLetterOrDigit(full.charAt(i))) continue;
            char c = colors.charAt(i);
            if (c == RGB || c == NONE || color != 0 && color != c)
                return new Title(name, badge, "");
            color = c;
        }
        return new Title(
                name,
                badge,
                switch (color) {
                    case 'a' -> "Limited";
                    case 'b' -> "RPMPass";
                    case 'c' -> "Collab";
                    case 'e' -> "Season";
                    case '3' -> "Collection";
                    case 'd' -> "Event";
                    case '5' -> "Epic";
                    case 'f' -> "Uncommon";
                    case '7' -> "Common";
                    case '6' -> "Legendary";
                    default -> "";
                });
    }

    private static char named(String name) {
        for (int i = 0; i < COLORS.length; i++)
            if (COLORS[i].equalsIgnoreCase(name)) return Character.forDigit(i, 16);
        return RGB;
    }

    private char append(JsonElement part, char inherited, int depth) {
        if (depth > 12 || ++parts > 160 || value.length() > 256)
            throw new IllegalArgumentException();
        char color = inherited;
        if (part.isJsonArray()) {
            boolean first = true;
            for (var child : part.getAsJsonArray()) {
                char own = append(child, color, depth + 1);
                if (first) color = own;
                first = false;
            }
        } else if (part.isJsonPrimitive() && part.getAsJsonPrimitive().isString()) {
            String s = part.getAsString();
            int pos = 0;
            var matcher = FORMAT.matcher(s);
            while (matcher.find()) {
                segment(s, pos, matcher.start(), color);
                styled = true;
                char code = Character.toLowerCase(matcher.group().charAt(1));
                if (code == 'x' || code == '#') color = RGB;
                else if (code == 'r') color = NONE;
                else if (Character.digit(code, 16) >= 0) color = code;
                pos = matcher.end();
            }
            segment(s, pos, s.length(), color);
            return inherited;
        } else {
            JsonObject obj = part.getAsJsonObject();
            if (!KEYS.containsAll(obj.keySet())) throw new IllegalArgumentException();
            styled |=
                    obj.has("color")
                            || obj.has("font")
                            || obj.has("bold") && obj.get("bold").getAsBoolean()
                            || obj.has("italic") && !obj.get("italic").getAsBoolean();
            if (obj.has("color")) color = named(obj.get("color").getAsString());
            if (obj.has("text")) append(obj.get("text"), color, depth + 1);
            if (obj.has("extra"))
                for (var child : obj.getAsJsonArray("extra")) append(child, color, depth + 1);
        }
        return color;
    }

    private void segment(String s, int from, int to, char color) {
        value.append(s, from, to);
        for (int i = from; i < to; i++) colors.append(color);
    }
}
