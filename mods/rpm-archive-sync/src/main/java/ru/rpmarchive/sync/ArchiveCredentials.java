package ru.rpmarchive.sync;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;

final class ArchiveCredentials {
    static final URI OFFICIAL_API = URI.create("https://smi-pearl.vercel.app/api/game-items");
    static final String LOCAL_FILE = "rpm-archive-sync.token";
    private static final Pattern TOKEN = Pattern.compile("[!-~]{32,256}");
    private static final int MAX_FILE_BYTES = 1024;

    private ArchiveCredentials() {}

    static boolean valid(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    static String loadDefault(Path configDirectory) throws IOException {
        Path path = configDirectory.resolve(LOCAL_FILE);
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return "";
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid local token file");
        }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] content = input.readNBytes(MAX_FILE_BYTES + 1);
            if (content.length <= MAX_FILE_BYTES) {
                String token = new String(content, StandardCharsets.UTF_8).strip();
                if (valid(token)) return token;
            }
        }
        throw new IOException("Invalid local token format");
    }

    static String forUpload(ArchiveConfig config, String localDefault) {
        if (!OFFICIAL_API.equals(config.endpoint())) return "";
        return config.token().isEmpty() ? localDefault : config.token();
    }
}
