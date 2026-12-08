package ru.rpmarchive.sync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class CacheFiles {
    static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final long MAX_BYTES = 96L * 1024 * 1024;

    static <T> T read(Path path, Class<T> type) throws IOException {
        try {
            if (Files.size(path) > MAX_BYTES) throw new IOException("Размер файла превышает лимит");
            try (Reader in = Files.newBufferedReader(path)) {
                T value = JSON.fromJson(in, type);
                if (value == null) throw new IOException("Файл пуст");
                return value;
            }
        } catch (RuntimeException ex) {
            throw new IOException("Некорректный формат");
        }
    }

    static void write(Path path, Object value) throws IOException {
        atomic(
                path,
                target -> {
                    try (var out = Files.newBufferedWriter(target)) {
                        JSON.toJson(value, out);
                    }
                    if (Files.size(target) > MAX_BYTES)
                        throw new IOException("Размер файла превышает лимит");
                });
    }

    interface Writer {
        void write(Path file) throws IOException;
    }

    static void atomic(Path path, Writer write) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), ".rpm-", ".tmp");
        try {
            write.write(temporary);
            try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                out.force(true);
            }
            Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
