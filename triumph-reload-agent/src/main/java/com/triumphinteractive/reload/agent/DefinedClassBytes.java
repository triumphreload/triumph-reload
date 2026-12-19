package com.triumphinteractive.reload.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.security.ProtectionDomain;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;

/** Definition-time evidence, separate from the diagnostic cache of attempted transformations. */
public final class DefinedClassBytes {
    private static volatile MethodHandle findLoadedClass;
    private static final java.util.concurrent.atomic.AtomicBoolean LOOKUP_WARNING =
        new java.util.concurrent.atomic.AtomicBoolean();
    private static final long BYTE_LIMIT = 32L * 1024 * 1024;
    private static final byte[] AMBIGUOUS = new byte[0];
    private static final ClassBytesCache PENDING = new ClassBytesCache(ClassBytesCache.DEFAULT_MAX_ENTRIES, BYTE_LIMIT);
    private static final Map<Class<?>, byte[]> LIVE = new WeakHashMap<>();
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
        new ObservationHistory(50_000).first(DefinedClassBytes.class.getName());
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
                OBSERVED.computeIfAbsent(loader, ignored -> new ObservationHistory(50_000)).first(type.getName());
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
                if (OBSERVED.computeIfAbsent(loader, ignored -> new ObservationHistory(50_000)).first(name)) {
                    return;
                }
            }
        }
        if (alreadyDefinedOrUnknown(loader, name)) {
            return;
        }
        synchronized (DefinedClassBytes.class) {
            final boolean first = OBSERVED.computeIfAbsent(loader, ignored -> new ObservationHistory(50_000)).first(name);
            if (!first || !eligible) {
                PENDING.take(loader, name);
                LIVE.keySet().removeIf(type -> type.getClassLoader() == loader && type.getName().equals(name));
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

    /** Promotes a sole recorded attempt only after the caller supplies its successfully loaded class. */
    public static synchronized void prepare(final Collection<Class<?>> types) {
        for (final Class<?> type : types) {
            if (!LIVE.containsKey(type)) {
                final byte[] bytes = PENDING.take(type.getClassLoader(), type.getName());
                if (bytes != null && bytes.length > 0) {
                    retain(type, bytes);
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
        OBSERVED.computeIfAbsent(type.getClassLoader(), ignored -> new ObservationHistory(50_000)).first(type.getName());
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
            retain(type, bytes.clone());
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
        retain(type, bytes.clone());
    }

    public record RedefinitionScope(Map<Class<?>, byte[]> replacements, Map<Class<?>, Long> epochs) { }

    private static void retain(final Class<?> type, final byte[] bytes) {
        LIVE.put(type, bytes);
        long retained = LIVE.values().stream().mapToLong(value -> value.length).sum();
        final var oldest = LIVE.entrySet().iterator();
        while ((LIVE.size() > ClassBytesCache.DEFAULT_MAX_ENTRIES || retained > BYTE_LIMIT) && oldest.hasNext()) {
            retained -= oldest.next().getValue().length;
            oldest.remove();
        }
    }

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
                return false;
            }
            return names.add(name);
        }

        int size() { return names.size(); }
    }
}
