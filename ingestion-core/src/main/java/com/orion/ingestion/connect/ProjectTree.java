package com.orion.ingestion.connect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Predicate;

/** Bounded, symlink-safe file walking shared by the dependency and route discovery engines. */
final class ProjectTree {
    private ProjectTree() {}

    private static final Set<String> SKIP_DIRS = Set.of("node_modules", "target", "build", "dist", "venv", "__pycache__",
            "vendor", "out", "coverage", "bin", "obj", "site-packages");

    static List<Path> find(Path root, int maxDepth, int maxEntries, Predicate<Path> filter) {
        List<Path> out = new ArrayList<>();
        int[] seen = {0};
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    if (d.equals(root)) return FileVisitResult.CONTINUE;
                    String n = d.getFileName().toString();
                    return SKIP_DIRS.contains(n) || n.startsWith(".") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (++seen[0] > maxEntries) return FileVisitResult.TERMINATE;
                    if (a.isRegularFile() && filter.test(f)) out.add(f);   // a symlink is never a regular file here
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // partial result is fine
        }
        Collections.sort(out);
        return out;
    }

    /** null when the file is too big or not valid UTF-8. */
    static String read(Path f, long maxBytes) {
        try {
            if (Files.size(f) > maxBytes) return null;
            return Files.readString(f, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
