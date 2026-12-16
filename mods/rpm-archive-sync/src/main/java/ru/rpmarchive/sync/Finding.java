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
        boolean inferred) {
    Finding {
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

    boolean conflict() {
        return !alternatives.isEmpty();
    }

    static Finding first(String server, ArchiveItem item, long time, boolean sent) {
        return first(server, item, time, sent, false);
    }

    static Finding first(
            String server, ArchiveItem item, long time, boolean sent, boolean inferred) {
        return new Finding(
                server, item, item, sent ? item : null, time, time, 1, List.of(), false, inferred);
    }

    Finding observe(ArchiveItem newItem, long time, long seen) {
        return observe(newItem, time, seen, false);
    }

    Finding observe(ArchiveItem newItem, long time, long seen, boolean byColor) {
        var variants = new ArrayList<>(alternatives);
        boolean upgrade = inferred && !byColor && !newItem.rarity().isEmpty() && !edited;
        if (byColor && !item.rarity().isEmpty()) newItem = newItem.withRarity("");
        ArchiveItem current = upgrade ? item.withRarity("") : item;
        boolean guess = upgrade ? false : item.rarity().isEmpty() ? byColor : inferred;
        ArchiveItem next = current.fill(newItem);
        if (!edited
                && !current.conflicts(newItem).isEmpty()
                && !variants.contains(newItem)
                && variants.size() < 32) variants.add(newItem);
        return new Finding(
                server,
                next,
                (upgrade ? original.withRarity("") : original).fill(newItem),
                processed,
                first,
                Math.max(last, time),
                count > Long.MAX_VALUE - seen ? Long.MAX_VALUE : count + seen,
                List.copyOf(variants),
                edited,
                guess);
    }

    Finding merge(Finding from) {
        var merged = observe(from.item, from.last, 0, from.inferred);
        for (var variant : from.alternatives) merged = merged.observe(variant, from.last, 0);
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
                merged.inferred);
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
                !manual && inferred);
    }

    Finding acknowledge(ArchiveItem value) {
        return new Finding(
                server, item, original, value, first, last, count, alternatives, edited, inferred);
    }
}
