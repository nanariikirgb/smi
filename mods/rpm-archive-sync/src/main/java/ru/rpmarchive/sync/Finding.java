package ru.rpmarchive.sync;

import java.util.ArrayList;
import java.util.List;

record Finding(
        String server,
        ArchiveItem item,
        ArchiveItem original,
        ArchiveItem processed,
        long first,
        long last,
        long count,
        List<ArchiveItem> alternatives,
        boolean edited,
        boolean inferred,
        boolean standardPrice) {
    Finding {
        if (original == null || original.price() == null) standardPrice = false;
        if (alternatives != null && item != null && !alternatives.isEmpty()) {
            alternatives =
                    alternatives.stream()
                            .filter(a -> !item.conflicts(a).isEmpty())
                            .distinct()
                            .toList();
        }
    }

    static final String LEGACY = "Общий кэш 1.4.2";

    String id() {
        return server + "\n" + item.key();
    }

    boolean done() {
        return processed != null && processed.covers(item);
    }

    boolean hasStandardPrice() {
        return standardPrice && java.util.Objects.equals(item.price(), original.price());
    }

    boolean conflict() {
        return !alternatives.isEmpty();
    }

    static Finding first(String server, ArchiveItem item, long time, boolean sent) {
        return first(server, item, time, sent, false);
    }

    static Finding first(
            String server, ArchiveItem item, long time, boolean sent, boolean inferred) {
        return first(server, new ItemReader.Reading(item, inferred, false), time, sent);
    }

    static Finding first(String server, ItemReader.Reading reading, long time, boolean sent) {
        ArchiveItem item = reading.item();
        return new Finding(
                server,
                item,
                item,
                sent ? item : null,
                time,
                time,
                1,
                List.of(),
                false,
                reading.inferred(),
                reading.standardPrice());
    }

    Finding observe(ArchiveItem newItem, long time, long seen) {
        return observe(newItem, time, seen, false);
    }

    Finding observe(ArchiveItem newItem, long time, long seen, boolean byColor) {
        return observe(new ItemReader.Reading(newItem, byColor, false), time, seen);
    }

    Finding observe(ItemReader.Reading reading, long time, long seen) {
        ArchiveItem newItem = reading.item();
        boolean byColor = reading.inferred();
        var variants = new ArrayList<>(alternatives);
        boolean promote = reading.standardPrice() && !standardPrice && newItem.price() != null;
        ArchiveItem source = original;
        ArchiveItem current = item;
        // Replace only the weaker price. The constructor drops resolved price-only conflicts.
        if (promote) {
            source = source.withPrice(newItem.price());
            if (!edited) current = current.withPrice(newItem.price());
            variants.replaceAll(v -> v.withPrice(null));
        } else if (standardPrice && !reading.standardPrice() && newItem.price() != null) {
            newItem = newItem.withPrice(null);
        }
        boolean upgrade = inferred && !byColor && !newItem.rarity().isEmpty() && !edited;
        if (byColor && !item.rarity().isEmpty()) newItem = newItem.withRarity("");
        if (upgrade) current = current.withRarity("");
        boolean guess = upgrade ? false : item.rarity().isEmpty() ? byColor : inferred;
        ArchiveItem next = current.fill(newItem);
        if (!edited
                && !current.conflicts(newItem).isEmpty()
                && !variants.contains(newItem)
                && variants.size() < 32) variants.add(newItem);
        return new Finding(
                server,
                next,
                (upgrade ? source.withRarity("") : source).fill(newItem),
                processed,
                first,
                Math.max(last, time),
                count > Long.MAX_VALUE - seen ? Long.MAX_VALUE : count + seen,
                List.copyOf(variants),
                edited,
                guess,
                standardPrice || promote);
    }

    Finding merge(Finding from) {
        var merged =
                observe(
                        new ItemReader.Reading(from.item, from.inferred, from.hasStandardPrice()),
                        from.last,
                        0);
        for (var variant : from.alternatives)
            merged =
                    merged.observe(
                            new ItemReader.Reading(
                                    variant,
                                    false,
                                    from.hasStandardPrice() && variant.price() != null),
                            from.last,
                            0);
        long earliest =
                first == 0 || from.first == 0
                        ? Math.max(first, from.first)
                        : Math.min(first, from.first);
        ArchiveItem receipt =
                processed == null && merged.item.equals(from.processed)
                        ? from.processed
                        : processed;
        return new Finding(
                server,
                merged.item,
                merged.original,
                receipt,
                earliest,
                merged.last,
                Math.max(count, from.count),
                merged.alternatives,
                edited,
                merged.inferred,
                merged.standardPrice);
    }

    Finding resolve(ArchiveItem value, boolean manual) {
        return new Finding(
                server,
                value,
                original,
                processed,
                first,
                last,
                count,
                List.of(),
                manual,
                !manual && inferred,
                standardPrice);
    }

    Finding acknowledge(ArchiveItem value) {
        return new Finding(
                server,
                item,
                original,
                value,
                first,
                last,
                count,
                alternatives,
                edited,
                inferred,
                standardPrice);
    }
}
