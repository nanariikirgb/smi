package ru.rpmarchive.sync;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.*;
import net.minecraft.registry.Registries;

import java.util.Set;
import java.util.regex.*;

final class ItemReader {
    private static final Pattern PRICE =
            Pattern.compile(
                    "(?iuU)^(?:(?:(стандартная)|государственная|гос\\.?)\\s+)?цена\\s*:\\s*([0-9]{1,13}|[0-9]{1,3}(?:["
                        + " .,_\\u00a0\\u202f][0-9]{3}){1,4})\\s*\\$?$");
    private static final Pattern COLLECTION =
            Pattern.compile("(?iu)^коллекция(?:\\s*[:—-]\\s*|\\s+)[«\"“]?([^«»\"“”]+?)[»\"”]?$");
    private static final Pattern COLLECTION_LABEL =
            Pattern.compile("[\\p{L}\\p{M}\\p{N} ☠&'’_-]{1,64}");

    static String collectionLabel(String line) {
        Matcher match = COLLECTION.matcher(line);
        if (!match.matches()) return "";
        String label = match.group(1).strip();
        return !label.isEmpty()
                        && COLLECTION_LABEL.matcher(label).matches()
                        && !PRIVATE.matcher(label).find()
                ? label
                : "";
    }

    private static final Pattern PRIVATE =
            Pattern.compile(
                    "(?iu)[\\p{C}§@]|https?://|www\\.|discord\\.gg|t\\.me/|[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|\\d{7,}|(?:владелец|владелица|игрок|ник|owner|player)\\s*[:=]");
    private static final Set<String> WEARABLE =
            Set.of(
                    "golden_chestplate",
                    "golden_leggings",
                    "golden_horse_armor",
                    "diamond_horse_armor");
    private static final Pattern TAG_NAME =
            Pattern.compile(
                    "(?iu)^(?:название(?: предмета)?|наименование|item name)\\s*[:—-]\\s*(.+)$");
    private static final Pattern TAG_RARITY =
            Pattern.compile("(?iu)^(?:редкость|rarity)\\s*[:—-]\\s*(.+)$");

    private static String literal(String json, boolean styled) {
        return ItemText.parse(json).text(styled);
    }

    record Reading(ArchiveItem item, boolean inferred, boolean standardPrice) {}

    static boolean safeName(String name) {
        return name != null
                && name.length() >= 2
                && name.length() <= 100
                && name.equals(name.strip())
                && !ItemText.technical(name)
                && !PRIVATE.matcher(name).find();
    }

    static boolean safeCollection(String value) {
        return value != null
                && (value.isEmpty()
                        || (value.equals(value.strip())
                                && COLLECTION_LABEL.matcher(value).matches()
                                && !PRIVATE.matcher(value).find()));
    }

    static ArchiveItem read(ItemStack stack) {
        Reading reading = inspect(stack);
        return reading == null ? null : reading.item();
    }

    static Reading inspect(ItemStack stack) {
        NbtCompound tag = stack.getNbt();
        if (stack.getItem() instanceof net.minecraft.item.BlockItem
                || stack.isEmpty()
                || tag == null
                || !tag.contains("CustomModelData", NbtElement.NUMBER_TYPE)) return null;
        var id = Registries.ITEM.getId(stack.getItem());
        int cmd = tag.getInt("CustomModelData");
        if (tag.getDouble("CustomModelData") != cmd
                || !id.getNamespace().equals("minecraft")
                || !CatalogModels.contains(id.getPath(), cmd)) return null;
        return parse(id.getPath(), cmd, tag.getCompound("display"), tag);
    }

    static ArchiveItem parseDisplay(String material, int cmd, NbtCompound display) {
        var reading = parse(material, cmd, display, new NbtCompound());
        return reading == null ? null : reading.item();
    }

    private static String field(NbtCompound obj, String key) {
        String raw = obj.getString(key).strip();
        if (raw.length() > 2048) return "";
        return raw.startsWith("{") || raw.startsWith("\"")
                ? literal(raw, false)
                : ItemText.strip(raw);
    }

    static Reading parse(String material, int cmd, NbtCompound display, NbtCompound tag) {
        var main = ItemText.parse(display.getString("Name"));
        var title = main.title(true);
        String name = title.name();
        Long price = null;
        boolean standardPrice = false;
        String rarity = title.badge(), collection = "";
        boolean legacyLabel = false;
        for (var source : new NbtCompound[] {display, tag}) {
            if (name.isEmpty()) {
                for (String key : new String[] {"ItemName", "CustomName", "item_name"}) {
                    String candidate = field(source, key);
                    if (safeName(candidate)) {
                        name = candidate;
                        break;
                    }
                }
            }
            String explicit = field(source, "Rarity");
            if (!Rarity.canonical(explicit).isEmpty()) rarity = Rarity.canonical(explicit);
            String label = field(source, "Collection");
            if (collection.isEmpty() && safeCollection(label)) collection = label;
        }
        NbtList lore = display.getList("Lore", NbtElement.STRING_TYPE);
        for (int i = 0; i < Math.min(lore.size(), 64); i++) {
            String line = literal(lore.getString(i), false);
            if (line.startsWith("❙")) line = line.substring(1).strip();
            if (collection.isEmpty()) collection = collectionLabel(line);
            if (name.isEmpty()) {
                var named = TAG_NAME.matcher(line);
                if (named.matches() && safeName(named.group(1))) name = named.group(1);
            }
            Matcher match = PRICE.matcher(line);
            if (match.matches()) {
                boolean standard = match.group(1) != null;
                long n = Long.parseLong(match.group(2).replaceAll("[^0-9]", ""));
                if (n <= 1000000000000L && (!standardPrice || standard)) {
                    price = n;
                    standardPrice = standard;
                }
            }
            var tagged = TAG_RARITY.matcher(line);
            boolean label = tagged.matches();
            if (label) line = tagged.group(1);
            if (line.startsWith("[") && line.endsWith("]") && line.length() > 2) {
                line = line.substring(1, line.length() - 1);
                label = true;
            }
            if (label) {
                String value = Rarity.canonical(line);
                if (!value.isEmpty()) rarity = value;
                else if (!Rarity.inCatalog(line).isEmpty()) legacyLabel = true;
            }
        }
        if (rarity.isEmpty()) rarity = Rarity.canonical(collection);
        var catalog = ArchiveSyncClient.catalog();
        if (catalog != null) {
            String key = material + ":" + cmd;
            if (name.isEmpty()) name = catalog.baseName(key);
            if (rarity.isEmpty()) rarity = catalog.knownRarity(key);
        }
        boolean inferred =
                !legacyLabel
                        && rarity.isEmpty()
                        && WEARABLE.contains(material)
                        && !title.inferred().isEmpty();
        if (inferred) rarity = title.inferred();
        var item = new ArchiveItem(material, cmd, name, price, rarity, collection);
        return item.useful() || ItemText.technical(main.text(false))
                ? new Reading(item, inferred, standardPrice)
                : null;
    }
}
