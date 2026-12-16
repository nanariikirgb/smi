package ru.rpmarchive.sync;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class ArchiveStore implements AutoCloseable {
    record Report(
            long time,
            String server,
            int sent,
            int queued,
            int known,
            int duplicates,
            int skipped,
            int published,
            boolean logNotified,
            long duration,
            String result) {}

    record View(
            boolean ready,
            String status,
            List<Finding> items,
            List<Report> history,
            long bytes,
            long session) {}

    private record State(
            int version,
            List<Finding> items,
            List<Report> history,
            Set<String> migrated,
            Map<String, Set<String>> oldHashes) {}

    private record Legacy(
            int version,
            List<ArchiveItem> pending,
            List<ArchiveItem> sent,
            List<String> confirmed) {}

    private record Observation(String server, ArchiveItem item, boolean inferred) {}

    private record Seen(String server, ArchiveItem item, long at, long count, boolean inferred) {}

    static final int LIMIT = 100_000;
    private static final int MAX_INCOMING = 8192;
    private final ExecutorService disk =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(64),
                    r -> {
                        var thread = new Thread(r, "RPM cache");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final Path directory;
    private final URI endpoint;
    private final LinkedHashMap<String, Finding> rows = new LinkedHashMap<>();
    private final List<Report> history = new ArrayList<>();
    private final Set<String> migrated = new LinkedHashSet<>();
    private final Map<String, Set<String>> oldHashes = new LinkedHashMap<>();
    private final Map<Observation, Seen> incoming = new LinkedHashMap<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private volatile View view = new View(false, "Загрузка кэша…", List.of(), List.of(), 0, 0);
    private long bytes;
    private long session;
    private FileChannel channel;
    private FileLock lock;
    private boolean dirty;
    private boolean closed;
    private int writes;

    ArchiveStore(Path game, ArchiveConfig config) {
        directory = game.resolve("rpm-archive-sync");
        endpoint = config.endpoint();
        task(() -> open(config.servers()));
    }

    View view() {
        return view;
    }

    String endpointId() {
        return CacheFiles.digest(endpoint.toASCIIString());
    }

    Path exports() {
        return directory.resolve("exports");
    }

    private Path file() {
        return directory
                .resolve("v3-" + CacheFiles.digest(endpoint.toASCIIString()))
                .resolve("cache.json");
    }

    private Path backup() {
        return file().resolveSibling("cache.bak.json");
    }

    synchronized boolean task(Runnable job) {
        if (closed) return false;
        try {
            disk.execute(job);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    void offer(String server, ArchiveItem item) {
        offer(server, item, false);
    }

    synchronized void offer(String server, ArchiveItem item, boolean inferred) {
        if (closed || incoming.size() >= MAX_INCOMING) return;
        var id = new Observation(server, item, inferred);
        incoming.compute(
                id,
                (key, old) ->
                        new Seen(
                                server,
                                item,
                                System.currentTimeMillis(),
                                old == null ? 1 : old.count + 1,
                                inferred));
        if (scheduled.compareAndSet(false, true))
            CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)
                    .execute(
                            () -> {
                                if (!task(this::drain)) scheduled.set(false);
                            });
    }

    private void drain() {
        List<Seen> events;
        synchronized (this) {
            events = new ArrayList<>(incoming.values());
            incoming.clear();
            scheduled.set(false);
        }
        if (!view.ready()) return;
        for (var seen : events) {
            String key = seen.server + "\n" + seen.item.key();
            Finding old = rows.get(key);
            if (old == null && rows.size() >= LIMIT) continue;
            if (old == null) {
                var hashes = oldHashes.getOrDefault(seen.server, Set.of());
                var shared = oldHashes.getOrDefault(Finding.LEGACY, Set.of());
                String fingerprint =
                        CacheFiles.digest(new com.google.gson.Gson().toJson(seen.item));
                boolean sent = hashes.contains(fingerprint) || shared.contains(fingerprint);
                old = Finding.first(seen.server, seen.item, seen.at, sent, seen.inferred);
                rows.put(
                        key,
                        seen.count == 1
                                ? old
                                : old.observe(seen.item, seen.at, seen.count - 1, seen.inferred));
                session++;
            } else rows.put(key, old.observe(seen.item, seen.at, seen.count, seen.inferred));
        }
        dirty |= !events.isEmpty();
        persist();
    }

    private void open(List<String> servers) {
        try {
            Files.createDirectories(file().getParent());
            channel =
                    FileChannel.open(
                            file().resolveSibling("cache.lock"),
                            StandardOpenOption.WRITE,
                            StandardOpenOption.CREATE);
            lock = channel.tryLock();
            if (lock == null) throw new IOException();
            String status = "Хранилище готово";
            State state = null;
            if (Files.exists(file()) || Files.exists(backup())) {
                try {
                    state = read(file());
                } catch (IOException invalid) {
                    state = read(backup());
                    if (Files.exists(file()))
                        Files.move(
                                file(),
                                file().resolveSibling(
                                                "cache.corrupt-"
                                                        + System.currentTimeMillis()
                                                        + ".json"));
                    dirty = true;
                    status = "Кэш восстановлен из резервной копии";
                }
            }
            if (state != null) {
                for (Finding row : state.items) rows.put(row.id(), row);
                history.addAll(state.history);
                migrated.addAll(state.migrated);
                oldHashes.putAll(state.oldHashes);
            }
            migrate(servers);
            reconcileReceipts();
            publish(true, status);
            persist();
        } catch (IOException | RuntimeException e) {
            publish(false, "Кэш недоступен. Проверьте файлы и права записи");
        }
    }

    private State read(Path path) throws IOException {
        State state = CacheFiles.read(path, State.class);
        if (state.version != 3
                || state.items == null
                || state.items.size() > LIMIT
                || state.history == null
                || state.migrated == null
                || state.oldHashes == null
                || state.items.stream()
                        .anyMatch(
                                row ->
                                        row == null
                                                || row.item() == null
                                                || row.item().material() == null
                                                || row.server() == null
                                                || row.original() == null
                                                || row.alternatives() == null))
            throw new IOException("Структура кэша повреждена");
        return state;
    }

    void importOld(List<String> servers) {
        task(
                () -> {
                    if (view.ready()) {
                        migrate(servers);
                        persist();
                    }
                });
    }

    private void migrate(List<String> servers) {
        var scopes = new LinkedHashSet<>(ArchiveConfig.DEFAULT.servers());
        scopes.add("play.rpmserver.com:25565");
        scopes.addAll(servers);
        scopes.add(Finding.LEGACY);
        for (String scope : scopes) {
            String folder =
                    scope.equals(Finding.LEGACY)
                            ? "shared-" + CacheFiles.digest(endpoint.toASCIIString())
                            : CacheFiles.digest(scope + "\n" + endpoint.toASCIIString());
            Path oldFile = directory.resolve(folder).resolve("state.json");
            if (migrated.contains(folder) || !Files.isRegularFile(oldFile)) continue;
            try {
                Legacy old = CacheFiles.read(oldFile, Legacy.class);
                if (old.version < 1 || old.version > 2 || old.pending == null) continue;
                if (old.confirmed != null) {
                    var hashes = new LinkedHashSet<>(oldHashes.getOrDefault(scope, Set.of()));
                    hashes.addAll(old.confirmed);
                    oldHashes.put(scope, hashes);
                }
                if (old.sent != null) old.sent.forEach(item -> migrateItem(scope, item, true));
                old.pending.forEach(item -> migrateItem(scope, item, false));
                migrated.add(folder);
                dirty = true;
            } catch (IOException e) {
                org.slf4j.LoggerFactory.getLogger("rpm-archive-sync")
                        .warn("Unable to read a previous local cache");
            }
        }
    }

    private void migrateItem(String scope, ArchiveItem raw, boolean sent) {
        if (raw == null || !raw.storable()) return;
        var item = raw.normalized();
        if (scope.equals(Finding.LEGACY)) {
            boolean identical = false;
            for (var entry : rows.entrySet())
                if (entry.getValue().item().equals(item)) {
                    identical = true;
                    if (sent) entry.setValue(entry.getValue().acknowledge(item));
                }
            if (identical) return;
        }
        String key = scope + "\n" + item.key();
        var previous = rows.get(key);
        boolean known =
                sent
                        || oldHashes
                                .getOrDefault(scope, Set.of())
                                .contains(
                                        CacheFiles.digest(new com.google.gson.Gson().toJson(raw)));
        if (previous == null && rows.size() < LIMIT)
            rows.put(key, Finding.first(scope, item, 0, known));
        else if (previous != null && !previous.item().equals(item))
            rows.put(key, previous.observe(item, 0, 1));
    }

    void edit(String id, ArchiveItem item, boolean manual) {
        mutate(
                () ->
                        rows.computeIfPresent(
                                id,
                                (key, row) ->
                                        row.resolve(item == null ? row.original() : item, manual)));
    }

    void remove(Set<String> ids) {
        mutate(() -> ids.forEach(rows::remove));
    }

    void clearHistory() {
        mutate(history::clear);
    }

    boolean acknowledge(Map<String, ArchiveItem> batch) throws InterruptedException {
        var finished = new CompletableFuture<Boolean>();
        if (!task(
                () -> {
                    try {
                        batch.forEach(
                                (id, value) ->
                                        rows.computeIfPresent(
                                                id, (key, row) -> row.acknowledge(value)));
                        dirty = true;
                        persist();
                        finished.complete(!dirty);
                    } catch (RuntimeException ex) {
                        finished.complete(false);
                    }
                })) return false;
        try {
            return finished.get(15, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException ex) {
            return false;
        }
    }

    void addReport(Report report) {
        mutate(
                () -> {
                    history.add(0, report);
                    if (history.size() > 5000) history.subList(5000, history.size()).clear();
                });
    }

    boolean merge(List<Finding> imported) {
        return mutate(
                () -> {
                    for (var row : imported) {
                        var existing = rows.get(row.id());
                        if (existing == null && rows.size() < LIMIT) rows.put(row.id(), row);
                        else if (existing != null) {
                            rows.put(row.id(), existing.merge(row));
                        }
                    }
                });
    }

    private boolean mutate(Runnable job) {
        return task(
                () -> {
                    if (!view.ready()) return;
                    job.run();
                    dirty = true;
                    persist();
                });
    }

    // One target catalog can serve several RPM hosts. A receipt covers a subset of the
    // acknowledged fields but never a new price, name, collection or rarity.
    private void reconcileReceipts() {
        Map<String, List<ArchiveItem>> known = new HashMap<>();
        for (var row : rows.values())
            if (row.processed() != null) {
                var values = known.computeIfAbsent(row.item().key(), k -> new ArrayList<>());
                if (!values.contains(row.processed())) values.add(row.processed());
            }
        for (var entry : rows.entrySet()) {
            var row = entry.getValue();
            if (row.done() || !row.item().useful()) continue;
            for (var receipt : known.getOrDefault(row.item().key(), List.of())) {
                if (receipt.covers(row.item())) {
                    entry.setValue(row.acknowledge(receipt));
                    dirty = true;
                    break;
                }
            }
        }
    }

    private void persist() {
        if (!dirty) return;
        reconcileReceipts();
        try {
            if (Files.exists(file()) && (!Files.exists(backup()) || writes % 12 == 0))
                CacheFiles.atomic(
                        backup(),
                        tmp -> Files.copy(file(), tmp, StandardCopyOption.REPLACE_EXISTING));
            CacheFiles.write(
                    file(),
                    new State(
                            3,
                            List.copyOf(rows.values()),
                            List.copyOf(history),
                            migrated,
                            oldHashes));
            if (!Files.exists(backup()))
                CacheFiles.atomic(
                        backup(),
                        tmp -> Files.copy(file(), tmp, StandardCopyOption.REPLACE_EXISTING));
            writes++;
            dirty = false;
            bytes = Files.size(file());
            publish(
                    true,
                    view.status().startsWith("Кэш восстановлен")
                            ? view.status()
                            : "Хранилище готово");
        } catch (IOException e) {
            publish(true, "Ошибка записи кэша. Данные пока в памяти");
        }
    }

    private void publish(boolean ready, String status) {
        if (bytes == 0)
            try {
                bytes = Files.size(file());
            } catch (IOException ignored) {
            }
        view =
                new View(
                        ready,
                        status,
                        List.copyOf(rows.values()),
                        List.copyOf(history),
                        bytes,
                        session);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        // Finish accepted work and release the process lock even when the executor was full.
        disk.shutdown();
        Thread finisher =
                new Thread(
                        () -> {
                            try {
                                disk.awaitTermination(5, TimeUnit.SECONDS);
                                if (disk.isTerminated()) {
                                    drain();
                                    if (lock != null) lock.close();
                                    if (channel != null) channel.close();
                                }
                            } catch (IOException | InterruptedException ignored) {
                            }
                        },
                        "RPM cache shutdown");
        finisher.start();
    }
}
