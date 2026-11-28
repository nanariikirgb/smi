package ru.rpmarchive.sync;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class ArchiveQueue implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("rpm-archive-sync");
    private static final Gson JSON = new Gson();
    private static final int LIMIT = 8192;
    private static final int BATCH = 32;
    private static final int RESPONSE_LIMIT = 65536;
    private static final int MAX_ATTEMPTS = 3;

    private record LegacySnapshot(int version, List<ArchiveItem> pending, List<String> confirmed) {}
    private record Snapshot(int version, List<ArchiveItem> pending, List<ArchiveItem> sent,
                            List<String> confirmed, List<String> migrated) {}
    record CachedItem(ArchiveItem item, boolean sent) {}
    private record CacheView(List<CachedItem> items, int awaitingUpload) {}
    private record LoadedCache(Snapshot snapshot, boolean imported) {}
    private final Path dataDir;
    private final List<String> servers;
    private final Path directory;
    private final URI endpoint;
    private final String token;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "RPM Archive Sync");
        thread.setDaemon(true);
        return thread;
    });

    // These members belong to the worker. It serializes disk writes and acknowledgements.
    private final LinkedHashMap<String, ArchiveItem> pending = new LinkedHashMap<>();
    private final LinkedHashMap<String, ArchiveItem> sentItems = new LinkedHashMap<>();
    // Older versions kept only fingerprints for sent items. Retain them for deduplication.
    private final LinkedHashSet<String> confirmed = new LinkedHashSet<>();
    private final LinkedHashSet<String> migrated = new LinkedHashSet<>();
    private FileChannel lockChannel;
    private FileLock lock;
    private boolean loaded;
    private boolean dirty;
    private HttpClient http;
    private long lastWarning;
    private long storageRetryAt;

    // Short operations under the monitor only. File and network I/O stay outside game callbacks.
    private final LinkedHashSet<ArchiveItem> incoming = new LinkedHashSet<>();
    private boolean flushScheduled;
    private boolean active;
    private volatile String status = "";
    // Published by the disk worker only after a successful read or atomic save.
    private volatile CacheView cacheView;
    private volatile boolean cacheReadFailed;
    private volatile boolean sending;
    private int remaining;
    private int sent;
    private int attempt;
    private boolean closed;
    private CompletableFuture<HttpResponse<byte[]>> inFlight;

    public ArchiveQueue(Path dataDir, List<String> servers, URI endpoint, String token) {
        this.dataDir = dataDir;
        this.servers = List.copyOf(servers);
        this.directory = directory(dataDir, endpoint);
        this.endpoint = endpoint;
        this.token = token;
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.execute(this::flushIncoming);
        worker.scheduleWithFixedDelay(this::flushIncoming, 60, 60, TimeUnit.SECONDS);
    }

    public synchronized void setActive(boolean value) {
        if (closed || active == value) return;
        active = value;
        if (!value && inFlight != null) inFlight.cancel(true);
    }

    public synchronized void offer(ArchiveItem item) {
        if (!active || closed || item == null) return;
        if (incoming.size() == LIMIT) return;
        if (!incoming.add(item) || flushScheduled) return;
        flushScheduled = true;
        worker.schedule(this::flushIncoming, 250, TimeUnit.MILLISECONDS);
    }

    String status() { return status; }
    List<CachedItem> cachedItems() {
        var view = cacheView;
        return view == null ? null : view.items();
    }
    boolean cacheReadFailed() { return cacheReadFailed; }
    int cached() {
        var view = cacheView;
        return view == null ? 0 : view.items().size();
    }
    int awaitingUpload() {
        var view = cacheView;
        return view == null ? 0 : view.awaitingUpload();
    }
    boolean sending() { return sending; }

    synchronized void sendCached() {
        if (!active || closed || sending) return;
        sending = true;
        status = "Отправка…";
        worker.execute(() -> {
            if (!flushIncoming()) { finish("Не удалось открыть кэш"); return; }
            remaining = pending.size();
            sent = 0;
            attempt = 0;
            if (remaining == 0) { finish("Нет новых записей"); return; }
            sendNextBatch();
        });
    }

    private void finish(String message) {
        status = message;
        sending = false;
    }

    private void sendNextBatch() {
        synchronized (this) {
            if (!active || closed) { finish("Отправка прервана. Остаток в кэше"); return; }
        }
        attempt++;
        status = "Отправлено: " + sent + " / " + (sent + remaining) + " · попытка " + attempt;
        try {
            if (http == null) http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            var batch = pending.entrySet().stream().limit(Math.min(BATCH, remaining)).map(Map.Entry::copyOf).toList();
            String body = JSON.toJson(Map.of("items", batch.stream().map(Map.Entry::getValue).toList()));
            HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(45))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .header("X-RPM-Submission", "manual").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            synchronized (this) {
                if (!active || closed) { finish("Отправка прервана"); return; }
                inFlight = http.sendAsync(request, headers -> new BoundedBody());
                inFlight.whenComplete((response, error) -> dispatchResult(batch, response, error));
            }
        } catch (RuntimeException e) {
            networkFailure(e);
        }
    }

    private void retryOrFinish(String reason, boolean retryable, long retryAfter) {
        synchronized (this) {
            if (!active || closed) { finish("Отправка прервана. Остаток в кэше"); return; }
            if (retryable && attempt < MAX_ATTEMPTS && retryAfter <= 60) {
                long delay = Math.max(retryAfter, 2L * attempt);
                status = reason + ". Повтор через " + delay + " сек.";
                worker.schedule(this::sendNextBatch, delay, TimeUnit.SECONDS);
                return;
            }
        }
        finish(reason + ". Остаток в кэше");
    }

    private void networkFailure(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof java.util.concurrent.CompletionException ||
                cause instanceof java.util.concurrent.ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String reason;
        boolean retryable = false;
        if (cause instanceof java.util.concurrent.CancellationException) reason = "Отправка отменена";
        else if (cause instanceof java.net.http.HttpTimeoutException) { reason = "Тайм-аут соединения или ответа"; retryable = true; }
        else if (cause instanceof javax.net.ssl.SSLException) reason = "Ошибка TLS/SSL";
        else if (cause instanceof java.net.UnknownHostException ||
                cause instanceof java.nio.channels.UnresolvedAddressException) { reason = "Ошибка DNS"; retryable = true; }
        else if (cause instanceof java.io.IOException) { reason = "Обрыв соединения"; retryable = true; }
        else reason = "Ошибка запроса";
        // Never log exception messages, request headers, token, or item contents.
        LOG.warn("Archive upload failed: {} (attempt {}/{})", cause.getClass().getSimpleName(), attempt, MAX_ATTEMPTS);
        retryOrFinish(reason, retryable, 0);
    }

    private static long retryAfter(HttpResponse<byte[]> response) {
        String raw = response.headers().firstValue("Retry-After").orElse("");
        if (raw.isBlank()) return 0;
        try { return Math.max(0, Long.parseLong(raw)); }
        catch (NumberFormatException ignored) {
            try {
                return Math.max(0, java.time.Duration.between(java.time.Instant.now(),
                    java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toSeconds() + 1);
            } catch (RuntimeException invalid) { return 60; }
        }
    }

    private synchronized void dispatchResult(List<Map.Entry<String, ArchiveItem>> batch,
                                             HttpResponse<byte[]> response, Throwable error) {
        if (closed) return;
        worker.execute(() -> {
            synchronized (this) {
                inFlight = null;
            }
            if (error != null) {
                networkFailure(error);
                return;
            }
            if (response.statusCode() != 200) {
                int code = response.statusCode();
                String reason = switch (code) {
                    case 400 -> "HTTP 400: некорректные данные";
                    case 401 -> "HTTP 401: проверьте токен";
                    case 403 -> "HTTP 403: доступ запрещён";
                    case 429 -> "HTTP 429: лимит запросов";
                    case 503 -> "HTTP 503: сервер временно недоступен";
                    case 504 -> "HTTP 504: тайм-аут сервера";
                    default -> "Ошибка HTTP " + code;
                };
                LOG.warn("Archive upload returned HTTP {} (attempt {}/{})", code, attempt, MAX_ATTEMPTS);
                retryOrFinish(reason, code == 408 || code == 429 || code == 500 ||
                    code == 502 || code == 503 || code == 504, retryAfter(response));
                return;
            }
            if (!acknowledged(response.body(), batch.size())) {
                LOG.warn("Archive upload: invalid acknowledgement");
                retryOrFinish("Сайт не подтвердил приём", true, 0);
                return;
            }
            for (var entry : batch) {
                pending.remove(entry.getKey());
                sentItems.put(entry.getKey(), entry.getValue());
            }
            dirty = true;
            sent += batch.size();
            remaining -= batch.size();
            attempt = 0;
            if (!flushIncoming()) { finish("Ошибка записи кэша"); return; }
            if (remaining > 0) sendNextBatch();
            else finish("Обработано сайтом: " + sent);
        });
    }

    private static boolean acknowledged(byte[] bytes, int expected) {
        try {
            JsonObject reply = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            return reply.get("ok").getAsJsonPrimitive().isBoolean() && reply.get("ok").getAsBoolean()
                    && reply.get("processed").getAsJsonPrimitive().isNumber()
                    && reply.get("processed").getAsBigDecimal().intValueExact() == expected;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean flushIncoming() {
        synchronized (this) { flushScheduled = false; }
        if (System.nanoTime() - storageRetryAt < 0) return false;
        try {
            if (!loaded) load();
            List<ArchiveItem> items;
            synchronized (this) {
                items = new ArrayList<>(incoming);
                incoming.clear();
            }
            for (ArchiveItem item : items) {
                String key = fingerprint(item);
                if (sentItems.containsKey(key) || pending.containsKey(key)) continue;
                if (confirmed.remove(key)) {
                    sentItems.put(key, item);
                } else {
                    if (pending.size() >= LIMIT) {
                        warn("Archive queue full. Send pending items to record new observations.");
                        continue;
                    }
                    pending.put(key, item);
                }
                dirty = true;
            }
            if (dirty) save();
            if (cacheView == null) publishCacheView();
            cacheReadFailed = false;
            return true;
        } catch (IOException | RuntimeException e) {
            cacheReadFailed = true;
            storageRetryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            warn("Cannot read or write the archive queue. Check disk space, state.json and other running game instances.");
            return false;
        }
    }

    private void load() throws IOException {
        Files.createDirectories(directory);
        if (lockChannel == null) lockChannel = FileChannel.open(directory.resolve("state.lock"),
                StandardOpenOption.WRITE, StandardOpenOption.CREATE);
        if (lock == null) lock = lockChannel.tryLock();
        if (lock == null) throw new IOException("Queue is busy");
        LoadedCache data = readCache(dataDir, servers, endpoint);
        Snapshot state = data.snapshot();
        confirmed.addAll(state.confirmed);
        migrated.addAll(state.migrated);
        for (ArchiveItem item : state.sent) sentItems.put(fingerprint(item), item);
        for (ArchiveItem item : state.pending) pending.put(fingerprint(item), item);
        dirty = data.imported();
        loaded = true;
    }

    private static Path directory(Path dataDir, URI endpoint) {
        return dataDir.resolve("shared-" + digest(endpoint.toASCIIString()));
    }

    private static String fingerprint(ArchiveItem item) { return digest(JSON.toJson(item)); }

    static List<CachedItem> readCachedItems(Path dataDir, List<String> servers, URI endpoint) throws IOException {
        Snapshot state = readCache(dataDir, servers, endpoint).snapshot();
        return displayItems(state.pending, state.sent);
    }

    private static List<CachedItem> displayItems(Collection<ArchiveItem> pending,
                                                Collection<ArchiveItem> sent) {
        var items = new ArrayList<CachedItem>(pending.size() + sent.size());
        pending.forEach(item -> items.add(new CachedItem(item, false)));
        sent.forEach(item -> items.add(new CachedItem(item, true)));
        return List.copyOf(items);
    }

    // Old queues are read in place. The shared file records successful migrations on atomic save.
    private static LoadedCache readCache(Path dataDir, List<String> servers, URI endpoint) throws IOException {
        Snapshot state = readState(directory(dataDir, endpoint), Snapshot.class);
        if (state == null) state = new Snapshot(2, List.of(), List.of(), List.of(), List.of());
        if (state.version != 2 || invalidItems(state.pending) || invalidItems(state.sent)
                || invalidHashes(state.confirmed) || invalidHashes(state.migrated)) throw new IOException("Invalid shared cache");

        var imported = new LinkedHashSet<>(state.migrated);
        var found = new ArrayList<>(state.pending);
        var hashes = new LinkedHashSet<>(state.confirmed);
        var oldServers = new LinkedHashSet<>(ArchiveConfig.DEFAULT.servers());
        oldServers.add("play.rpmserver.com:25565");
        oldServers.addAll(servers);
        for (String server : oldServers) {
            String id = digest(server + "\n" + endpoint.toASCIIString());
            if (imported.contains(id)) continue;
            try {
                LegacySnapshot old = readState(dataDir.resolve(id), LegacySnapshot.class);
                if (old == null) continue;
                if (old.version != 1 || invalidItems(old.pending) || invalidHashes(old.confirmed)
                        || old.pending.size() > LIMIT || old.confirmed.size() > LIMIT)
                    throw new IOException("Invalid legacy cache");
                found.addAll(old.pending);
                hashes.addAll(old.confirmed);
                imported.add(id);
            } catch (IOException ex) {
                LOG.warn("Could not import a previous RPM item cache: {}", id);
            }
        }

        var sent = new LinkedHashMap<String, ArchiveItem>();
        for (ArchiveItem item : state.sent) sent.put(fingerprint(item), item);
        var waiting = new LinkedHashMap<String, ArchiveItem>();
        for (ArchiveItem item : found) {
            String key = fingerprint(item);
            if (sent.containsKey(key) || hashes.contains(key)) sent.putIfAbsent(key, item);
            else waiting.putIfAbsent(key, item);
        }
        hashes.removeAll(sent.keySet());
        var snapshot = new Snapshot(2, List.copyOf(waiting.values()), List.copyOf(sent.values()),
                List.copyOf(hashes), List.copyOf(imported));
        return new LoadedCache(snapshot, imported.size() != state.migrated.size());
    }

    private static boolean invalidItems(List<ArchiveItem> items) {
        return items == null || items.stream().anyMatch(i -> i == null || i.name() == null || i.material() == null);
    }

    private static boolean invalidHashes(List<String> hashes) {
        return hashes == null || hashes.stream().anyMatch(s -> s == null || s.length() != 64);
    }

    private static <T> T readState(Path directory, Class<T> type) throws IOException {
        try (BufferedReader input = Files.newBufferedReader(directory.resolve("state.json"))) {
            T state = JSON.fromJson(input, type);
            if (state == null) throw new IOException("Empty cache");
            return state;
        } catch (java.nio.file.NoSuchFileException missing) {
            return null;
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid cache", invalid);
        }
    }

    private void save() throws IOException {
        Path temporary = directory.resolve("state.tmp");
        try (BufferedWriter output = Files.newBufferedWriter(temporary)) {
            JSON.toJson(new Snapshot(2, List.copyOf(pending.values()), List.copyOf(sentItems.values()),
                    List.copyOf(confirmed), List.copyOf(migrated)), output);
        }
        try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
        Files.move(temporary, directory.resolve("state.json"), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        publishCacheView();
        dirty = false;
    }

    private void publishCacheView() {
        cacheView = new CacheView(displayItems(pending.values(), sentItems.values()), pending.size());
    }

    private void warn(String message) {
        long now = System.nanoTime();
        if (lastWarning == 0 || now - lastWarning >= TimeUnit.MINUTES.toNanos(1)) {
            lastWarning = now;
            LOG.warn(message);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            active = false;
            if (inFlight != null) inFlight.cancel(true);
            worker.execute(() -> {
                boolean hasIncoming;
                synchronized (this) { hasIncoming = !incoming.isEmpty(); }
                if (dirty || hasIncoming) {
                    storageRetryAt = 0;
                    flushIncoming();
                }
                try {
                    if (lockChannel != null) lockChannel.close();
                } catch (IOException e) {
                    LOG.warn("Could not close archive queue file.");
                }
            });
            worker.shutdown();
        }
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Limit even chunked responses before accumulating bytes in the JDK subscriber. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> receiver = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = RESPONSE_LIMIT;

        public CompletionStage<byte[]> getBody() { return receiver.getBody(); }
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            receiver.onSubscribe(subscription);
        }
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    subscription.cancel();
                    receiver.onError(new IOException("Response too large"));
                    return;
                }
                remaining -= buffer.remaining();
            }
            receiver.onNext(buffers);
        }
        public void onError(Throwable error) { receiver.onError(error); }
        public void onComplete() { receiver.onComplete(); }
    }
}
