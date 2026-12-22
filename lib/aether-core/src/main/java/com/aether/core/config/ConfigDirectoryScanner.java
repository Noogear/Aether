package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

/**
 * Package-private directory scanner using single-stat {@link Files#walkFileTree}, parallel top-level
 * subdirectory traversal, and work-stealing indexed batch execution for {@link ConfigDirectoryHandle}.
 */
final class ConfigDirectoryScanner {

    private static final int PARALLEL_SORT_THRESHOLD = 4_096;
    private static final Comparator<ScannedFile> BY_RELATIVE_PATH = Comparator.comparing(ScannedFile::relativePath);

    /** Single-stat YAML file descriptor captured directly from {@link BasicFileAttributes}. */
    record ScannedFile(Path path, String relativePath, String entryId, long lastModifiedMillis, long size) {}

    private ConfigDirectoryScanner() {}

    static boolean hasAnyYamlFile(Path directory, boolean recursive) {
        if (!Files.isDirectory(directory)) return false;
        AtomicBoolean found = new AtomicBoolean();
        try {
            Files.walkFileTree(directory, EnumSet.noneOf(FileVisitOption.class), recursive ? Integer.MAX_VALUE : 1, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return isHiddenSubdir(directory, dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && isYamlFileName(file)) {
                        found.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) { throw new UncheckedIOException("Failed probing config directory: " + directory, ex); }
        return found.get();
    }

    @SuppressWarnings("unchecked")
    static List<ScannedFile> scanAll(Path directory, boolean recursive, int parallelism, @Nullable Executor executor) {
        if (!Files.isDirectory(directory)) return List.of();
        if (!recursive || parallelism <= 1) return sortScanned(walkSingleTree(directory, directory, recursive ? Integer.MAX_VALUE : 1));
        List<ScannedFile> rootFiles = new ArrayList<>();
        List<Path> subdirs = new ArrayList<>();
        partitionTopLevel(directory, rootFiles, subdirs);
        if (subdirs.size() < 2) {
            if (subdirs.size() == 1) rootFiles.addAll(walkSingleTree(directory, subdirs.getFirst(), Integer.MAX_VALUE));
            return sortScanned(rootFiles);
        }
        List<ScannedFile>[] buckets = (List<ScannedFile>[]) new List<?>[subdirs.size()];
        runIndexedParallel(subdirs.size(), parallelism, executor, i -> walkSingleTree(directory, subdirs.get(i), Integer.MAX_VALUE), buckets);
        return mergeAndSort(rootFiles, buckets);
    }

    private static List<ScannedFile> mergeAndSort(List<ScannedFile> rootFiles, List<ScannedFile>[] buckets) {
        int total = rootFiles.size();
        for (List<ScannedFile> b : buckets) total += b.size();
        ScannedFile[] merged = new ScannedFile[total];
        int pos = 0;
        for (int i = 0, n = rootFiles.size(); i < n; i++) merged[pos++] = rootFiles.get(i);
        for (List<ScannedFile> b : buckets) for (int j = 0, m = b.size(); j < m; j++) merged[pos++] = b.get(j);
        sortArray(merged);
        return Arrays.asList(merged);
    }

    /** Fixed-worker caller-participating work-stealing loop (0 per-item Future/Runnable allocation). */
    static <R> void runIndexedParallel(int count, int parallelism, @Nullable Executor executor, IntFunction<R> task, R[] output) {
        int workers = Math.min(count, Math.max(1, parallelism));
        if (executor == null || workers <= 1 || count < 2) {
            for (int i = 0; i < count; i++) output[i] = task.apply(i);
            return;
        }
        AtomicInteger cursor = new AtomicInteger();
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(workers - 1);
        Runnable workerLoop = () -> drainWorkLoop(count, cursor, task, output, failure);
        for (int w = 1; w < workers; w++) {
            Runnable wrapped = () -> {
                try {
                    workerLoop.run();
                } finally {
                    latch.countDown();
                }
            };
            try { executor.execute(wrapped); } catch (Throwable rejected) {
                latch.countDown();
                failure.compareAndSet(null, rejected);
                if (rejected instanceof Error err) throw err;
            }
        }
        workerLoop.run();
        awaitUninterruptibly(latch);
        rethrowIfPresent(failure.get());
    }

    private static void partitionTopLevel(Path directory, List<ScannedFile> rootFiles, List<Path> subdirs) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                Path name = entry.getFileName();
                if (name == null || name.toString().startsWith(".")) continue;
                BasicFileAttributes attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isDirectory()) subdirs.add(entry);
                else if (attrs.isRegularFile() && isYamlFileName(entry)) rootFiles.add(toScannedFile(directory, entry, attrs));
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed listing config directory: " + directory, ex);
        }
    }

    private static List<ScannedFile> walkSingleTree(Path root, Path startDir, int maxDepth) {
        List<ScannedFile> found = new ArrayList<>();
        try {
            Files.walkFileTree(startDir, EnumSet.noneOf(FileVisitOption.class), maxDepth, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return isHiddenSubdir(root, dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && isYamlFileName(file)) found.add(toScannedFile(root, file, attrs));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed scanning config directory: " + startDir, ex);
        }
        return found;
    }

    private static List<ScannedFile> sortScanned(List<ScannedFile> list) {
        ScannedFile[] arr = list.toArray(ScannedFile[]::new);
        sortArray(arr);
        return Arrays.asList(arr);
    }

    private static void sortArray(ScannedFile[] arr) {
        if (arr.length >= PARALLEL_SORT_THRESHOLD) {
            Arrays.parallelSort(arr, BY_RELATIVE_PATH);
        } else {
            Arrays.sort(arr, BY_RELATIVE_PATH);
        }
    }

    private static <R> void drainWorkLoop(
            int count, AtomicInteger cursor, IntFunction<R> task, R[] output, AtomicReference<@Nullable Throwable> failure
    ) {
        try {
            int idx;
            while (failure.get() == null && (idx = cursor.getAndIncrement()) < count) output[idx] = task.apply(idx);
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
            if (t instanceof Error err) throw err;
        }
    }

    private static ScannedFile toScannedFile(Path root, Path file, BasicFileAttributes attrs) {
        String rel = root.relativize(file).toString().replace('\\', '/');
        return new ScannedFile(file, rel, stripYamlExtension(rel), attrs.lastModifiedTime().toMillis(), attrs.size());
    }

    private static boolean isHiddenSubdir(Path root, Path dir) {
        return !dir.equals(root) && dir.getFileName() != null && dir.getFileName().toString().startsWith(".");
    }

    private static boolean isYamlFileName(Path file) {
        String name = file.getFileName().toString();
        if (name.startsWith(".")) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".yml") || lower.endsWith(".yaml");
    }

    private static String stripYamlExtension(String relPath) {
        String lower = relPath.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".yaml")) return relPath.substring(0, relPath.length() - 5);
        return lower.endsWith(".yml") ? relPath.substring(0, relPath.length() - 4) : relPath;
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static void rethrowIfPresent(@Nullable Throwable t) {
        if (t == null) return;
        if (t instanceof RuntimeException re) throw re;
        if (t instanceof Error err) throw err;
        throw new IllegalStateException("Parallel config load failed", t);
    }
}
