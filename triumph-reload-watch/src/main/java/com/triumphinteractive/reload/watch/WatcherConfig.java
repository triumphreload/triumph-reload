package com.triumphinteractive.reload.watch;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Configuration for polling, filtering, and batching source file changes.
 *
 * @param pollInterval the maximum wait before checking the watch service again
 * @param quietPeriod the event-free period required before a batch is delivered
 * @param includedExtensions lower-case source and resource extensions to report, without dots
 * @param excludedDirectoryNames directory names to skip recursively
 * @param maxBatchSize the maximum number of individual changes before a full rebuild signal
 * @param maxWait the longest a pending batch waits for a quiet period before it is delivered anyway
 */
public record WatcherConfig(
    Duration pollInterval,
    Duration quietPeriod,
    Set<String> includedExtensions,
    Set<String> excludedDirectoryNames,
    int maxBatchSize,
    Duration maxWait
) {
    /** The default {@link #maxWait()} is this many quiet periods. */
    public static final int DEFAULT_MAX_WAIT_QUIET_PERIODS = 10;
    /** System property with extensions to watch in addition to the defaults, separated by commas. */
    public static final String ADDITIONAL_EXTENSIONS = "triumph.reload.additionalWatchedExtensions";
    private static final Pattern EXTENSION = Pattern.compile("[\\p{L}\\p{N}_+#~-]+");
    /** Triumph can't compile or load these, so a reload would report success without applying the change. */
    private static final Set<String> NOT_RELOADABLE = Set.of("kt", "kts", "scala", "class", "jar");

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
        if (maxWait == null || maxWait.compareTo(quietPeriod) < 0) {
            throw new IllegalArgumentException("maxWait must not be shorter than quietPeriod");
        }

        pollInterval = Duration.ofNanos(pollInterval.toNanos());
        quietPeriod = Duration.ofNanos(quietPeriod.toNanos());
        maxWait = Duration.ofNanos(maxWait.toNanos());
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
     * Creates settings whose {@link #maxWait()} is {@value #DEFAULT_MAX_WAIT_QUIET_PERIODS} quiet periods.
     *
     * <p>A file that is rewritten more often than the quiet period, for example by a generator or a
     * tool that saves continuously, would otherwise hold back its batch, and every other change in it,
     * for as long as the rewriting goes on.</p>
     */
    public WatcherConfig(
        final Duration pollInterval,
        final Duration quietPeriod,
        final Set<String> includedExtensions,
        final Set<String> excludedDirectoryNames,
        final int maxBatchSize
    ) {
        this(pollInterval, quietPeriod, includedExtensions, excludedDirectoryNames, maxBatchSize,
            defaultMaxWait(quietPeriod));
    }

    /** Null and non-positive quiet periods are rejected by the canonical constructor, with their own message. */
    private static Duration defaultMaxWait(final Duration quietPeriod) {
        if (quietPeriod == null || quietPeriod.isZero() || quietPeriod.isNegative()) {
            return quietPeriod;
        }
        try {
            return quietPeriod.multipliedBy(DEFAULT_MAX_WAIT_QUIET_PERIODS);
        } catch (final ArithmeticException overflow) {
            return quietPeriod;
        }
    }

    /**
     * Returns the source-watching defaults used by Triumph Reload.
     *
     * <p>Included extensions cover compilable sources plus the presentation and localisation
     * resources the classifier already treats as reloadable without a context rebuild. The Gradle
     * plugin passes only extensions that the build adds to these defaults.</p>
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

    /**
     * Returns a copy that also watches the given extensions.
     *
     * @param extensions extensions in any case, with or without a leading dot
     * @return this configuration when there is nothing to add
     * @throws IllegalArgumentException when an extension can't be watched
     */
    public WatcherConfig withAdditionalExtensions(final Collection<String> extensions) {
        final Set<String> added = normalizeExtensions(extensions);
        if (includedExtensions.containsAll(added)) {
            return this;
        }
        final Set<String> all = new LinkedHashSet<>(includedExtensions);
        all.addAll(added);
        return new WatcherConfig(pollInterval, quietPeriod, all, excludedDirectoryNames, maxBatchSize, maxWait);
    }

    /**
     * Reads the additional extensions from {@link #ADDITIONAL_EXTENSIONS}.
     *
     * @return normalized extensions, empty when the property is absent
     * @throws IllegalArgumentException when an extension can't be watched
     */
    public static Set<String> configuredAdditionalExtensions() {
        final String configured = System.getProperty(ADDITIONAL_EXTENSIONS, "");
        try {
            return normalizeExtensions(List.of(configured.split(",")));
        } catch (final IllegalArgumentException invalid) {
            throw new IllegalArgumentException(ADDITIONAL_EXTENSIONS + ": " + invalid.getMessage(), invalid);
        }
    }

    /**
     * Normalizes extensions to lower case without a leading dot, and leaves out blank ones.
     *
     * @param extensions extensions in any case, with or without a leading dot
     * @return immutable extensions
     * @throws IllegalArgumentException when an extension can't be watched
     */
    public static Set<String> normalizeExtensions(final Collection<String> extensions) {
        final Set<String> normalized = new LinkedHashSet<>();
        for (final String extension : Objects.requireNonNull(extensions, "extensions")) {
            final String trimmed = Objects.requireNonNull(extension, "extensions must not contain null").trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            final String name = (trimmed.startsWith(".") ? trimmed.substring(1) : trimmed).toLowerCase(Locale.ROOT);
            if (!EXTENSION.matcher(name).matches()) {
                throw new IllegalArgumentException("'" + trimmed + "' is not a file extension. Use the part after "
                    + "the last dot of the file name, such as json");
            }
            if (NOT_RELOADABLE.contains(name)) {
                throw new IllegalArgumentException("Triumph Reload can't watch ." + name + " files, because it only "
                    + "compiles Java and Groovy. Restart the application after such a change");
            }
            normalized.add(name);
        }
        return Set.copyOf(normalized);
    }
}
