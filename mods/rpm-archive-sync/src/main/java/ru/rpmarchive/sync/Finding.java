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
        boolean edited) {
    static final String LEGACY = "Общий кэш 1.4.2";

    String id() {
        return server + "\n" + item.key();
    }

    boolean done() {
        return item.equals(processed);
    }

    boolean conflict() {
        return !alternatives.isEmpty();
    }

    static Finding first(String server, ArchiveItem item, long time, boolean sent) {
        return new Finding(server, item, item, sent ? item : null, time, time, 1, List.of(), false);
    }

    Finding observe(ArchiveItem newItem, long time, long seen) {
        var variants = new ArrayList<>(alternatives);
        ArchiveItem next = item.fill(newItem);
        if (!edited
                && !item.conflicts(newItem).isEmpty()
                && !variants.contains(newItem)
                && variants.size() < 32) variants.add(newItem);
        return new Finding(
                server,
                next,
                original.fill(newItem),
                processed,
                first,
                Math.max(last, time),
                count > Long.MAX_VALUE - seen ? Long.MAX_VALUE : count + seen,
                List.copyOf(variants),
                edited);
    }

    Finding merge(Finding from) {
        var merged = observe(from.item, from.last, 0);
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
                edited);
    }

    Finding resolve(ArchiveItem value, boolean manual) {
        return new Finding(
                server, value, original, processed, first, last, count, List.of(), manual);
    }

    Finding acknowledge(ArchiveItem value) {
        return new Finding(server, item, original, value, first, last, count, alternatives, edited);
    }
}
