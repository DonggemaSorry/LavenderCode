package com.lavendercode.core.tool;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.function.Consumer;

final class SearchTree {
    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(".git", "target", "node_modules");

    private SearchTree() {}

    static void walk(Path root, Consumer<Path> visit) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                // On Windows a junction is a directory with isOther() set, even without FOLLOW_LINKS.
                if (!directory.equals(root) && (attributes.isOther()
                        || EXCLUDED_DIRECTORIES.contains(directory.getFileName().toString()))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                visit.accept(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (!attributes.isSymbolicLink()) visit.accept(file);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
