package com.triumphinteractive.reload.watch;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration for polling, filtering, and batching source file changes.
 *
 * @param pollInterval the maximum wait before checking the watch service again
 * @param quietPeriod the event-free period required before a batch is delivered
 * @param includedExtensions lower-case source and resource extensions to report, without dots
 * @param excludedDirectoryNames directory names to skip recursively
 * @param maxBatchSize the maximum number of individual changes before a full rebuild signal
 */
public record WatcherConfig(
    Duration pollInterval,
    Duration quietPeriod,
    Set<String> includedExtensions,
    Set<String> excludedDirectoryNames,
    int maxBatchSize
) {
    /**
     * Validates and defensively copies watcher settings.
     */
    public WatcherConfig {
        if (pollInterval == null || pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("pollInterval must be positive");
        }
        if (quietPeriod == null || quietPeriod.isZero() || quietPeriod.isNegative()) {
            throw new IllegalArgumentException("quietPeriod must be positive");
        }
        if (includedExtensions == null || includedExtensions.isEmpty()) {
            throw new IllegalArgumentException("includedExtensions must not be null or empty");
        }
        if (excludedDirectoryNames == null) {
            throw new IllegalArgumentException("excludedDirectoryNames must not be null");
        }
        if (maxBatchSize < 1) {
            throw new IllegalArgumentException("maxBatchSize must be at least 1");
        }

        pollInterval = Duration.ofNanos(pollInterval.toNanos());
        quietPeriod = Duration.ofNanos(quietPeriod.toNanos());
        includedExtensions = Set.copyOf(includedExtensions.stream()
            .map(extension -> Objects.requireNonNull(extension, "includedExtensions must not contain null"))
            .map(extension -> extension.toLowerCase(Locale.ROOT))
            .toList());
        excludedDirectoryNames = Set.copyOf(excludedDirectoryNames.stream()
            .map(directory -> Objects.requireNonNull(directory, "excludedDirectoryNames must not contain null"))
            .map(directory -> directory.toLowerCase(Locale.ROOT))
            .toList());
    }

    /**
     * Returns the source-watching defaults used by Triumph Reload.
     *
     * <p>Included extensions cover compilable sources plus the presentation and localisation
     * resources the classifier already treats as reloadable without a context rebuild. The Gradle
     * plugin does not pass its own extension list; the engine copies these defaults.</p>
     *
     * @return the default configuration
     */
    public static WatcherConfig defaults() {
        return new WatcherConfig(
            Duration.ofMillis(300),
            Duration.ofMillis(75),
            Set.of(
                "java", "groovy", "gsp", "gson",
                "properties", "yml", "yaml", "xml",
                "html", "htm", "ftlh", "ftl", "mustache", "peb", "css", "js",
                "png", "jpg", "jpeg", "gif", "svg", "ico",
                "woff", "woff2", "ttf", "map"
            ),
            Set.of("build", ".gradle", ".git", "out", "node_modules", "target", ".idea"),
            5000
        );
    }
}
