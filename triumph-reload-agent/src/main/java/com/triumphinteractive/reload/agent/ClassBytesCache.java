package com.triumphinteractive.reload.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.security.ProtectionDomain;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded, thread-safe cache of class bytes observed while classes are loaded.
 */
public final class ClassBytesCache {
    /** Default maximum number of cached class entries. */
    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    /** Default maximum retained byte count for each byte store. */
    public static final long DEFAULT_MAX_BYTES = 32L * 1024 * 1024;

    private static final ClassBytesCache AGENT_CACHE = new ClassBytesCache(DEFAULT_MAX_ENTRIES);

    static final ThreadLocal<boolean[]> POLLING_REFERENCE_QUEUE = new ThreadLocal<>() {
        @Override
        protected boolean[] initialValue() {
            return new boolean[1];
        }
    };

    private final int maxEntries;
    private final long maxBytes;
    private long retainedBytes;
    private final Map<CacheKey, byte[]> entries;
    private final ReferenceQueue<ClassLoader> obsoleteLoaders = new ReferenceQueue<>();

    /**
     * Creates a cache with the supplied maximum entry count.
     *
     * @param maxEntries maximum number of class names retained
     */
    public ClassBytesCache(final int maxEntries) {
        this(maxEntries, DEFAULT_MAX_BYTES);
    }

    ClassBytesCache(final int maxEntries, final long maxBytes) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.entries = new LinkedHashMap<>(16, 0.75F, true);
    }

    /**
     * Returns the cache populated by the agent's load-time transformer.
     *
     * @return the process-wide agent cache
     */
    public static ClassBytesCache agentCache() {
        return AGENT_CACHE;
    }

    /**
     * Returns a passive transformer that records original class bytes and never transforms them.
     *
     * @return a transformer suitable for registration with instrumentation
     */
    public ClassFileTransformer transformer() {
        return transformer(true);
    }

    ClassFileTransformer transformer(final boolean recordDefinitions) {
        return new RecordingTransformer(this, recordDefinitions);
    }

    /**
     * Records bytes for a class name and defining loader, retaining only the most recently supplied bytes.
     *
     * @param definingLoader defining class loader, or {@code null} for the bootstrap loader
     * @param className binary class name
     * @param bytes class file bytes
     */
    public synchronized void record(final ClassLoader definingLoader, final String className, final byte[] bytes) {
        recordShared(definingLoader, className, Objects.requireNonNull(bytes, "bytes").clone());
    }

    synchronized void recordShared(final ClassLoader definingLoader, final String className, final byte[] bytes) {
        removeObsoleteLoaders();
        final byte[] previous = entries.put(CacheKey.forLoader(definingLoader,
            Objects.requireNonNull(className, "className"), obsoleteLoaders), bytes);
        retainedBytes += bytes.length - (previous == null ? 0 : previous.length);
        if (entries.size() > maxEntries || retainedBytes > maxBytes) {
            final var oldest = entries.entrySet().iterator();
            while ((entries.size() > maxEntries || retainedBytes > maxBytes) && oldest.hasNext()) {
                retainedBytes -= oldest.next().getValue().length;
                oldest.remove();
            }
        }
    }

    synchronized byte[] take(final ClassLoader loader, final String name) {
        removeObsoleteLoaders();
        final byte[] bytes = entries.remove(CacheKey.forLookup(loader, name));
        if (bytes != null) {
            retainedBytes -= bytes.length;
        }
        return bytes;
    }

    /**
     * Looks up a defensive copy of the last bytes recorded for a class and defining loader.
     *
     * @param definingLoader defining class loader, or {@code null} for the bootstrap loader
     * @param className binary class name
     * @return the recorded bytes, if present
     */
    public synchronized Optional<byte[]> get(final ClassLoader definingLoader, final String className) {
        removeObsoleteLoaders();
        final byte[] bytes = entries.get(CacheKey.forLookup(definingLoader,
            Objects.requireNonNull(className, "className")));
        return bytes == null ? Optional.empty() : Optional.of(bytes.clone());
    }

    /**
     * Returns the current number of retained entries.
     *
     * @return current cache size
     */
    public synchronized int size() {
        removeObsoleteLoaders();
        return entries.size();
    }

    static void warmupReferenceQueue() {
        // Exercise ReferenceQueue's non-empty poll path (and any JDK synchronization helpers it
        // loads, such as jdk.internal.vm.ContinuationSupport on Java 25) plus the reentrancy
        // guard before the ClassFileTransformer is registered.
        final ReferenceQueue<Object> queue = new ReferenceQueue<>();
        final WeakReference<Object> reference = new WeakReference<>(new Object(), queue);
        reference.enqueue();
        queue.poll();
        POLLING_REFERENCE_QUEUE.get();
    }

    private void removeObsoleteLoaders() {
        final boolean[] polling = POLLING_REFERENCE_QUEUE.get();
        if (polling[0]) {
            return;
        }
        polling[0] = true;
        try {
            CacheKey obsolete;
            while ((obsolete = (CacheKey) obsoleteLoaders.poll()) != null) {
                final byte[] removed = entries.remove(obsolete);
                if (removed != null) {
                    retainedBytes -= removed.length;
                }
            }
        } finally {
            polling[0] = false;
        }
    }

    private static final class RecordingTransformer implements ClassFileTransformer {
        private final ClassBytesCache cache;
        private final boolean recordDefinitions;

        private RecordingTransformer(final ClassBytesCache cache, final boolean recordDefinitions) {
            this.cache = cache;
            this.recordDefinitions = recordDefinitions;
        }

        @Override
        public byte[] transform(final ClassLoader loader, final String className,
                                final Class<?> classBeingRedefined,
                                final ProtectionDomain protectionDomain,
                                final byte[] classfileBuffer) {
            if (className != null && classfileBuffer != null) {
                final String binaryName = className.replace('/', '.');
                final byte[] snapshot = classfileBuffer.clone();
                cache.recordShared(loader, binaryName, snapshot);
                if (cache == AGENT_CACHE) {
                    if (classBeingRedefined != null) {
                        DefinedClassBytes.redefining(classBeingRedefined, snapshot);
                    } else if (recordDefinitions) {
                        DefinedClassBytes.observe(loader, binaryName, protectionDomain, snapshot);
                    }
                }
            }
            return null;
        }
    }

    private static final class CacheKey extends WeakReference<ClassLoader> {
        private final String className;
        private final int hashCode;
        private final boolean bootstrap;

        private CacheKey(final ClassLoader definingLoader, final String className,
                         final ReferenceQueue<ClassLoader> obsoleteLoaders) {
            super(definingLoader, obsoleteLoaders);
            this.className = className;
            this.bootstrap = definingLoader == null;
            this.hashCode = 31 * className.hashCode() + (bootstrap ? 0 : System.identityHashCode(definingLoader));
        }

        private static CacheKey forLoader(final ClassLoader definingLoader, final String className,
                                          final ReferenceQueue<ClassLoader> obsoleteLoaders) {
            return new CacheKey(definingLoader, className, obsoleteLoaders);
        }

        private static CacheKey forLookup(final ClassLoader definingLoader, final String className) {
            return new CacheKey(definingLoader, className, null);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }

        @Override
        public boolean equals(final Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof CacheKey key) || bootstrap != key.bootstrap || !className.equals(key.className)) {
                return false;
            }
            if (bootstrap) {
                return true;
            }
            final ClassLoader definingLoader = get();
            return definingLoader != null && definingLoader == key.get();
        }
    }
}
