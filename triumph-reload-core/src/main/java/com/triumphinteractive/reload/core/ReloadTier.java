package com.triumphinteractive.reload.core;

import java.util.Objects;

/**
 * The ordered reload actions available to the engine.
 *
 * <p>Classification is safety-critical and must fail upward: uncertainty must select a
 * more disruptive tier rather than risk stale application behavior.</p>
 */
public enum ReloadTier {
    /** Evict resource caches without changing loaded classes. */
    RESOURCE,
    /** Redefine a class whose method bodies alone changed. */
    IN_PLACE,
    /** Redefine an existing class whose structure changed on a capable runtime. */
    IN_PLACE_ENHANCED,
    /** Rebuild the affected application context in a fresh application class loader. */
    CONTEXT_REBUILD,
    /** Restart the JVM because build or runtime inputs changed. */
    JVM_RESTART;

    /**
     * Returns whether this tier is at least as disruptive as {@code other}.
     *
     * <p>This ordering supports fail-upward classification by selecting the highest
     * required tier.</p>
     *
     * @param other the tier to compare against
     * @return whether this tier is at least {@code other}
     */
    public boolean atLeast(final ReloadTier other) {
        return ordinal() >= Objects.requireNonNull(other, "other").ordinal();
    }
}
