package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Published class output of one reload transaction. The name inventory is taken eagerly because
 * ownership, deletion, collision, and ambiguity checks need every published name; class-file bytes
 * are read lazily, at most once per transaction, only for names that are actually compared. Every
 * transaction scans and reads the live output again, so external overwrites are always observed.
 *
 * <p>Callers must {@link #preload(Collection) preload} every name they may publish before
 * publication replaces it on disk, so rollback bytes are never read after the output changed.
 */
final class PublishedClassBytes extends AbstractMap<String, byte[]> {
    private static final int PARALLEL_THRESHOLD = 32;
    private static final int IO_THREADS = Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors()));
    private static final AtomicInteger IO_THREAD_ID = new AtomicInteger();
    private static final ExecutorService IO_POOL = createIoPool();

    private static ExecutorService createIoPool() {
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
            IO_THREADS, IO_THREADS, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            task -> {
                final Thread thread = Thread.ofPlatform()
                    .daemon(true)
                    .inheritInheritableThreadLocals(false)
                    .priority(Thread.NORM_PRIORITY)
                    .name("triumph-class-io-" + IO_THREAD_ID.incrementAndGet())
                    .unstarted(task);
                thread.setContextClassLoader(PublishedClassBytes.class.getClassLoader());
                return thread;
            });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** Reads raw class bytes from disk; implementations may be invoked concurrently by parallel preload. */
    @FunctionalInterface
    interface Reader {
        byte[] read(Path path) throws IOException;
    }

    private final Map<String, Path> inventory;
    private final Map<String, byte[]> overlay;
    private final Map<String, byte[]> loaded;
    private final Reader reader;
    private final Set<String> names;
    private final IsolatedBaselines.OutputStamp outputStamp;

    private PublishedClassBytes(
        final Map<String, Path> inventory,
        final Map<String, byte[]> overlay,
        final Map<String, byte[]> loaded,
        final Reader reader,
        final IsolatedBaselines.OutputStamp outputStamp
    ) {
        this.inventory = inventory;
        this.overlay = overlay;
        this.loaded = loaded;
        this.reader = reader;
        this.outputStamp = outputStamp;
        final Set<String> union = new LinkedHashSet<>(inventory.keySet());
        union.addAll(overlay.keySet());
        this.names = Collections.unmodifiableSet(union);
    }

    static PublishedClassBytes scan(final Path outputDirectory, final Reader reader) throws IOException {
        Objects.requireNonNull(reader, "reader");
        final Map<String, Path> inventory = new LinkedHashMap<>();
        final Map<String, IsolatedBaselines.FileStamp> stamps = new HashMap<>();
        if (Files.isDirectory(outputDirectory)) {
            Files.walkFileTree(outputDirectory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                    if (file.getFileName().toString().endsWith(".class")) {
                        final BasicFileAttributes resolved;
                        if (attrs.isRegularFile()) {
                            resolved = attrs;
                        } else if (attrs.isSymbolicLink() && Files.isRegularFile(file)) {
                            resolved = Files.readAttributes(file, BasicFileAttributes.class);
                            if (!resolved.isRegularFile()) {
                                return FileVisitResult.CONTINUE;
                            }
                        } else {
                            return FileVisitResult.CONTINUE;
                        }
                        final String relative = outputDirectory.relativize(file).toString();
                        final String binaryName = relative.substring(0, relative.length() - ".class".length())
                            .replace('/', '.').replace('\\', '.');
                        inventory.put(binaryName, file);
                        stamps.put(relative, new IsolatedBaselines.FileStamp(
                            resolved.size(), resolved.lastModifiedTime()));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return new PublishedClassBytes(Collections.unmodifiableMap(inventory), Map.of(), new HashMap<>(), reader,
            new IsolatedBaselines.OutputStamp(Map.copyOf(stamps)));
    }

    IsolatedBaselines.OutputStamp outputStamp() {
        return outputStamp;
    }

    /**
     * Returns a view whose overlay bytes replace published bytes for the overlaid names. The view
     * shares this transaction's lazy read cache.
     */
    PublishedClassBytes withOverlay(final Map<String, byte[]> replacements) {
        final Map<String, byte[]> merged = new LinkedHashMap<>(overlay);
        merged.putAll(replacements);
        return new PublishedClassBytes(inventory, Collections.unmodifiableMap(merged), loaded, reader, outputStamp);
    }

    /**
     * Reads every listed published name that has not been read yet.
     */
    void preload(final Collection<String> binaryNames) throws IOException {
        final List<String> missing = new ArrayList<>();
        for (final String name : binaryNames) {
            if (inventory.containsKey(name) && !loaded.containsKey(name)) {
                missing.add(name);
            }
        }
        if (missing.size() < PARALLEL_THRESHOLD) {
            for (final String name : missing) {
                readPublished(name);
            }
            return;
        }
        preloadParallel(missing);
    }

    /**
     * Reads every unread published class file in parallel for full-output verification.
     */
    void preloadAll() throws IOException {
        preload(inventory.keySet());
    }

    private void preloadParallel(final List<String> missing) throws IOException {
        final int total = missing.size();
        final byte[][] results = new byte[total][];
        final int chunks = Math.min(IO_THREADS, total);
        final int chunkSize = (total + chunks - 1) / chunks;
        final List<Future<?>> futures = new ArrayList<>(chunks);
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicInteger running = new AtomicInteger();
        final Object drainLock = new Object();
        for (int start = 0; start < total; start += chunkSize) {
            final int from = start;
            final int to = Math.min(total, start + chunkSize);
            futures.add(IO_POOL.submit(() -> {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                running.incrementAndGet();
                try {
                    for (int i = from; i < to; i++) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                            return null;
                        }
                        final Path file = inventory.get(missing.get(i));
                        results[i] = Objects.requireNonNull(reader.read(file), "class bytes");
                    }
                    return null;
                } finally {
                    if (running.decrementAndGet() == 0) {
                        synchronized (drainLock) {
                            drainLock.notifyAll();
                        }
                    }
                }
            }));
        }
        Throwable failure = null;
        boolean interrupted = false;
        for (int idx = 0; idx < futures.size(); idx++) {
            final Future<?> future = futures.get(idx);
            try {
                future.get();
            } catch (final InterruptedException stop) {
                interrupted = true;
                cancelled.set(true);
                for (int rest = idx; rest < futures.size(); rest++) {
                    futures.get(rest).cancel(true);
                }
                if (failure == null) {
                    failure = new IOException("Interrupted while reading published class files", stop);
                }
                // Wait for actually running worker tasks to observe cancellation and exit.
                synchronized (drainLock) {
                    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (running.get() > 0) {
                        final long leftNanos = deadline - System.nanoTime();
                        if (leftNanos <= 0) {
                            break;
                        }
                        try {
                            final long millis = leftNanos / 1_000_000L;
                            final int nanos = (int) (leftNanos % 1_000_000L);
                            drainLock.wait(millis, nanos);
                        } catch (final InterruptedException ignored) {
                            // Continue draining within the bounded wait, restoring interrupt status below.
                        }
                    }
                }
                break;
            } catch (final ExecutionException execution) {
                if (failure == null) {
                    failure = execution.getCause();
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (failure instanceof IOException io) {
            throw io;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            throw new IOException("Failed reading published class files", failure);
        }
        for (int i = 0; i < total; i++) {
            loaded.put(missing.get(i), results[i]);
        }
    }

    @Override
    public byte[] get(final Object key) {
        if (!(key instanceof String name)) {
            return null;
        }
        final byte[] replacement = overlay.get(name);
        if (replacement != null) {
            return replacement;
        }
        try {
            return readPublished(name);
        } catch (final IOException failure) {
            throw new UncheckedIOException("Could not read published class bytes for " + name, failure);
        }
    }

    @Override
    public boolean containsKey(final Object key) {
        return names.contains(key);
    }

    @Override
    public Set<String> keySet() {
        return names;
    }

    @Override
    public int size() {
        return names.size();
    }

    @Override
    public Set<Entry<String, byte[]>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<String, byte[]>> iterator() {
                final Iterator<String> keys = names.iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return keys.hasNext();
                    }

                    @Override
                    public Entry<String, byte[]> next() {
                        final String name = keys.next();
                        return new SimpleImmutableEntry<>(name, get(name));
                    }
                };
            }

            @Override
            public int size() {
                return names.size();
            }
        };
    }

    private byte[] readPublished(final String name) throws IOException {
        final Path file = inventory.get(name);
        if (file == null) {
            return null;
        }
        final byte[] cached = loaded.get(name);
        if (cached != null) {
            return cached;
        }
        final byte[] bytes = Objects.requireNonNull(reader.read(file), "class bytes");
        loaded.put(name, bytes);
        return bytes;
    }
}
