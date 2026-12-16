package ru.rpmarchive.sync;

import com.google.gson.JsonParser;

import java.io.*;
import java.nio.file.*;
import java.util.*;

final class ArchiveTransfer {
    private static final List<String> HEADER =
            List.of(
                    "server",
                    "material",
                    "customModelData",
                    "name",
                    "price",
                    "rarity",
                    "collection",
                    "first",
                    "last",
                    "count",
                    "processed",
                    "original",
                    "alternatives",
                    "edited",
                    "catalog",
                    "inferred",
                    "standardPrice");

    record Document(int version, String catalog, List<Finding> items) {}

    record Preview(List<Finding> items, int added, int existing, int conflicts) {}

    static void export(Path path, List<Finding> items, boolean csv, String catalog)
            throws IOException {
        if (!csv) {
            CacheFiles.write(path, new Document(1, catalog, items));
            return;
        }
        CacheFiles.atomic(
                path,
                file -> {
                    try (var out = Files.newBufferedWriter(file)) {
                        writeRow(out, HEADER);
                        for (var row : items) {
                            var item = row.item();
                            writeRow(
                                    out,
                                    List.of(
                                            row.server(),
                                            item.material(),
                                            String.valueOf(item.customModelData()),
                                            item.name(),
                                            item.price() == null ? "" : item.price().toString(),
                                            item.rarity(),
                                            item.collection(),
                                            Long.toString(row.first()),
                                            Long.toString(row.last()),
                                            Long.toString(row.count()),
                                            CacheFiles.JSON.toJson(row.processed()),
                                            CacheFiles.JSON.toJson(row.original()),
                                            CacheFiles.JSON.toJson(row.alternatives()),
                                            Boolean.toString(row.edited()),
                                            catalog,
                                            Boolean.toString(row.inferred()),
                                            Boolean.toString(row.standardPrice())));
                        }
                    }
                });
    }

    static void history(Path path, List<ArchiveStore.Report> reports) throws IOException {
        CacheFiles.write(path, reports);
    }

    private static void writeRow(Writer out, List<String> fields) throws IOException {
        boolean first = true;
        for (String value : fields) {
            if (!first) out.write(',');
            first = false;
            // Also escape a leading apostrophe so reading our CSV is reversible.
            if (!value.isEmpty() && "'=+-@\t\r".indexOf(value.charAt(0)) >= 0) value = "'" + value;
            out.write("\"" + value.replace("\"", "\"\"") + "\"");
        }
        out.write('\n');
    }

    static Preview inspect(Path file, List<Finding> existing, String catalog) throws IOException {
        List<Finding> rows;
        try {
            if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                rows = readCsv(file, catalog);
            else {
                var document = CacheFiles.read(file, Document.class);
                if (document.version != 1) throw new IOException("Неподдерживаемый формат JSON");
                rows = document.items;
                if (rows != null && !catalog.equals(document.catalog))
                    rows =
                            rows.stream()
                                    .map(row -> row == null ? null : row.acknowledge(null))
                                    .toList();
            }
            if (rows == null || rows.size() > ArchiveStore.LIMIT)
                throw new IOException("Слишком много записей");
            var known = new HashMap<String, Finding>();
            existing.forEach(row -> known.put(row.id(), row));
            var canonical = new LinkedHashMap<String, Finding>();
            int added = 0, already = 0, conflicts = 0;
            for (var row : rows) {
                validate(row);
                var prior = canonical.putIfAbsent(row.id(), row);
                if (prior != null) {
                    canonical.put(row.id(), merge(prior, row));
                    continue;
                }
            }
            for (var row : canonical.values()) {
                var old = known.get(row.id());
                if (old == null) added++;
                else already++;
                if ((old == null ? row : old.merge(row)).conflict()) conflicts++;
            }
            if ((long) existing.size() + added > ArchiveStore.LIMIT)
                throw new IOException("Кэш не вместит все записи");
            return new Preview(List.copyOf(canonical.values()), added, already, conflicts);
        } catch (RuntimeException e) {
            throw new IOException("Некорректный формат экспорта");
        }
    }

