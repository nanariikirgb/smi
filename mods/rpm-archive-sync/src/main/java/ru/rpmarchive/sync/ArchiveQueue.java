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

    private record Snapshot(int version, List<ArchiveItem> pending, List<String> confirmed) {}
    private final String server;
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
    private final LinkedHashSet<String> confirmed = new LinkedHashSet<>();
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
    private volatile List<ArchiveItem> cachedItems;
    private volatile boolean cacheReadFailed;
    private volatile boolean sending;
    private int remaining;
    private int sent;
    private int attempt;
    private boolean closed;
    private CompletableFuture<HttpResponse<byte[]>> inFlight;

    public ArchiveQueue(Path dataDir, String server, URI endpoint, String token) {
        this.server = server;
        this.directory = directory(dataDir, server, endpoint);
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
    String server() { return server; }
    List<ArchiveItem> cachedItems() { return cachedItems; }
    boolean cacheReadFailed() { return cacheReadFailed; }
    int cached() {
        var items = cachedItems;
        return items == null ? 0 : items.size();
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
            if (remaining == 0) { finish("Кэш пуст"); return; }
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
                confirmed.add(entry.getKey());
            }
            while (confirmed.size() > LIMIT) confirmed.remove(confirmed.iterator().next());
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
                var previous = pending.entrySet().stream().filter(e -> e.getValue().material().equals(item.material()) && e.getValue().customModelData() == item.customModelData()).toList();
                ArchiveItem merged = item;
                for (var entry : previous) {
                    ArchiveItem old = entry.getValue();
                    merged = new ArchiveItem(merged.material(), merged.customModelData(),
                        merged.name().isBlank() ? old.name() : merged.name(),
                        merged.price() == null ? old.price() : merged.price(),
                        merged.rarity().isBlank() ? old.rarity() : merged.rarity(),
                        merged.collection().isBlank() ? old.collection() : merged.collection());
                }
                String key = digest(JSON.toJson(merged));
                if (pending.containsKey(key)) continue;
                if (!sending) for (var entry : previous) { pending.remove(entry.getKey()); dirty = true; }
                if (confirmed.contains(key)) continue;
                if (pending.size() == LIMIT) {
                    warn("Archive queue full. New items can be recorded when observed again after a sync.");
                    continue;
                }
                pending.put(key, merged);
                dirty = true;
            }
            if (dirty) save();
            if (cachedItems == null) cachedItems = List.copyOf(pending.values());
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
        Snapshot state = readSnapshot(directory);
        if (state.version == 2) confirmed.addAll(state.confirmed); else dirty = true;
        for (ArchiveItem item : state.pending) {
            if (CatalogModels.contains(item.material(), item.customModelData())) pending.put(digest(JSON.toJson(item)), item);
            else dirty = true;
        }
        loaded = true;
    }

    private static Path directory(Path dataDir, String server, URI endpoint) {
        return dataDir.resolve(digest(server + "\n" + endpoint.toASCIIString()));
    }

    // The writer atomically replaces state.json, so readers never need to take its file lock.
    static List<ArchiveItem> readCachedItems(Path dataDir, String server, URI endpoint) throws IOException {
        return readSnapshot(directory(dataDir, server, endpoint)).pending.stream()
                .filter(i -> CatalogModels.contains(i.material(), i.customModelData())).distinct().toList();
    }

    private static Snapshot readSnapshot(Path directory) throws IOException {
        Path file = directory.resolve("state.json");
        Snapshot state;
        try {
            if (Files.size(file) > 16 * 1024 * 1024) throw new IOException("Queue too large");
            try (BufferedReader input = Files.newBufferedReader(file)) {
                state = JSON.fromJson(input, Snapshot.class);
            }
        } catch (java.nio.file.NoSuchFileException missing) {
            return new Snapshot(1, List.of(), List.of());
        }
        if (state == null || (state.version != 1 && state.version != 2) || state.confirmed == null || state.pending == null
                || state.confirmed.size() > LIMIT || state.pending.size() > LIMIT
                || state.confirmed.stream().anyMatch(s -> s == null || s.length() != 64)
                || state.pending.stream().anyMatch(i -> i == null || i.name() == null || i.material() == null)) {
            throw new IOException("Invalid queue");
        }
        return state;
    }

    private void save() throws IOException {
        Path temporary = directory.resolve("state.tmp");
        var items = List.copyOf(pending.values());
        try (BufferedWriter output = Files.newBufferedWriter(temporary)) {
            JSON.toJson(new Snapshot(2, items, List.copyOf(confirmed)), output);
        }
        try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
        Files.move(temporary, directory.resolve("state.json"), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        cachedItems = items;
        dirty = false;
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
