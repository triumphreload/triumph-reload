package com.triumphinteractive.reload.spring;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A bounded, thread-safe LRU cache of bean definition snapshots keyed by caller-supplied cache keys.
 *
 * <p>The cache stores metadata only and never retains application classes, proxies, or framework
 * metadata that could pin a disposable application class loader.</p>
 */
public final class BeanDefinitionCache {
    private static final int DEFAULT_MAXIMUM_SIZE = 32;

    private final int maximumSize;
    private final Map<String, BeanDefinitionSnapshot> snapshots;

    /** Creates a cache with a bounded default capacity. */
    public BeanDefinitionCache() {
        this(DEFAULT_MAXIMUM_SIZE);
    }

    /**
     * Creates a cache with the requested maximum number of snapshots.
     *
     * @param maximumSize maximum number of snapshots to retain
     */
    public BeanDefinitionCache(final int maximumSize) {
        if (maximumSize < 1) {
            throw new IllegalArgumentException("maximumSize must be positive");
        }
        this.maximumSize = maximumSize;
        snapshots = new LinkedHashMap<>(maximumSize, 0.75F, true);
    }

    /**
     * Gets a snapshot for a component-set cache key.
     *
     * @param componentSetHash caller-supplied component-set hash
     * @return the matching snapshot when present
     */
    public synchronized Optional<BeanDefinitionSnapshot> get(final String componentSetHash) {
        return Optional.ofNullable(snapshots.get(Objects.requireNonNull(componentSetHash, "componentSetHash")));
    }

    /**
     * Stores a snapshot and evicts the least recently used snapshot when full.
     *
     * @param snapshot snapshot to cache
     */
    public synchronized void put(final BeanDefinitionSnapshot snapshot) {
        final BeanDefinitionSnapshot nonNullSnapshot = Objects.requireNonNull(snapshot, "snapshot");
        snapshots.put(nonNullSnapshot.componentSetHash(), nonNullSnapshot);
        if (snapshots.size() > maximumSize) {
            final String eldestComponentSetHash = snapshots.keySet().iterator().next();
            snapshots.remove(eldestComponentSetHash);
        }
    }

    /** Removes all cached snapshots. */
    public synchronized void invalidate() {
        snapshots.clear();
    }
}
