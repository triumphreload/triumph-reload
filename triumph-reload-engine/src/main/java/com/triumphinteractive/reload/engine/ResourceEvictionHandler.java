package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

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
     * Evicts caches like {@link #evict(List)}, and reports what was published. This is what the engine calls.
     *
     * <p>A handler that publishes the resources should override this method and report the exact bytes and
     * deletions before it returns a successful outcome. Resources that it doesn't report are reloaded again by
     * every reconciliation, for example after a watcher overflow, because nobody knows what was published.</p>
     *
     * @param changedResources immutable, non-null resource paths in the reload batch
     * @param published receives what the handler wrote to the runtime output
     * @return a non-null eviction outcome
     */
    default EvictionOutcome evict(final List<Path> changedResources, final Consumer<PublishedContent> published) {
        return evict(changedResources);
    }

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
