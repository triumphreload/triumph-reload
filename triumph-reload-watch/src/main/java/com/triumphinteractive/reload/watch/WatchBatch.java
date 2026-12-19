package com.triumphinteractive.reload.watch;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A deterministic group of source changes delivered after a quiet period.
 *
 * <p>When the file system overflows or a configured batch limit is exceeded, a watcher adds each
 * configured source root as a synthetic entry. Consumers can use {@link #roots()} to detect that a
 * full rebuild may be required.</p>
 *
 * @param files the immutable, path-sorted changed files
 * @param quietSince the time at which the most recent event in the batch was detected
 */
public record WatchBatch(List<WatchedFile> files, Instant quietSince) {
    /**
     * Creates a path-sorted immutable batch.
     */
    public WatchBatch {
        Objects.requireNonNull(files, "files must not be null");
        quietSince = Objects.requireNonNull(quietSince, "quietSince must not be null");
        files = List.copyOf(files.stream()
            .map(file -> Objects.requireNonNull(file, "files must not contain null"))
            .sorted(Comparator.comparing(WatchedFile::path))
            .toList());
    }

    /**
     * Returns whether this batch contains no source changes.
     *
     * @return {@code true} when there are no changes
     */
    public boolean isEmpty() {
        return files.isEmpty();
    }

    /**
     * Returns the distinct paths represented by this batch.
     *
     * <p>For normal batches these are changed source paths. For overflow and oversized batches,
     * they include every configured source root so a consumer can choose a full rebuild.</p>
     *
     * @return the immutable paths represented by this batch
     */
    public Set<Path> roots() {
        final Set<Path> paths = new LinkedHashSet<>();
        for (final WatchedFile file : files) {
            paths.add(file.path());
        }
        return Set.copyOf(paths);
    }
}
