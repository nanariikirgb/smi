package ru.rpmarchive.sync;

import com.google.gson.*;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

final class ArchiveApi implements AutoCloseable {
    private static final int REQUEST_BYTES = 32 * 1024;
    private static final int CATALOG_BYTES = 8 * 1024 * 1024;
    private static final long TTL = 5 * 60_000L;
    private static final Set<Integer> RETRY = Set.of(408, 429, 500, 502, 503, 504);
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("rpm-archive-sync");

    record Diagnostics(int code, long time, String status) {}

    record Progress(boolean busy, String status, int completed, int total) {}

    record Submission(String label, List<Finding> rows, Map<String, Integer> scopes) {}

    record Counts(
            int processed,
            int queued,
            int known,
            int skipped,
            int duplicates,
            int published,
            boolean logNotified) {
        static final Counts ZERO = new Counts(0, 0, 0, 0, 0, 0, false);

        Counts add(Counts other) {
            return new Counts(
                    processed + other.processed,
                    queued + other.queued,
                    known + other.known,
                    skipped + other.skipped,
                    duplicates + other.duplicates,
                    published + other.published,
                    logNotified || other.logNotified);
        }
    }

    private final ExecutorService network =
            Executors.newSingleThreadExecutor(
                    r -> {
                        var thread = new Thread(r, "RPM API");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final ArchiveStore store;
    private final URI endpoint;
    private final boolean officialEndpoint;
    private final CatalogStatus catalog;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Progress progress = new Progress(false, "Отправка ещё не запускалась", 0, 0);
    private volatile Diagnostics diagnostics = new Diagnostics(0, 0, "API ещё не проверялся");
    private volatile String availability = "Публичный каталог ещё не проверялся";
    private boolean occupied;
    private boolean closed;
    private HttpClient http;

    ArchiveApi(ArchiveStore store, URI endpoint, CatalogStatus catalog) {
        this(store, endpoint, catalog, ArchiveCredentials.OFFICIAL_API.equals(endpoint));
    }

    ArchiveApi(ArchiveStore store, URI endpoint, CatalogStatus catalog, boolean officialEndpoint) {
        this.store = store;
        this.endpoint = endpoint;
        this.catalog = catalog;
        this.officialEndpoint = officialEndpoint;
        if (!officialEndpoint) {
            availability = "Доступ разрешён только к официальному API RPM";
            diagnostics = new Diagnostics(0, 0, availability);
        }
    }

    Progress progress() {
        return progress;
    }

    Diagnostics diagnostics() {
        return diagnostics;
    }

    String availability() {
        return availability;
    }

    void cancel() {
        cancelled.set(true);
    }

    private synchronized boolean run(Runnable operation) {
        if (closed || occupied) return false;
        occupied = true;
        network.execute(
                () -> {
                    try {
                        operation.run();
                    } finally {
                        synchronized (this) {
                            occupied = false;
                        }
                    }
                });
        return true;
    }

    boolean check() {
        return officialEndpoint && run(() -> fetchCatalog());
    }

    private HttpClient http() {
        if (http == null)
            http =
                    HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(15))
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build();
        return http;
    }

    private boolean fetchCatalog() {
        try {
            var request =
                    HttpRequest.newBuilder(endpoint.resolve("/api/catalog"))
                            .timeout(Duration.ofSeconds(45))
                            .GET()
                            .build();
            var response = http().send(request, info -> bounded(CATALOG_BYTES));
            if (response.statusCode() != 200) {
                availability = "Публичный каталог · HTTP " + response.statusCode();
                diagnostics =
                        new Diagnostics(
                                response.statusCode(),
                                System.currentTimeMillis(),
                                describe(response.statusCode()));
                return false;
            }
            catalog.update(
                    JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8))
                            .getAsJsonObject(),
                    System.currentTimeMillis());
            availability = "Публичный каталог доступен";
            diagnostics = new Diagnostics(200, System.currentTimeMillis(), availability);
            return true;
        } catch (IOException | InterruptedException | RuntimeException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            availability = "Не удалось получить публичный каталог";
            diagnostics = new Diagnostics(0, System.currentTimeMillis(), availability);
            return false;
        }
    }

    synchronized boolean submit(Submission selection, String token, BooleanSupplier canSend) {
        if (!officialEndpoint
                || closed
                || occupied
                || selection.rows.isEmpty()
                || !ArchiveCredentials.valid(token)
                || !canSend.getAsBoolean()) return false;
        cancelled.set(false);
        progress = new Progress(true, "Подготовка", 0, selection.rows.size());
        return run(() -> upload(selection, token, canSend));
    }

    private void upload(Submission selection, String token, BooleanSupplier canSend) {
        long start = System.currentTimeMillis();
        Counts total = Counts.ZERO;
        String result = "Выполнено";
        int planned = selection.rows.size();
        try {
            if (catalog.fetched() + TTL < start && !cancelled.get()) fetchCatalog();
            var latest = new HashMap<String, Finding>();
            store.view().items().forEach(row -> latest.put(row.id(), row));
            List<Finding> candidates =
                    selection.rows.stream()
                            .filter(
                                    row -> {
                                        Finding current = latest.get(row.id());
                                        return current != null
                                                && current.item().equals(row.item())
                                                && catalog.sendable(current);
                                    })
                            .toList();
            var matching = new LinkedHashMap<ArchiveItem, List<Finding>>();
            for (var candidate : candidates)
                matching.computeIfAbsent(candidate.item(), key -> new ArrayList<>()).add(candidate);
            var unique = matching.values().stream().map(group -> group.get(0)).toList();
            planned = unique.size();
            int filtered = selection.rows.size() - candidates.size();
            if (planned == 0) result = "Каталог уже заполнен";
            else if (filtered > 0)
                result = "Выполнено. Заполненных или скрытых исключено: " + filtered;

            for (var batch : batches(unique)) {
                if (cancelled.get() || !canSend.getAsBoolean()) {
                    result = "Отменено";
                    break;
                }
                progress = new Progress(true, "Отправка пакета", total.processed, planned);
                var response = send(batch, token, canSend);
                total = total.add(response);
                var accepted = new LinkedHashMap<String, ArchiveItem>();
                batch.forEach(
                        row ->
                                matching.get(row.item())
                                        .forEach(match -> accepted.put(match.id(), match.item())));
                if (!store.acknowledge(accepted))
                    throw new ApiFailure("API подтвердил пакет, но запись кэша не завершилась");
            }
        } catch (IOException | RuntimeException ex) {
            result = ex instanceof ApiFailure ? ex.getMessage() : "Ошибка связи или формата ответа";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            result = "Отменено";
        } finally {
            long ended = System.currentTimeMillis();
            store.addReport(
                    new ArchiveStore.Report(
                            start,
                            String.join(", ", selection.scopes.keySet()),
                            total.processed,
                            total.queued,
                            total.known,
                            total.duplicates,
                            total.skipped,
                            total.published,
                            total.logNotified,
                            ended - start,
                            result));
            progress = new Progress(false, result, total.processed, planned);
        }
    }

    static List<List<Finding>> batches(List<Finding> items) throws IOException {
        var result = new ArrayList<List<Finding>>();
        var batch = new ArrayList<Finding>(32);
        int size = "{\"items\":[]}".length();
        for (Finding row : items) {
            int bytes = CacheFiles.JSON.toJson(row.item()).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + "{\"items\":[]}".length() > REQUEST_BYTES)
                throw new ApiFailure("Запись превышает 32 КБ");
            if (batch.size() == 32 || size + bytes + 1 > REQUEST_BYTES) {
                result.add(List.copyOf(batch));
                batch.clear();
                size = "{\"items\":[]}".length();
            }
            size += bytes + (batch.isEmpty() ? 0 : 1);
            batch.add(row);
        }
        if (!batch.isEmpty()) result.add(List.copyOf(batch));
        return result;
    }

    private Counts send(List<Finding> batch, String token, BooleanSupplier canSend)
            throws IOException, InterruptedException {
        var body =
                CacheFiles.JSON.toJson(Map.of("items", batch.stream().map(Finding::item).toList()));
        var request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(Duration.ofSeconds(45))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .header("X-RPM-Submission", "manual")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (cancelled.get() || !canSend.getAsBoolean()) throw new ApiFailure("Отменено");
            int code = 0;
            long delay = 0;
            boolean retryable = true;
            String reason;
            try {
                var response = http().send(request, info -> bounded(65536));
                code = response.statusCode();
                if (code == 200) {
                    Counts result = acknowledgement(response.body(), batch.size());
                    diagnostics =
                            new Diagnostics(code, System.currentTimeMillis(), "Пакет обработан");
                    return result;
                }
                delay = retryAfter(response.headers().firstValue("Retry-After").orElse(""));
                reason = describe(code);
                retryable = RETRY.contains(code);
            } catch (ApiFailure e) {
                reason = e.getMessage();
            } catch (javax.net.ssl.SSLException e) {
                reason = "Ошибка TLS";
                retryable = false;
            } catch (IOException e) {
                reason =
                        e instanceof HttpTimeoutException
                                ? "Истекло время ожидания"
                                : "Ошибка соединения";
            }
            diagnostics = new Diagnostics(code, System.currentTimeMillis(), reason);
            LOG.warn("Upload attempt {}, HTTP {}: {}", attempt, code, reason);
            if (!retryable || attempt == 3 || delay > 60) throw new ApiFailure(reason);
            int seconds = (int) Math.max(delay, attempt * 2L);
            var prev = progress;
            progress =
                    new Progress(
                            true,
                            reason + " · повтор через " + seconds + " с",
                            prev.completed,
                            prev.total);
            // Check cancellation while respecting the server's retry delay.
            for (int tick = 0; tick < seconds * 4; tick++) {
                if (cancelled.get() || !canSend.getAsBoolean()) throw new ApiFailure("Отменено");
                Thread.sleep(250);
            }
        }
        throw new ApiFailure("Нет подтверждения");
    }

    static Counts acknowledgement(byte[] raw, int size) throws ApiFailure {
        try {
            var body =
                    JsonParser.parseString(new String(raw, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            if (!body.get("ok").getAsJsonPrimitive().isBoolean()
                    || !body.get("ok").getAsBoolean()
                    || nonnegative(body, "processed") != size) throw new IllegalArgumentException();
            return new Counts(
                    size,
                    nonnegative(body, "queued"),
                    nonnegative(body, "known"),
                    nonnegative(body, "skipped"),
                    nonnegative(body, "duplicates"),
                    nonnegative(body, "published"),
                    CatalogStatus.populated(body, "logNotified")
                            && body.get("logNotified").getAsBoolean());
        } catch (RuntimeException ex) {
            throw new ApiFailure("API не подтвердил обработку пакета");
        }
    }

    private static int nonnegative(JsonObject object, String key) {
        if (!object.has(key) && !key.equals("processed")) return 0;
        var value = object.get(key).getAsJsonPrimitive();
        if (!value.isNumber()) throw new IllegalArgumentException();
        int n = value.getAsBigDecimal().intValueExact();
        if (n < 0) throw new IllegalArgumentException();
        return n;
    }

    static long retryAfter(String header) {
        if (header.isBlank()) return 0;
        try {
            return Math.max(0, Long.parseLong(header));
        } catch (NumberFormatException ex) {
            try {
                return Math.max(
                        0,
                        Duration.between(
                                                Instant.now(),
                                                ZonedDateTime.parse(
                                                                header,
                                                                DateTimeFormatter
                                                                        .RFC_1123_DATE_TIME)
                                                        .toInstant())
                                        .toSeconds()
                                + 1);
            } catch (RuntimeException invalid) {
                return 60;
            }
        }
    }

    private static String describe(int status) {
        return switch (status) {
            case 401 -> "HTTP 401 · проверьте токен RPM_ARCHIVE_TOKEN";
            case 409 -> "HTTP 409 · проверьте версию мода и совместимость API";
            case 429 -> "HTTP 429 · лимит запросов";
            default -> "HTTP " + status;
        };
    }

    private static HttpResponse.BodySubscriber<byte[]> bounded(int limit) {
        return new HttpResponse.BodySubscriber<>() {
            final HttpResponse.BodySubscriber<byte[]> inner =
                    HttpResponse.BodySubscribers.ofByteArray();
            Flow.Subscription subscription;
            int bytes;

            public CompletionStage<byte[]> getBody() {
                return inner.getBody();
            }

            public void onSubscribe(Flow.Subscription value) {
                subscription = value;
                inner.onSubscribe(value);
            }

            public void onNext(List<java.nio.ByteBuffer> buffers) {
                for (var buffer : buffers) {
                    if ((bytes += buffer.remaining()) > limit) {
                        subscription.cancel();
                        inner.onError(new IOException("Response limit"));
                        return;
                    }
                }
                inner.onNext(buffers);
            }

            public void onError(Throwable e) {
                inner.onError(e);
            }

            public void onComplete() {
                inner.onComplete();
            }
        };
    }

    static final class ApiFailure extends IOException {
        ApiFailure(String reason) {
            super(reason);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        cancelled.set(true);
        network.shutdownNow();
    }
}
