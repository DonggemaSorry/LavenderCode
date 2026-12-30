package com.lavendercode.chat.session;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.core.context.SessionIdGenerator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.stream.Stream;

public final class SessionCleanup {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Duration DEFAULT_MAX_AGE = Duration.ofDays(30);

    private SessionCleanup() {
    }

    public static void cleanupNow(Path sessionsRoot, Duration maxAge) {
        if (sessionsRoot == null || maxAge == null || !Files.isDirectory(sessionsRoot)) {
            return;
        }
        Instant cutoff = Instant.now().minus(maxAge);
        try (Stream<Path> children = Files.list(sessionsRoot)) {
            for (Path dir : children.toList()) {
                cleanupOne(dir, cutoff);
            }
        } catch (IOException ignored) {
            // Startup cleanup is opportunistic.
        }
    }

    public static Thread startBackground(Path sessionsRoot) {
        return Thread.startVirtualThread(() -> cleanupNow(sessionsRoot, DEFAULT_MAX_AGE));
    }

    private static void cleanupOne(Path dir, Instant cutoff) {
        try {
            if (!Files.isDirectory(dir)) {
                return;
            }
            String id = dir.getFileName().toString();
            if (!SessionIdGenerator.isNewFormat(id)
                || !SessionIdGenerator.timestampInstant(id).isBefore(cutoff)) {
                return;
            }
            // Expiration alone says nothing about an interrupted write.
            if (!dir.toRealPath().equals(dir.toAbsolutePath().normalize()) || !safeToExpire(dir)) return;
            deleteRecursively(dir);
        } catch (Exception ignored) {
            // Skip failed directories and keep cleaning the rest.
        }
    }

    private static boolean safeToExpire(Path dir) throws IOException {
        Path progress = dir.resolve("task-progress.json");
        if (Files.notExists(progress, LinkOption.NOFOLLOW_LINKS)) return true;
        if (!Files.isRegularFile(progress, LinkOption.NOFOLLOW_LINKS) || Files.size(progress) > 1_048_576) {
            return false;
        }
        var task = JSON.readTree(progress.toFile());
        if (task == null || !task.path("finished").isBoolean() || !task.path("finished").asBoolean()) return false;
        for (String field : java.util.List.of("pending", "uncertain")) {
            if (!task.path(field).isArray() || !task.path(field).isEmpty()) return false;
        }
        return true;
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
