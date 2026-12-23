package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;

/**
 * Framework-neutral strategy for applying a context rebuild after a structural source change.
 */
@FunctionalInterface
public interface ContextRebuildHandler {
    /**
     * Rebuilds the application context for the supplied changed sources.
     *
     * @param changedSources immutable, non-null source paths in the reload batch
     * @return a non-null rebuild outcome
     */
    RebuildOutcome rebuild(List<Path> changedSources);

    /**
     * Whether this batch must use context rebuild even if class shape classified in-place.
     *
     * <p>Framework adapters use this to fail upward before JVM redefinition, for example when a
     * Grails domain change needs a replacement {@code MappingContext} rather than a body-only
     * redefine that would later be rolled back.</p>
     *
     * @param changedSources immutable, non-null source paths in the reload batch
     * @return {@code true} when the handler will own this batch as a context rebuild
     */
    default boolean requiresRebuild(final List<Path> changedSources) {
        return false;
    }

    /**
     * Ends a rebuild that is under way, and prevents every later one, because the engine is closing.
     *
     * <p>The engine calls this from another thread, before it waits for the reload that called
     * {@link #rebuild(List)}. A handler that waits for application code must make that call return. This method
     * must not wait itself. The default does nothing.</p>
     */
    default void cancelRebuild() {
    }
}
