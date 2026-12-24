package com.triumphinteractive.reload.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.security.ProtectionDomain;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/** Definition-time evidence, separate from the diagnostic cache of attempted transformations. */
public final class DefinedClassBytes {
    private static volatile MethodHandle findLoadedClass;
    private static final java.util.concurrent.atomic.AtomicBoolean LOOKUP_WARNING =
        new java.util.concurrent.atomic.AtomicBoolean();
    /** Set once the saturation of any history has been reported. Tests reset it. */
    static final java.util.concurrent.atomic.AtomicBoolean SATURATION_WARNING =
        new java.util.concurrent.atomic.AtomicBoolean();
    /** Class names remembered for one class loader before its history stops accepting new ones. */
    static final int OBSERVATION_LIMIT = 50_000;
    private static final long BYTE_LIMIT = 32L * 1024 * 1024;
    private static final byte[] AMBIGUOUS = new byte[0];
    private static final ClassBytesCache PENDING = new ClassBytesCache(ClassBytesCache.DEFAULT_MAX_ENTRIES, BYTE_LIMIT);
    private static final RetainedBytes LIVE = new RetainedBytes(ClassBytesCache.DEFAULT_MAX_ENTRIES, BYTE_LIMIT);
    private static final Map<ClassLoader, ObservationHistory> OBSERVED = new WeakHashMap<>();
    private static final Map<Class<?>, Long> INVALIDATIONS = new WeakHashMap<>();
    private static final ThreadLocal<RedefinitionScope> ENGINE_REDEFINITIONS = new ThreadLocal<>();

    private DefinedClassBytes() { }

    static synchronized void initialize(final java.lang.instrument.Instrumentation service) {
        try {
            service.redefineModule(ClassLoader.class.getModule(), Set.of(), Map.of(),
                Map.of("java.lang", Set.of(DefinedClassBytes.class.getModule())), Set.of(), Map.of());
            findLoadedClass = MethodHandles.privateLookupIn(ClassLoader.class, MethodHandles.lookup())
                .findVirtual(ClassLoader.class, "findLoadedClass", MethodType.methodType(Class.class, String.class));
        } catch (final ReflectiveOperationException | RuntimeException failure) {
            findLoadedClass = null;
            warnLookupUnavailable();
        }
        // Load the helper classes now rather than inside a class file transformation.
        ClassBytesCache.warmupReferenceQueue();
        new ObservationHistory(OBSERVATION_LIMIT).first(DefinedClassBytes.class.getName());
        LIVE.contains(DefinedClassBytes.class);
    }

    /** Callers synchronize on {@link DefinedClassBytes}. */
    private static ObservationHistory history(final ClassLoader loader) {
        return OBSERVED.computeIfAbsent(loader, ignored -> new ObservationHistory(OBSERVATION_LIMIT));
    }

    private static void warnLookupUnavailable() {
        if (LOOKUP_WARNING.compareAndSet(false, true)) {
            System.err.println("Triumph: loaded-class lookup unavailable; definition evidence is unknown");
        }
    }

