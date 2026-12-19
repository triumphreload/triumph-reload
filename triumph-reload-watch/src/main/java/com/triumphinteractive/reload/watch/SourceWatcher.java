package com.triumphinteractive.reload.watch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Watches source directories recursively and delivers debounced, filtered file changes.
 *
 * <p>This watcher deliberately observes source directories rather than compiled class directories.
 * Waiting for compiled output forces the developer to complete a whole build before reload work can
 * begin. Reporting changed sources lets a downstream compiler target only the affected source set.</p>
 *
 * <p>A watch-service overflow or an accumulated batch larger than the configured maximum is
 * represented by synthetic entries for every configured root. Consumers can detect this through
 * {@link WatchBatch#roots()} and elect to perform a full rebuild.</p>
 */
public final class SourceWatcher implements AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(SourceWatcher.class.getName());
    private static final Duration STOP_JOIN_TIMEOUT = Duration.ofSeconds(5);
    private static final long MINIMUM_POLL_NANOS = Duration.ofMillis(1).toNanos();
    private static final Set<String> BUILD_OUTPUT_NAMES = Set.of("build", "out", "target");

    private final Set<Path> roots;
    private final WatcherConfig config;
    private static final long RESOURCE_NANOS = Duration.ofMillis(15).toNanos();
    private final Predicate<Path> isolatedResource;
    private final Consumer<Path> speculativeHint;
    private final WatchBatchListener listener;
    private final LongSupplier nanoTicker;
    private final WatchPoller poller;
    private final DirectoryRegistrar directoryRegistrar;
    private final Object lifecycleLock = new Object();

    private boolean running;
    private boolean stopAfterDelivery;
    private WatchService watchService;
    private Thread watchThread;

    /**
     * Creates a watcher for the supplied source roots.
     *
     * @param roots existing source directories to watch recursively
     * @param config polling, filtering, and batching settings
     * @param listener recipient for non-empty debounced batches
     */
    public SourceWatcher(final Set<Path> roots, final WatcherConfig config, final WatchBatchListener listener) {
        this(roots, config, listener, System::nanoTime, null, null);
    }

    /**
     * Allows a lone presentation resource to settle in 15 ms when its file stamp stays unchanged.
     * Mixed batches and unreadable or empty files retain the configured quiet period.
     *
     * @param roots directories to watch
     * @param config polling, filtering and batching settings
     * @param listener batch recipient
     * @param isolatedResource selects independent resources eligible for shorter batching
     */
    public SourceWatcher(final Set<Path> roots, final WatcherConfig config, final WatchBatchListener listener,
                         final Predicate<Path> isolatedResource) {
        this(roots, config, listener, System::nanoTime, null, null, isolatedResource, null);
    }

    /**
     * Allows a lone presentation resource to settle in 15 ms and optionally notifies a read-only
     * speculative hint after 15 ms of single-file stability while retaining the full configured
     * quiet period before delivering non-resource batches.
     */
    public SourceWatcher(final Set<Path> roots, final WatcherConfig config, final WatchBatchListener listener,
                         final Predicate<Path> isolatedResource, final Consumer<Path> speculativeHint) {
        this(roots, config, listener, System::nanoTime, null, null, isolatedResource, speculativeHint);
    }

    /**
     * Test seam. A null poller uses {@link WatchService#poll(long, TimeUnit)}. A null registrar uses
     * recursive watch registration. The ticker must be monotonic for quiet-period measurement.
     */
    SourceWatcher(
        final Set<Path> roots,
        final WatcherConfig config,
        final WatchBatchListener listener,
        final LongSupplier nanoTicker,
        final WatchPoller poller,
        final DirectoryRegistrar directoryRegistrar
    ) {
        this(roots, config, listener, nanoTicker, poller, directoryRegistrar, ignored -> false, null);
    }

    SourceWatcher(final Set<Path> roots, final WatcherConfig config, final WatchBatchListener listener,
                  final LongSupplier nanoTicker, final WatchPoller poller, final DirectoryRegistrar directoryRegistrar,
                  final Predicate<Path> isolatedResource) {
        this(roots, config, listener, nanoTicker, poller, directoryRegistrar, isolatedResource, null);
    }

    SourceWatcher(final Set<Path> roots, final WatcherConfig config, final WatchBatchListener listener,
                  final LongSupplier nanoTicker, final WatchPoller poller, final DirectoryRegistrar directoryRegistrar,
                  final Predicate<Path> isolatedResource, final Consumer<Path> speculativeHint) {
        this.isolatedResource = Objects.requireNonNull(isolatedResource, "isolatedResource");
        this.speculativeHint = speculativeHint;
        if (roots == null || roots.isEmpty()) {
            throw new IllegalArgumentException("roots must not be null or empty");
        }
        final Set<Path> normalizedRoots = new LinkedHashSet<>();
        for (final Path root : roots) {
            normalizedRoots.add(Objects.requireNonNull(root, "roots must not contain null").toAbsolutePath().normalize());
        }
        this.roots = Set.copyOf(normalizedRoots);
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.listener = Objects.requireNonNull(listener, "listener must not be null");
        this.nanoTicker = Objects.requireNonNull(nanoTicker, "nanoTicker must not be null");
        this.poller = poller;
        this.directoryRegistrar = directoryRegistrar;
    }

    /**
     * Starts watching recursively. Calling this method while already running has no effect.
     */
    public void start() {
        synchronized (lifecycleLock) {
            if (running) {
                return;
            }
            final WatchService service = createWatchService();
            try {
                registerRoots(service);
            } catch (final IOException exception) {
                closeQuietly(service);
                throw new UncheckedIOException("Unable to register source roots", exception);
            }

            stopAfterDelivery = false;
            running = true;
            watchService = service;
            watchThread = Thread.ofPlatform()
                .daemon(true)
                .name("triumph-reload-source-watcher")
                .unstarted(() -> watchLoop(service));
            watchThread.start();
        }
    }

    /**
     * Stops watching and waits for the daemon thread for a bounded period. Repeated calls are safe.
     */
    public void stop() {
        final Thread thread = requestStopThread();
        joinThread(thread);

        synchronized (lifecycleLock) {
            if (watchThread == thread) {
                watchThread = null;
                watchService = null;
            }
        }
    }

    /**
     * Requests termination without waiting for the watcher thread. This is safe from inside batch
     * delivery and while the caller holds a lock that a pending batch may need.
     */
    public void requestStop() {
        requestStopThread();
    }

    private Thread requestStopThread() {
        final Thread thread;
        final WatchService service;
        synchronized (lifecycleLock) {
            if (!running) {
                return watchThread;
            }
            running = false;
            thread = watchThread;
            service = watchService;
        }

        closeQuietly(service);
        return thread;
    }

    /**
     * Returns whether this watcher is currently running.
     *
     * @return {@code true} when the watcher thread is active
     */
    public boolean isRunning() {
        synchronized (lifecycleLock) {
            return running;
        }
    }

    /**
     * Stops this watcher.
     */
    @Override
    public void close() {
        stop();
    }

    private WatchService createWatchService() {
        try {
            return FileSystems.getDefault().newWatchService();
        } catch (final IOException exception) {
            throw new UncheckedIOException("Unable to create a watch service", exception);
        }
    }

    private void registerRoots(final WatchService service) throws IOException {
        for (final Path root : roots) {
            registerRecursively(service, root);
        }
    }

    private void registerRecursively(final WatchService service, final Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(final Path directory, final BasicFileAttributes attributes)
                throws IOException {
                if (hasExcludedDirectory(directory)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                directory.register(
                    service,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE
                );
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void watchLoop(final WatchService service) {
        final Map<Path, WatchedFile> pending = new LinkedHashMap<>();
        final EventMark mark = new EventMark();
        ResourceStamp candidate = null;
        ResourceStamp hintCandidate = null;
        boolean hintFired = false;
        final long quiet = config.quietPeriod().toNanos();
        try {
            while (isRunning()) {
                final boolean shortWait = candidate != null || (hintCandidate != null && !hintFired);
                final WatchKey key = poll(service, nextPollTimeoutNanos(mark.nanos,
                    shortWait ? RESOURCE_NANOS : quiet));
                if (key != null) {
                    final Long previous = mark.nanos;
                    processKey(service, key, pending, mark);
                    if (!Objects.equals(previous, mark.nanos) || pending.size() != 1) {
                        candidate = quiet > RESOURCE_NANOS ? isolatedStamp(pending) : null;
                        if (candidate == null && !hintFired && speculativeHint != null && quiet > RESOURCE_NANOS) {
                            hintCandidate = singleFileStamp(pending);
                        } else {
                            hintCandidate = null;
                        }
                    }
                }
                if (mark.nanos == null) {
                    continue;
                }
                final long elapsed = nanoTicker.getAsLong() - mark.nanos;
                if (elapsed < quiet) {
                    if (candidate != null) {
                        if (key != null || elapsed < RESOURCE_NANOS) {
                            continue;
                        }
                        if (!candidate.equals(isolatedStamp(pending))) {
                            candidate = null;
                            continue;
                        }
                    } else {
                        if (hintCandidate != null && !hintFired && key == null && elapsed >= RESOURCE_NANOS) {
                            hintFired = true;
                            if (hintCandidate.equals(singleFileStamp(pending))) {
                                fireSpeculativeHint(hintCandidate.path());
                            }
                            hintCandidate = null;
                        }
                        continue;
                    }
                }
                candidate = null;
                hintCandidate = null;
                hintFired = false;
                deliver(pending, mark.instant);
                pending.clear();
                mark.clear();
                if (stopAfterDelivery) {
                    break;
                }
            }
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (final java.nio.file.ClosedWatchServiceException ignored) {
            // Closing the service is the normal mechanism used by stop().
        } finally {
            closeQuietly(service);
            synchronized (lifecycleLock) {
                if (watchThread == Thread.currentThread()) {
                    running = false;
                    stopAfterDelivery = false;
                    watchService = null;
                    watchThread = null;
                }
            }
        }
    }

    private WatchKey poll(final WatchService service, final long timeoutNanos) throws InterruptedException {
        if (poller != null) {
            return poller.poll(service, timeoutNanos);
        }
        return service.poll(timeoutNanos, TimeUnit.NANOSECONDS);
    }

    private long nextPollTimeoutNanos(final Long lastEventNanos, final long quiet) {
        return pollTimeoutNanos(
            config.pollInterval().toNanos(),
            quiet,
            lastEventNanos,
            nanoTicker.getAsLong());
    }

    /**
     * Poll timeout while a batch is pending: the lesser of the poll interval and the remaining quiet
     * time, never below one millisecond. With no pending event the full poll interval is used.
     */
    static long pollTimeoutNanos(
        final long pollNanos,
        final long quietNanos,
        final Long lastEventNanos,
        final long nowNanos
    ) {
        if (lastEventNanos == null) {
            return pollNanos;
        }
        final long remaining = quietNanos - (nowNanos - lastEventNanos);
        if (remaining <= MINIMUM_POLL_NANOS) {
            return MINIMUM_POLL_NANOS;
        }
        return Math.min(pollNanos, remaining);
    }

    private void processKey(
        final WatchService service,
        final WatchKey key,
        final Map<Path, WatchedFile> pending,
        final EventMark mark
    ) {
        final Path directory = (Path) key.watchable();
        for (final WatchEvent<?> event : key.pollEvents()) {
            final Instant detectedAt = Instant.now();
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                flagFullRebuild(pending, detectedAt);
                markEvent(mark, detectedAt);
                continue;
            }

            final Path changedPath = directory.resolve((Path) event.context()).toAbsolutePath().normalize();
            if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(changedPath)
                && !hasExcludedDirectory(changedPath)) {
                try {
                    registerCreatedDirectory(service, changedPath);
                    recordExistingIncludedFiles(changedPath, pending, detectedAt);
                    markEvent(mark, detectedAt);
                } catch (final IOException exception) {
                    LOGGER.log(System.Logger.Level.WARNING, "Unable to register created source directory " + changedPath, exception);
                    flagFullRebuild(pending, detectedAt);
                    // A failed registration is itself an event. Without this mark, root markers from
                    // the first event can never become eligible for delivery.
                    markEvent(mark, detectedAt);
                }
            }
            if (!isIncluded(changedPath)) {
                continue;
            }
            recordChange(pending, changedPath, kindFor(event.kind()), detectedAt);
            if (pending.size() > config.maxBatchSize()) {
                flagFullRebuild(pending, detectedAt);
            }
            markEvent(mark, detectedAt);
        }
        if (!key.reset()) {
            final Instant invalidatedAt = Instant.now();
            flagFullRebuild(pending, invalidatedAt);
            markEvent(mark, invalidatedAt);
            if (roots.contains(directory)) {
                stopAfterDelivery = true;
            }
        }
    }

    private void registerCreatedDirectory(final WatchService service, final Path directory) throws IOException {
        if (directoryRegistrar != null) {
            directoryRegistrar.register(service, directory);
            return;
        }
        registerRecursively(service, directory);
    }

    private void markEvent(final EventMark mark, final Instant detectedAt) {
        mark.mark(detectedAt, nanoTicker.getAsLong());
    }

    private void recordExistingIncludedFiles(
        final Path root,
        final Map<Path, WatchedFile> pending,
        final Instant detectedAt
    ) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(final Path directory, final BasicFileAttributes attributes) {
                return hasExcludedDirectory(directory) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes) {
                if (isIncluded(file)) {
                    recordChange(pending, file, WatchEventKind.CREATED, detectedAt);
                }
                return pending.size() > config.maxBatchSize() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
        });
        if (pending.size() > config.maxBatchSize()) {
            flagFullRebuild(pending, detectedAt);
        }
    }

    private record ResourceStamp(Path path, long size, java.nio.file.attribute.FileTime modified, Object fileKey) { }

    private ResourceStamp isolatedStamp(final Map<Path, WatchedFile> pending) {
        final ResourceStamp stamp = singleFileStamp(pending);
        if (stamp == null) {
            return null;
        }
        try {
            return isolatedResource.test(stamp.path()) ? stamp : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private ResourceStamp singleFileStamp(final Map<Path, WatchedFile> pending) {
        if (pending.size() != 1) {
            return null;
        }
        final WatchedFile event = pending.values().iterator().next();
        final Path path = event.path();
        if (event.kind() == WatchEventKind.DELETED || roots.contains(path)) {
            return null;
        }
        try {
            final var attrs = Files.readAttributes(path, BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && attrs.size() > 0 && Files.isReadable(path)
                ? new ResourceStamp(path, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()) : null;
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private void fireSpeculativeHint(final Path path) {
        if (speculativeHint == null) {
            return;
        }
        try {
            speculativeHint.accept(path);
        } catch (final Throwable exception) {
            LOGGER.log(System.Logger.Level.DEBUG, "Speculative watcher hint failed for " + path, exception);
        }
    }

    private void deliver(final Map<Path, WatchedFile> pending, final Instant quietSince) {
        if (pending.isEmpty()) {
            return;
        }
        try {
            listener.onBatch(new WatchBatch(List.copyOf(pending.values()), quietSince));
        } catch (final Throwable exception) {
            LOGGER.log(System.Logger.Level.ERROR, "Source watcher listener failed", exception);
        }
    }

    private void flagFullRebuild(final Map<Path, WatchedFile> pending, final Instant detectedAt) {
        pending.clear();
        for (final Path root : roots) {
            pending.put(root, new WatchedFile(root, WatchEventKind.MODIFIED, detectedAt));
        }
    }

    private void recordChange(
        final Map<Path, WatchedFile> pending,
        final Path path,
        final WatchEventKind kind,
        final Instant detectedAt
    ) {
        pending.merge(path, new WatchedFile(path, kind, detectedAt), (existing, incoming) -> new WatchedFile(
            path,
            finalKind(path, existing.kind(), incoming.kind()),
            incoming.detectedAt()
        ));
    }

    private WatchEventKind finalKind(final Path path, final WatchEventKind existing, final WatchEventKind incoming) {
        if (!Files.exists(path)) {
            return WatchEventKind.DELETED;
        }
        if (existing == WatchEventKind.DELETED) {
            return incoming;
        }
        return significance(existing) >= significance(incoming) ? existing : incoming;
    }

    private WatchEventKind kindFor(final WatchEvent.Kind<?> kind) {
        if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
            return WatchEventKind.CREATED;
        }
        if (kind == StandardWatchEventKinds.ENTRY_DELETE) {
            return WatchEventKind.DELETED;
        }
        return WatchEventKind.MODIFIED;
    }

    private int significance(final WatchEventKind kind) {
        return switch (kind) {
            case DELETED -> 3;
            case CREATED -> 2;
            case MODIFIED -> 1;
        };
    }

    private boolean isIncluded(final Path path) {
        if (hasExcludedDirectory(path)) {
            return false;
        }
        final Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        final String name = fileName.toString();
        final int separator = name.lastIndexOf('.');
        return separator >= 0 && separator < name.length() - 1
            && config.includedExtensions().contains(name.substring(separator + 1).toLowerCase(Locale.ROOT));
    }

    private boolean hasExcludedDirectory(final Path path) {
        final Path normalized = path.toAbsolutePath().normalize();
        final Path owningRoot = roots.stream()
            .filter(normalized::startsWith)
            .max(java.util.Comparator.comparingInt(Path::getNameCount))
            .orElse(null);
        if (owningRoot == null) {
            return false;
        }
        return isExcludedUnderRoot(owningRoot, normalized, config);
    }

    /**
     * Applies the watcher's exclusion rule to {@code path} relative to its owning watched root, so
     * rescans (for example after a watch overflow) cover exactly the files that normal watching covers.
     *
     * @param owningRoot the watched root containing {@code path}
     * @param path a path under {@code owningRoot}
     * @param config the watcher configuration supplying excluded directory names
     * @return true when a directory segment between the root and the path is excluded
     */
    public static boolean isExcludedUnderRoot(final Path owningRoot, final Path path, final WatcherConfig config) {
        final Path root = owningRoot.toAbsolutePath().normalize();
        final Path normalized = path.toAbsolutePath().normalize();
        boolean inSourceTree = watchedRootIsSourceTree(root);
        for (final Path segment : root.relativize(normalized)) {
            final String name = segment.toString().toLowerCase(Locale.ROOT);
            if (config.excludedDirectoryNames().contains(name) && !(isBuildOutputName(name) && inSourceTree)) {
                return true;
            }
            if (isSourceTreeMarker(name)) {
                inSourceTree = true;
            }
        }
        return false;
    }

    /**
     * Real build output sits beside a source tree ({@code build}, {@code out}, {@code target}).
     * The same names under {@code src} or {@code grails-app} are packages such as {@code com.acme.build}.
     * Ancestors of the watched root are ignored so a temp directory under a folder named {@code src}
     * does not disable output exclusion.
     */
    private static boolean watchedRootIsSourceTree(final Path root) {
        final int count = root.getNameCount();
        if (count == 0) {
            return false;
        }
        final String last = lower(root.getName(count - 1));
        if (isSourceTreeMarker(last)) {
            return true;
        }
        if (count >= 2) {
            final String parent = lower(root.getName(count - 2));
            if ("grails-app".equals(parent)
                || ("src".equals(parent) && ("main".equals(last) || "test".equals(last) || isMainSourceDir(last)))) {
                return true;
            }
        }
        return count >= 3 && "src".equals(lower(root.getName(count - 3))) && isMainSourceDir(last);
    }

    private static boolean isBuildOutputName(final String name) {
        return BUILD_OUTPUT_NAMES.contains(name);
    }

    private static boolean isSourceTreeMarker(final String name) {
        return "src".equals(name) || "grails-app".equals(name);
    }

    private static boolean isMainSourceDir(final String name) {
        return "java".equals(name) || "groovy".equals(name) || "kotlin".equals(name)
            || "resources".equals(name) || "webapp".equals(name);
    }

    private static String lower(final Path segment) {
        return segment.toString().toLowerCase(Locale.ROOT);
    }

    private void joinThread(final Thread thread) {
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(STOP_JOIN_TIMEOUT.toMillis());
            if (thread.isAlive()) {
                thread.interrupt();
            }
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeQuietly(final WatchService service) {
        if (service == null) {
            return;
        }
        try {
            service.close();
        } catch (final IOException exception) {
            LOGGER.log(System.Logger.Level.WARNING, "Unable to close source watch service", exception);
        }
    }

    private static final class EventMark {
        private Instant instant;
        private Long nanos;

        private void mark(final Instant detectedAt, final long detectedNanos) {
            instant = detectedAt;
            nanos = detectedNanos;
        }

        private void clear() {
            instant = null;
            nanos = null;
        }
    }
}

/**
 * Replaces {@link WatchService#poll(long, TimeUnit)} in tests so debounce deadlines are asserted
 * without waiting on the operating-system watch service.
 */
@FunctionalInterface
interface WatchPoller {
    WatchKey poll(WatchService service, long timeoutNanos) throws InterruptedException;
}

/**
 * Replaces recursive registration of a newly created directory so tests can inject an
 * {@link IOException} without depending on filesystem permissions.
 */
@FunctionalInterface
interface DirectoryRegistrar {
    void register(WatchService service, Path directory) throws IOException;
}