    private static Finding merge(Finding prior, Finding row) {
        var merged = prior.merge(row);
        return merged;
    }

    private static void validate(Finding row) throws IOException {
        if (row == null
                || row.server() == null
                || !(row.server().equals(Finding.LEGACY)
                        || row.server().equals(ArchiveConfig.normalizeServer(row.server())))
                || row.count() < 1
                || row.first() < 0
                || row.last() < row.first()
                || row.item() == null
                || !row.item().storable()
                || row.original() == null
                || row.alternatives() == null
                || row.alternatives().size() > 32
                || !sameModel(row.item(), row.original())
                || (row.processed() != null && !sameModel(row.item(), row.processed()))
                || row.alternatives().stream()
                        .anyMatch(candidate -> !sameModel(row.item(), candidate)))
            throw new IOException("Экспорт содержит недопустимую запись");
    }

    private static boolean sameModel(ArchiveItem item, ArchiveItem other) {
        return other != null && other.storable() && item.key().equals(other.key());
    }

    private static List<Finding> readCsv(Path path, String catalog) throws IOException {
        var rows = new ArrayList<Finding>();
        if (Files.size(path) > 96L * 1024 * 1024)
            throw new IOException("Размер файла превышает лимит");
        try (var reader = Files.newBufferedReader(path)) {
            var header = parse(reader.readLine());
            if (header.size() < 15
                    || header.size() > HEADER.size()
                    || !HEADER.subList(0, header.size()).equals(header))
                throw new IOException("Неизвестный заголовок CSV");
            for (String line; (line = reader.readLine()) != null; ) {
                var f = parse(line);
                if (f.size() != header.size() || rows.size() >= ArchiveStore.LIMIT)
                    throw new IOException("Некорректная строка CSV");
                var item =
                        new ArchiveItem(
                                f.get(1),
                                Integer.parseInt(f.get(2)),
                                f.get(3),
                                f.get(4).isEmpty() ? null : Long.parseLong(f.get(4)),
                                f.get(5),
                                f.get(6));
                var variants = new ArrayList<ArchiveItem>();
                for (var json : JsonParser.parseString(f.get(12)).getAsJsonArray())
                    variants.add(CacheFiles.JSON.fromJson(json, ArchiveItem.class));
                rows.add(
                        new Finding(
                                f.get(0),
                                item,
                                CacheFiles.JSON.fromJson(f.get(11), ArchiveItem.class),
                                (catalog.equals(f.get(14))
                                        ? CacheFiles.JSON.fromJson(f.get(10), ArchiveItem.class)
                                        : null),
                                Long.parseLong(f.get(7)),
                                Long.parseLong(f.get(8)),
                                Long.parseLong(f.get(9)),
                                List.copyOf(variants),
                                Boolean.parseBoolean(f.get(13)),
                                f.size() > 15 && Boolean.parseBoolean(f.get(15)),
                                f.size() > 16 && Boolean.parseBoolean(f.get(16))));
            }
        }
        return rows;
    }

    private static List<String> parse(String line) throws IOException {
        if (line == null) throw new IOException("CSV пуст");
        var result = new ArrayList<String>();
        int i = 0;
        while (i < line.length()) {
            if (line.charAt(i++) != '"') throw new IOException("Неверный CSV");
            var field = new StringBuilder();
            boolean closed = false;
            while (i < line.length()) {
                char c = line.charAt(i++);
                if (c != '"') {
                    field.append(c);
                    continue;
                }
                if (i < line.length() && line.charAt(i) == '"') {
                    i++;
                    field.append('"');
                } else {
                    closed = true;
                    break;
                }
            }
            if (!closed) throw new IOException("Незакрытое поле CSV");
            String value = field.toString();
            if (value.startsWith("'")
                    && value.length() > 1
                    && "'=+-@\t\r".indexOf(value.charAt(1)) >= 0) value = value.substring(1);
            result.add(value);
            if (i < line.length() && (line.charAt(i++) != ',' || i == line.length()))
                throw new IOException("Неверный CSV");
        }
        return result;
    }
}