    /** A positive hint only. A miss or an unavailable lookup requires an instrumentation snapshot. */
    static Class<?> lookupLoadedClass(final ClassLoader loader, final String name) {
        final MethodHandle lookup = findLoadedClass;
        if (lookup == null) {
            return null;
        }
        try {
            return (Class<?>) lookup.invokeExact(loader, name);
        } catch (final Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) {
                throw error;
            }
            return null;
        }
    }

    private static boolean alreadyDefinedOrUnknown(final ClassLoader loader, final String name) {
        final MethodHandle lookup = findLoadedClass;
        if (lookup == null) {
            return true;
        }
        try {
            final Class<?> loaded = (Class<?>) lookup.invokeExact(loader, name);
            return loaded != null && loaded.getClassLoader() == loader;
        } catch (final Throwable failure) {
            warnLookupUnavailable();
            return true;
        }
    }

    static synchronized void excludeLoaded(final Class<?>[] types) {
        for (final Class<?> type : types) {
            final ClassLoader loader = type.getClassLoader();
            if (loader != null) {
                history(loader).first(type.getName());
                PENDING.recordShared(loader, type.getName(), AMBIGUOUS);
                LIVE.remove(type);
            }
        }
    }

    static void observe(final ClassLoader loader, final String name,
        final ProtectionDomain domain, final byte[] snapshot) {
        if (loader == null) {
            return;
        }
        final java.net.URL location = domain == null || domain.getCodeSource() == null
            ? null : domain.getCodeSource().getLocation();
        final boolean eligible = location != null && "file".equals(location.getProtocol())
            && location.getPath().endsWith("/");
        if (!eligible) {
            synchronized (DefinedClassBytes.class) {
                if (history(loader).first(name)) {
                    return;
                }
            }
        }
        if (alreadyDefinedOrUnknown(loader, name)) {
            return;
        }
        synchronized (DefinedClassBytes.class) {
            final boolean first = history(loader).first(name);
            if (!first || !eligible) {
                PENDING.take(loader, name);
                LIVE.removeIf(type -> type.getClassLoader() == loader && type.getName().equals(name));
                return;
            }
            PENDING.recordShared(loader, name, snapshot);
        }
    }

    /** Returns unambiguous startup definition bytes or bytes committed by a completed reload. */
    public static Optional<byte[]> get(final Class<?> type) {
        prepare(Set.of(type));
        synchronized (DefinedClassBytes.class) {
            final byte[] live = LIVE.get(type);
            return live == null ? Optional.empty() : Optional.of(live.clone());
        }
    }

    /** Drains obsolete loader entries from the pending cache and returns its current size. */
    static synchronized int pendingSize() {
        return PENDING.size();
    }

    /** Promotes a sole recorded attempt only after the caller supplies its successfully loaded class. */
    public static synchronized void prepare(final Collection<Class<?>> types) {
        for (final Class<?> type : types) {
            if (!LIVE.contains(type)) {
                final byte[] bytes = PENDING.take(type.getClassLoader(), type.getName());
                if (bytes != null && bytes.length > 0) {
                    LIVE.put(type, bytes);
                }
            }
        }
    }

    static void redefining(final Class<?> type, final byte[] bytes) {
        final RedefinitionScope owned = ENGINE_REDEFINITIONS.get();
        if (owned == null || !java.util.Arrays.equals(owned.replacements().get(type), bytes)) {
            invalidated(type);
        }
    }

    public static synchronized void invalidated(final Class<?> type) {
        INVALIDATIONS.put(type, invalidationEpoch(type) + 1);
        history(type.getClassLoader()).first(type.getName());
        PENDING.take(type.getClassLoader(), type.getName());
        LIVE.remove(type);
    }

    public static synchronized long invalidationEpoch(final Class<?> type) {
        return INVALIDATIONS.getOrDefault(type, 0L);
    }

    public static synchronized boolean epochsMatch(final Map<Class<?>, Long> epochs) {
        return epochs.entrySet().stream().allMatch(entry -> invalidationEpoch(entry.getKey()) == entry.getValue());
    }

    public enum CommitStatus { COMMITTED, INVALIDATED }

    public static synchronized CommitStatus commitBatch(final Map<Class<?>, byte[]> replacements,
        final Map<Class<?>, Long> epochs) {
        if (!epochsMatch(epochs)) {
            return CommitStatus.INVALIDATED;
        }
        replacements.forEach((type, bytes) -> {
            PENDING.take(type.getClassLoader(), type.getName());
            LIVE.put(type, bytes.clone());
        });
        return CommitStatus.COMMITTED;
    }

    public static synchronized RedefinitionScope beginRedefinition(final Map<Class<?>, byte[]> replacements) {
        final Map<Class<?>, Long> epochs = new java.util.HashMap<>();
        replacements.keySet().forEach(type -> epochs.put(type, invalidationEpoch(type)));
        return beginRedefinition(replacements, epochs);
    }

    public static RedefinitionScope beginRedefinition(final Map<Class<?>, byte[]> replacements,
        final Map<Class<?>, Long> epochs) {
        final RedefinitionScope previous = ENGINE_REDEFINITIONS.get();
        ENGINE_REDEFINITIONS.set(new RedefinitionScope(Map.copyOf(replacements), Map.copyOf(epochs)));
        return previous;
    }

    public static void endRedefinition(final RedefinitionScope previous) {
        if (previous == null) { ENGINE_REDEFINITIONS.remove(); }
        else { ENGINE_REDEFINITIONS.set(previous); }
    }

    /** Records the input base after an atomic definition or redefinition has succeeded. */
    public static synchronized void committed(final Class<?> type, final byte[] bytes) {
        final RedefinitionScope scope = ENGINE_REDEFINITIONS.get();
        if (scope != null && (!java.util.Arrays.equals(scope.replacements().get(type), bytes)
            || invalidationEpoch(type) != scope.epochs().getOrDefault(type, -1L))) {
            return;
        }
        PENDING.take(type.getClassLoader(), type.getName());
        LIVE.put(type, bytes.clone());
    }

    public record RedefinitionScope(Map<Class<?>, byte[]> replacements, Map<Class<?>, Long> epochs) { }

    /**
     * Class bytes by weakly held class, bounded by entry count and total size. The least recently used entry
     * is evicted first, never the one that was just added. Callers synchronize on {@link DefinedClassBytes}.
     */
    static final class RetainedBytes {
        private final int maxEntries;
        private final long maxBytes;
        private final Map<ClassKey, byte[]> entries = new LinkedHashMap<>(16, 0.75F, true);
        private final ReferenceQueue<Class<?>> unloaded = new ReferenceQueue<>();
        private long totalBytes;

        RetainedBytes(final int maxEntries, final long maxBytes) {
            this.maxEntries = maxEntries;
            this.maxBytes = maxBytes;
        }

        byte[] get(final Class<?> type) {
            removeUnloaded();
            return entries.get(new ClassKey(type, null));
        }

        boolean contains(final Class<?> type) {
            removeUnloaded();
            return entries.containsKey(new ClassKey(type, null));
        }

        /** Replaces the bytes of a class. Bytes that alone exceed the limit are not kept, and evict nothing else. */
        void put(final Class<?> type, final byte[] bytes) {
            remove(type);
            if (bytes.length > maxBytes) {
                return;
            }
            entries.put(new ClassKey(type, unloaded), bytes);
            totalBytes += bytes.length;
            final var oldest = entries.values().iterator();
            while (entries.size() > maxEntries || totalBytes > maxBytes) {
                totalBytes -= oldest.next().length;
                oldest.remove();
            }
        }

        void remove(final Class<?> type) {
            removeUnloaded();
            discard(new ClassKey(type, null));
        }

        void removeIf(final Predicate<Class<?>> condition) {
            removeUnloaded();
            entries.entrySet().removeIf(entry -> {
                final Class<?> type = entry.getKey().get();
                if (type == null || !condition.test(type)) {
                    return false;
                }
                totalBytes -= entry.getValue().length;
                return true;
            });
        }

        int size() {
            removeUnloaded();
            return entries.size();
        }

        long totalBytes() {
            removeUnloaded();
            return totalBytes;
        }

        private void removeUnloaded() {
            final boolean[] polling = ClassBytesCache.POLLING_REFERENCE_QUEUE.get();
            if (polling[0]) {
                return;
            }
            polling[0] = true;
            try {
                for (Object key = unloaded.poll(); key != null; key = unloaded.poll()) {
                    discard(key);
                }
            } finally {
                polling[0] = false;
            }
        }

        private void discard(final Object key) {
            final byte[] removed = entries.remove(key);
            if (removed != null) {
                totalBytes -= removed.length;
            }
        }
    }

    /** Identifies a class without keeping it loaded. */
    private static final class ClassKey extends WeakReference<Class<?>> {
        private final int hashCode;

        private ClassKey(final Class<?> type, final ReferenceQueue<Class<?>> unloaded) {
            super(type, unloaded);
            hashCode = System.identityHashCode(type);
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
            final Class<?> type = get();
            return type != null && other instanceof ClassKey key && type == key.get();
        }
    }

    /**
     * The class names one class loader has tried to define. It never forgets a name, because a forgotten
     * name could let a repeated definition pass as the first one. Once full, it therefore refuses every
     * new name: such a class has no definition evidence, and its first edit rebuilds the application
     * context instead of reloading in place.
     */
    static final class ObservationHistory {
        private final int limit;
        private final Set<String> names = new HashSet<>();
        private boolean saturated;

        ObservationHistory(final int limit) { this.limit = limit; }

        boolean first(final String name) {
            if (names.contains(name) || saturated) {
                return false;
            }
            if (names.size() == limit) {
                saturated = true;
                warnSaturated(limit);
                return false;
            }
            return names.add(name);
        }

        boolean saturated() { return saturated; }

        int size() { return names.size(); }

        /**
         * Reports the first saturation in this JVM. This runs inside a class file transformation, so the
         * message is built with plain method calls rather than a string concatenation call site.
         */
        private static void warnSaturated(final int limit) {
            if (SATURATION_WARNING.compareAndSet(false, true)) {
                System.err.println("Triumph: definition evidence history is full after "
                    .concat(Integer.toString(limit))
                    .concat(" class names from one class loader; live definition evidence is UNKNOWN for classes"
                        + " that this loader defines from now on, so the first edit of such a class rebuilds the"
                        + " application context instead of reloading in place. A context rebuild that replaces"
                        + " the class loader, or a restart, starts a new history."));
            }
        }
    }
}
