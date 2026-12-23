package com.triumphinteractive.reload.watch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
import com.triumphinteractive.reload.core.DirectoryLinks;
import com.triumphinteractive.reload.core.FatalErrors;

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
 *
 * <p>A batch is delivered once no event arrived for the quiet period. A file that is rewritten more often
 * than that would hold its batch back for as long as the rewriting goes on, so a batch is also delivered
 * once its first event is {@link WatcherConfig#maxWait()} old. Later events start the next batch.</p>
 *
 * <p>A root that does not exist yet, or that disappears while it is watched, never ends the watching of the
 * others. The watcher looks for it once per poll interval and reports its files as created when it is there.
 * A watched directory that disappears is represented by an entry for the directory itself, because the
 * events of the files inside it may be lost. The same entry is added for a root that was lost and is back.</p>
 *
 * <p>A root that is replaced between two looks is recognized by its identity, not by its absence. After an
 * overflow the watched directories are compared with the file system, because the events that announce new
 * directories may be among the lost ones. A directory that cannot be watched yet is tried again once per poll
 * interval, and is represented by an entry for itself when that succeeds. Symbolic links and Windows junctions
 * are never followed.</p>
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
    private WatchService watchService;
    private Thread watchThread;

    /**
     * Creates a watcher for the supplied source roots.
     *
     * @param roots source directories to watch recursively; one that does not exist is watched once it is created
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
     * Test seam. A null poller uses {@link WatchService#poll(long, TimeUnit)}. A null registrar injects no
     * registration failures. The ticker must be monotonic for quiet-period measurement.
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
            final Registrations registrations = new Registrations(service, nanoTicker.getAsLong());
            try {
                registerRoots(registrations);
            } catch (final IOException exception) {
                closeQuietly(service);
                throw new UncheckedIOException("Unable to register source roots", exception);
            } catch (final RuntimeException | Error failure) {
                closeQuietly(service);
                throw failure;
            }

            running = true;
            watchService = service;
            watchThread = Thread.ofPlatform()
                .daemon(true)
                .name("triumph-reload-source-watcher")
                .unstarted(() -> watchLoop(registrations));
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

    private void registerRoots(final Registrations registrations) throws IOException {
        for (final Path root : roots) {
            if (isWatchableRoot(root)) {
                try {
                    registerRecursively(registrations, root);
                    continue;
                } catch (final IOException failure) {
                    if (isWatchableRoot(root)) {
                        throw failure;
                    }
                    // Another process deleted the root in the meantime.
                    registrations.forget(root);
                }
            }
            registrations.missingRoots.add(root);
            if (isLink(root)) {
                LOGGER.log(System.Logger.Level.WARNING, "[triumph] the source root " + root
                    + " is a symbolic link or junction and is not watched; configure the directory it points to");
            } else {
                LOGGER.log(System.Logger.Level.DEBUG,
                    "The source root " + root + " does not exist yet; it is watched once it is created");
            }
        }
    }

    /** A root that is a link stays unwatched, as the walk does not follow it. */
    private static boolean isWatchableRoot(final Path root) {
        return isPlainDirectory(root);
    }

    private static boolean isPlainDirectory(final Path directory) {
        return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && !isLink(directory);
    }

    /** What cannot be inspected is not known to be a link. Watching it then fails, or finds an ordinary directory. */
    private static boolean isLink(final Path path) {
        try {
            return DirectoryLinks.isLink(path);
        } catch (final IOException unavailable) {
            return false;
        }
    }

    /** Watches a whole tree, or fails. */
    private void registerRecursively(final Registrations registrations, final Path root) throws IOException {
        Files.walkFileTree(root, new RegisteringVisitor(registrations, false));
    }

    /**
     * Brings the watched directories of a tree in line with the file system. Directories that cannot be watched
     * are kept for a later attempt.
     *
     * @return the visitor with what changed
     */
    private RegisteringVisitor registerAvailable(final Registrations registrations, final Path start) {
        final RegisteringVisitor visitor = new RegisteringVisitor(registrations, true);
        try {
            Files.walkFileTree(start, visitor);
        } catch (final IOException failure) {
            visitor.postpone(start, failure);
        }
        for (final Path directory : List.copyOf(registrations.directories.keySet())) {
            // The events of a directory that was moved away would still arrive under its old path.
            if (directory.startsWith(start) && !visitor.visited.contains(directory) && !isPlainDirectory(directory)) {
                registrations.forget(directory);
            }
        }
        return visitor;
    }

    /** Registers the directories of a tree that are not registered yet, or that replaced a registered one. */
    private final class RegisteringVisitor extends SimpleFileVisitor<Path> {
        private final Registrations registrations;
        private final boolean postponeFailures;
        private final Set<Path> visited = new LinkedHashSet<>();
        private boolean added;
        private boolean postponed;

        private RegisteringVisitor(final Registrations registrations, final boolean postponeFailures) {
            this.registrations = registrations;
            this.postponeFailures = postponeFailures;
        }

        @Override
        public FileVisitResult preVisitDirectory(final Path directory, final BasicFileAttributes attributes)
            throws IOException {
            if (hasExcludedDirectory(directory)) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            try {
                if (DirectoryLinks.isLink(directory, attributes)) {
                    reportLink(directory);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                visited.add(directory);
                if (registrations.isCurrent(directory, attributes)) {
                    return FileVisitResult.CONTINUE;
                }
                if (registrations.directories.containsKey(directory)) {
                    registrations.forget(directory);
                }
                if (postponeFailures && directoryRegistrar != null) {
                    directoryRegistrar.register(registrations.service, directory);
                }
                registrations.register(directory, attributes);
                added = true;
                return FileVisitResult.CONTINUE;
            } catch (final IOException failure) {
                failed(directory, failure);
                return FileVisitResult.SKIP_SUBTREE;
            }
        }

        @Override
        public FileVisitResult visitFileFailed(final Path path, final IOException failure) throws IOException {
            // The walk opens a directory before it asks whether to enter it.
            if (hasExcludedDirectory(path)) {
                return FileVisitResult.CONTINUE;
            }
            if (isLink(path)) {
                reportLink(path);
                return FileVisitResult.CONTINUE;
            }
            failed(path, failure);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(final Path directory, final IOException failure) throws IOException {
            if (failure != null) {
                failed(directory, failure);
            }
            return FileVisitResult.CONTINUE;
        }

        private void failed(final Path path, final IOException failure) throws IOException {
            if (!postponeFailures) {
                throw failure;
            }
            postpone(path, failure);
        }

        private void postpone(final Path path, final IOException failure) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            postponed = true;
            registrations.unwatched.add(path);
            if (registrations.reportedDirectories.add(path)) {
                LOGGER.log(System.Logger.Level.WARNING,
                    "[triumph] the source directory " + path + " cannot be watched yet; trying again", failure);
            }
        }

        private void reportLink(final Path link) {
            if (registrations.reportedDirectories.add(link)) {
                LOGGER.log(System.Logger.Level.WARNING, "[triumph] " + link
                    + " is a symbolic link or junction and is not watched; configure the directory it points to "
                    + "as a source root of its own");
            }
        }
    }

    private void watchLoop(final Registrations registrations) {
        final WatchService service = registrations.service;
        final Map<Path, WatchedFile> pending = new LinkedHashMap<>();
        final EventMark mark = new EventMark();
        ResourceStamp candidate = null;
        ResourceStamp hintCandidate = null;
        boolean hintFired = false;
        final long quiet = config.quietPeriod().toNanos();
        final long maxWait = config.maxWait().toNanos();
        try {
            while (isRunning()) {
                final boolean shortWait = candidate != null || (hintCandidate != null && !hintFired);
                final WatchKey key = poll(service, nextPollTimeoutNanos(mark,
                    shortWait ? RESOURCE_NANOS : quiet, maxWait));
                final Long previous = mark.nanos;
                if (key != null) {
                    processKey(registrations, key, pending, mark);
                }
                final boolean rootsChanged = checkRoots(registrations, pending, mark);
                if (key != null || rootsChanged) {
                    if (rootsChanged || !Objects.equals(previous, mark.nanos) || pending.size() != 1) {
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
                final long now = nanoTicker.getAsLong();
                final long elapsed = now - mark.nanos;
                // Events that never leave a quiet period must not hold the batch back for ever.
                final boolean overdue = now - mark.firstNanos >= maxWait;
                if (elapsed < quiet && !overdue) {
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
                if (registrations.repairNeeded) {
                    repairRegistrations(registrations, pending);
                }
                deliver(pending, mark.instant);
                pending.clear();
                mark.clear();
            }
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (final java.nio.file.ClosedWatchServiceException ignored) {
            // Closing the service is the normal mechanism used by stop().
        } catch (final RuntimeException | Error failure) {
            LOGGER.log(System.Logger.Level.ERROR,
                "[triumph] source watching stopped; restart the application to reload further changes", failure);
            FatalErrors.rethrow(failure);
        } finally {
            closeQuietly(service);
            synchronized (lifecycleLock) {
                if (watchThread == Thread.currentThread()) {
                    running = false;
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

    private long nextPollTimeoutNanos(final EventMark mark, final long quiet, final long maxWait) {
        final long now = nanoTicker.getAsLong();
        final long timeout = pollTimeoutNanos(config.pollInterval().toNanos(), quiet, mark.nanos, now);
        if (mark.firstNanos == null) {
            return timeout;
        }
        // Wake up when the batch reaches its longest wait, even if the quiet period would end later.
        return Math.max(MINIMUM_POLL_NANOS, Math.min(timeout, maxWait - (now - mark.firstNanos)));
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

    /**
     * Looks for roots that came, went or were replaced, and tries again to watch the directories that could not
     * be watched, at most once per poll interval.
     *
     * <p>Nothing watches the parent of a root, and moving a root away leaves its keys valid, so only a look at
     * the file system shows such a change. A root that was replaced since the last look was never seen missing.</p>
     *
     * @return whether the batch changed
     */
    private boolean checkRoots(
        final Registrations registrations,
        final Map<Path, WatchedFile> pending,
        final EventMark mark
    ) {
        final long now = nanoTicker.getAsLong();
        if (now - registrations.lastRootCheck < config.pollInterval().toNanos()) {
            return false;
        }
        registrations.lastRootCheck = now;
        boolean changed = false;
        for (final Path root : roots) {
            final boolean present = isWatchableRoot(root);
            if (registrations.missingRoots.contains(root)) {
                changed |= present && watchReturnedRoot(registrations, root, pending, mark);
            } else if (!present || registrations.isReplaced(root)) {
                loseDirectory(registrations, root, pending, mark);
                changed = true;
            }
        }
        for (final Path directory : List.copyOf(registrations.unwatched)) {
            changed |= retryDirectory(registrations, directory, pending, mark);
        }
        return changed;
    }

    private boolean retryDirectory(
        final Registrations registrations,
        final Path directory,
        final Map<Path, WatchedFile> pending,
        final EventMark mark
    ) {
        registrations.unwatched.remove(directory);
        final Instant detectedAt = Instant.now();
        if (!isPlainDirectory(directory) || !registerAvailable(registrations, directory).added) {
            return false;
        }
        // Whatever changed in it while it was not watched can only be found by comparing the directory.
        recordChange(pending, directory, WatchEventKind.MODIFIED, detectedAt);
        findRegisteredRoots(registrations, pending, detectedAt);
        markEvent(mark, detectedAt);
        LOGGER.log(System.Logger.Level.INFO, "[triumph] watching the source directory " + directory + " now");
        return true;
    }

    /**
     * Finds the directories whose events an overflow discarded. The batch that is about to be delivered asks for
     * a comparison of every root, so watching them first leaves no gap.
     */
    private void repairRegistrations(final Registrations registrations, final Map<Path, WatchedFile> pending) {
        registrations.repairNeeded = false;
        for (final Path root : roots) {
            if (!registrations.missingRoots.contains(root) && isWatchableRoot(root)) {
                registerAvailable(registrations, root);
            }
        }
        findRegisteredRoots(registrations, pending, Instant.now());
    }

    /** A missing root inside a watched directory is registered together with it. */
    private void findRegisteredRoots(
        final Registrations registrations,
        final Map<Path, WatchedFile> pending,
        final Instant detectedAt
    ) {
        for (final Path root : List.copyOf(registrations.missingRoots)) {
            if (registrations.directories.containsKey(root)) {
                rootFound(registrations, root, pending, detectedAt);
            }
        }
    }

    private boolean watchReturnedRoot(
        final Registrations registrations,
        final Path root,
        final Map<Path, WatchedFile> pending,
        final EventMark mark
    ) {
        final Instant detectedAt = Instant.now();
        try {
            // Watch first. A file that is written in between is then reported twice instead of not at all.
            registerRecursively(registrations, root);
            recordExistingIncludedFiles(root, pending, detectedAt);
        } catch (final IOException failure) {
            // A build or checkout may still be writing the directory. The next look tries again.
            if (isWatchableRoot(root) && registrations.reportedRoots.add(root)) {
                LOGGER.log(System.Logger.Level.WARNING,
                    "[triumph] the source root " + root + " cannot be watched yet; trying again", failure);
            }
            return false;
        }
        rootFound(registrations, root, pending, detectedAt);
        markEvent(mark, detectedAt);
        return true;
    }

    private void rootFound(
        final Registrations registrations,
        final Path root,
        final Map<Path, WatchedFile> pending,
        final Instant detectedAt
    ) {
        registrations.missingRoots.remove(root);
        registrations.reportedRoots.remove(root);
        if (registrations.lostRoots.remove(root)) {
            // Files that did not return can only be found by comparing the whole root.
            recordChange(pending, root, WatchEventKind.MODIFIED, detectedAt);
        }
        LOGGER.log(System.Logger.Level.INFO, "[triumph] watching the source root " + root + " now");
    }

    /** Reports a watched directory that was deleted or moved, and watches it again if it is already back. */
    private void loseDirectory(
        final Registrations registrations,
        final Path directory,
        final Map<Path, WatchedFile> pending,
        final EventMark mark
    ) {
        final Instant detectedAt = Instant.now();
        registrations.forget(directory);
        // A recursive delete loses the inner directories first. The outer one stands for them now.
        pending.keySet().removeIf(path -> path.startsWith(directory) && !roots.contains(path) && !isIncluded(path));
        recordChange(pending, directory, WatchEventKind.DELETED, detectedAt);
        markEvent(mark, detectedAt);
        if (roots.contains(directory)) {
            registrations.missingRoots.add(directory);
            if (registrations.lostRoots.add(directory)) {
                LOGGER.log(System.Logger.Level.WARNING, "[triumph] the source root " + directory
                    + " is gone. The other source roots are still watched, and this one is watched again when "
                    + "it is back.");
            }
            if (isWatchableRoot(directory)) {
                watchReturnedRoot(registrations, directory, pending, mark);
            }
        } else if (isPlainDirectory(directory)) {
            watchCreatedDirectory(registrations, directory, pending, mark, detectedAt);
        }
    }

    private void watchCreatedDirectory(
        final Registrations registrations,
        final Path directory,
        final Map<Path, WatchedFile> pending,
        final EventMark mark,
        final Instant detectedAt
    ) {
        final boolean postponed = registerAvailable(registrations, directory).postponed;
        findRegisteredRoots(registrations, pending, detectedAt);
        if (postponed) {
            flagFullRebuild(pending, detectedAt);
        } else {
            try {
                recordExistingIncludedFiles(directory, pending, detectedAt);
            } catch (final IOException exception) {
                LOGGER.log(System.Logger.Level.WARNING,
                    "Unable to read the created source directory " + directory, exception);
                flagFullRebuild(pending, detectedAt);
            }
        }
        // A failed registration is itself an event. Without this mark, root markers from the first event can
        // never become eligible for delivery.
        markEvent(mark, detectedAt);
    }

    private void processKey(
        final Registrations registrations,
        final WatchKey key,
        final Map<Path, WatchedFile> pending,
        final EventMark mark
    ) {
        final Path directory = (Path) key.watchable();
        for (final WatchEvent<?> event : key.pollEvents()) {
            final Instant detectedAt = Instant.now();
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                registrations.repairNeeded = true;
                flagFullRebuild(pending, detectedAt);
                markEvent(mark, detectedAt);
                continue;
            }

            final Path changedPath = directory.resolve((Path) event.context()).toAbsolutePath().normalize();
            if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && isPlainDirectory(changedPath)
                && !hasExcludedDirectory(changedPath)) {
                watchCreatedDirectory(registrations, changedPath, pending, mark, detectedAt);
            } else if (event.kind() == StandardWatchEventKinds.ENTRY_DELETE
                && registrations.directories.containsKey(changedPath)) {
                // Moving a directory away keeps its key valid, so this event is the only sign of it.
                loseDirectory(registrations, changedPath, pending, mark);
                continue;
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
        // The key of a directory that was already reported as lost, or replaced, says nothing new.
        if (!key.reset() && registrations.isRegisteredWith(directory, key)) {
            loseDirectory(registrations, directory, pending, mark);
        }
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
            public FileVisitResult preVisitDirectory(final Path directory, final BasicFileAttributes attributes)
                throws IOException {
                return hasExcludedDirectory(directory) || DirectoryLinks.isLink(directory, attributes)
                    ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(final Path path, final IOException failure) throws IOException {
                if (hasExcludedDirectory(path) || isLink(path)) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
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
            FatalErrors.rethrow(exception);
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
            FatalErrors.rethrow(exception);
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

    /** What one watch loop registered. The starting thread fills it, and afterwards only the loop uses it. */
    private static final class Registrations {
        private final WatchService service;
        private final Map<Path, Registration> directories = new LinkedHashMap<>();
        /** Roots that are not there now. */
        private final Set<Path> missingRoots = new LinkedHashSet<>();
        /** Missing roots that were watched before. */
        private final Set<Path> lostRoots = new LinkedHashSet<>();
        private final Set<Path> reportedRoots = new LinkedHashSet<>();
        /** Directories that could not be watched and are tried again. */
        private final Set<Path> unwatched = new LinkedHashSet<>();
        private final Set<Path> reportedDirectories = new LinkedHashSet<>();
        /** Whether events that announce directories may have been discarded. */
        private boolean repairNeeded;
        private long lastRootCheck;

        private Registrations(final WatchService service, final long startedAt) {
            this.service = service;
            this.lastRootCheck = startedAt;
        }

        private void forget(final Path directory) {
            directories.entrySet().removeIf(entry -> {
                if (!entry.getKey().startsWith(directory)) {
                    return false;
                }
                entry.getValue().key().cancel();
                return true;
            });
            unwatched.removeIf(path -> path.startsWith(directory));
        }

        private void register(final Path directory, final BasicFileAttributes attributes) throws IOException {
            directories.put(directory, new Registration(keyFor(directory), attributes.fileKey()));
            unwatched.remove(directory);
        }

        private boolean isRegisteredWith(final Path directory, final WatchKey key) {
            final Registration registration = directories.get(directory);
            return registration != null && registration.key() == key;
        }

        private boolean isReplaced(final Path directory) {
            try {
                return !isCurrent(directory,
                    Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
            } catch (final IOException unavailable) {
                // The next look decides whether the directory is gone.
                return false;
            }
        }

        /**
         * Returns whether the directory at a path is the one that was registered there.
         *
         * <p>Windows offers no file key. There the watch service itself recognizes a directory it already
         * watches and returns the same key for it. That is not asked elsewhere, because the polling service of
         * macOS starts a new comparison with every registration and would lose changes.</p>
         */
        private boolean isCurrent(final Path directory, final BasicFileAttributes attributes) throws IOException {
            final Registration registration = directories.get(directory);
            if (registration == null || !registration.key().isValid()) {
                return false;
            }
            return registration.fileKey() == null
                ? keyFor(directory) == registration.key()
                : registration.fileKey().equals(attributes.fileKey());
        }

        private WatchKey keyFor(final Path directory) throws IOException {
            final WatchKey key = watch(directory);
            if (directory.equals(key.watchable()) || isSameDirectory((Path) key.watchable(), directory)) {
                return key;
            }
            // The service still knows the directory under the path it was moved from.
            key.cancel();
            return watch(directory);
        }

        private WatchKey watch(final Path directory) throws IOException {
            return directory.register(
                service,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_DELETE
            );
        }

        private static boolean isSameDirectory(final Path first, final Path second) {
            try {
                return Files.isSameFile(first, second);
            } catch (final IOException unavailable) {
                return false;
            }
        }
    }

    /** The key of a watched directory, and the identity the directory had, which is null on Windows. */
    private record Registration(WatchKey key, Object fileKey) { }

    /** When the pending batch saw its latest event, and its first one, which bounds how long it may wait. */
    private static final class EventMark {
        private Instant instant;
        private Long nanos;
        private Long firstNanos;

        private void mark(final Instant detectedAt, final long detectedNanos) {
            instant = detectedAt;
            nanos = detectedNanos;
            if (firstNanos == null) {
                firstNanos = detectedNanos;
            }
        }

        private void clear() {
            instant = null;
            nanos = null;
            firstNanos = null;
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
 * Runs before a directory that appeared after the start is registered, so tests can inject an
 * {@link IOException} without depending on filesystem permissions.
 */
@FunctionalInterface
interface DirectoryRegistrar {
    void register(WatchService service, Path directory) throws IOException;
}
