package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;

/**
 * Framework-neutral strategy for evicting caches that own changed presentation or localisation resources.
 *
 * <p>A no-op tier 0 that reports success is a correctness bug, not merely a missing optimisation: cached
 * views, templates, or message bundles can continue serving stale content while the engine claims the
 * change was applied.</p>
 */
@FunctionalInterface
public interface ResourceEvictionHandler {
    /**
     * Evicts caches that own the supplied changed resources.
     *
     * @param changedResources immutable, non-null resource paths in the reload batch
     * @return a non-null eviction outcome
     */
    EvictionOutcome evict(List<Path> changedResources);

    /**
     * Resources in this batch that {@link #evict} can apply without a context rebuild.
     *
     * <p>The classifier still fails upward. The engine drops only the returned paths and
     * classifies what remains, so an uncertain file keeps the rebuild.</p>
     *
     * @param changedResources immutable, non-null resource paths in the reload batch
     * @return a non-null subset of {@code changedResources}; empty when nothing is safe
     */
    default List<Path> resourcesThatDoNotRequireContextRebuild(List<Path> changedResources) {
        return List.of();
    }

    /** Discards classification inputs when the decision will not publish resources through {@link #evict}. */
    default void discardClassification() {
    }
}
