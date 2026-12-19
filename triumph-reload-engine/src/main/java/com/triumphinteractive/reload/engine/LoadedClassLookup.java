package com.triumphinteractive.reload.engine;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Resolves already-loaded classes by exact binary name and exact defining-loader identity in batches.
 * A {@link Snapshot} answers every lookup of one preparation phase from a single resolution so
 * large batches, such as Grails controllers with many closure classes, do not rescan the JVM's
 * loaded classes once per name. Misses are never carried across phases: every new snapshot
 * resolves again.
 */
final class LoadedClassLookup {
    private final BiFunction<Set<String>, ClassLoader, Map<String, Class<?>>> batchFinder;

    private LoadedClassLookup(final BiFunction<Set<String>, ClassLoader, Map<String, Class<?>>> batchFinder) {
        this.batchFinder = Objects.requireNonNull(batchFinder, "batchFinder");
    }

    /**
     * Creates a lookup whose finder resolves a whole name set from one loaded-class snapshot.
     */
    static LoadedClassLookup batch(final BiFunction<Set<String>, ClassLoader, Map<String, Class<?>>> batchFinder) {
        return new LoadedClassLookup(batchFinder);
    }

    /**
     * Adapts a single-name finder; each distinct name is queried once per resolution.
     */
    static LoadedClassLookup perName(final BiFunction<String, ClassLoader, Optional<Class<?>>> finder) {
        Objects.requireNonNull(finder, "loadedClassFinder");
        return new LoadedClassLookup((names, loader) -> {
            final Map<String, Class<?>> found = new LinkedHashMap<>();
            for (final String name : names) {
                final Optional<Class<?>> type = Objects.requireNonNull(
                    finder.apply(name, loader), "Loaded class finder returned null");
                type.ifPresent(loaded -> found.put(name, loaded));
            }
            return found;
        });
    }

    /**
     * Resolves the given names from one fresh snapshot.
     */
    Map<String, Class<?>> resolve(final Set<String> names, final ClassLoader definingLoader) {
        if (names.isEmpty()) {
            return Map.of();
        }
        final Map<String, Class<?>> found = Objects.requireNonNull(
            batchFinder.apply(Set.copyOf(names), definingLoader), "Loaded class finder returned null");
        // The finder owns exact name and defining-loader matching; only requested names are accepted.
        final Map<String, Class<?>> requested = new LinkedHashMap<>();
        found.forEach((name, type) -> {
            if (names.contains(name) && type != null) {
                requested.put(name, type);
            }
        });
        return requested;
    }

    /**
     * Starts a phase-scoped snapshot whose first lookup resolves every expected name at once.
     */
    Snapshot snapshot(final Set<String> expectedNames, final ClassLoader definingLoader) {
        return new Snapshot(expectedNames, definingLoader);
    }

    final class Snapshot {
        private final Set<String> expectedNames;
        private final ClassLoader definingLoader;
        private final Set<String> resolvedNames = new LinkedHashSet<>();
        private final Map<String, Class<?>> loaded = new LinkedHashMap<>();

        private Snapshot(final Set<String> expectedNames, final ClassLoader definingLoader) {
            this.expectedNames = new LinkedHashSet<>(expectedNames);
            this.definingLoader = definingLoader;
        }

        Optional<Class<?>> find(final String name) {
            prefetch(Set.of(name));
            return Optional.ofNullable(loaded.get(name));
        }

        void prefetch(final Set<String> names) {
            final Set<String> pending = new LinkedHashSet<>(names);
            if (resolvedNames.isEmpty()) {
                pending.addAll(expectedNames);
            }
            pending.removeAll(resolvedNames);
            if (!pending.isEmpty()) {
                loaded.putAll(resolve(pending, definingLoader));
                resolvedNames.addAll(pending);
            }
        }
    }
}
