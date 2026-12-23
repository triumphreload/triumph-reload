package com.triumphinteractive.reload.spring;

import java.time.Duration;
import java.util.Objects;

/**
 * Outcome of one scoped context rebuild attempt.
 *
 * <p>A successful result always describes a fresh context because Spring's one-refresh constraint
 * prohibits refreshing a previous context in place.</p>
 *
 * @param success whether the replacement context is active
 * @param duration time spent on the rebuild
 * @param beanDefinitionCount bean definitions in the active context, or 0 after a failure
 * @param cachedDefinitionSnapshotHit kept for compatibility. {@link ContextRebuilder} always reports {@code false}
 * @param failureReason why the rebuild failed, or an empty string
 * @param cachedDefinitionSnapshotMeasured kept for compatibility. {@link ContextRebuilder} always reports
 *     {@code false}
 */
public record RebuildResult(
        boolean success,
        Duration duration,
        int beanDefinitionCount,
        boolean cachedDefinitionSnapshotHit,
        String failureReason,
        boolean cachedDefinitionSnapshotMeasured) {
    /**
     * Preserves the constructor from before snapshot measurement was reported separately.
     * Callers of that constructor always measured the bean-definition snapshot.
     */
    public RebuildResult(
            final boolean success,
            final Duration duration,
            final int beanDefinitionCount,
            final boolean cachedDefinitionSnapshotHit,
            final String failureReason) {
        this(success, duration, beanDefinitionCount, cachedDefinitionSnapshotHit, failureReason, true);
    }

    /** Validates a rebuild result. */
    public RebuildResult {
        Objects.requireNonNull(duration, "duration");
        Objects.requireNonNull(failureReason, "failureReason");
        if (beanDefinitionCount < 0) {
            throw new IllegalArgumentException("beanDefinitionCount cannot be negative");
        }
    }

    /** Creates a successful rebuild result. */
    public static RebuildResult success(
            final Duration duration, final int beanDefinitionCount, final boolean cachedDefinitionSnapshotHit) {
        return success(duration, beanDefinitionCount, cachedDefinitionSnapshotHit, true);
    }

    public static RebuildResult success(
            final Duration duration, final int beanDefinitionCount, final boolean hit, final boolean measured) {
        return new RebuildResult(true, duration, beanDefinitionCount, hit, "", measured);
    }

    /** Creates a failed rebuild result. */
    public static RebuildResult failure(
            final Duration duration, final boolean cachedDefinitionSnapshotHit, final String failureReason) {
        return failure(duration, cachedDefinitionSnapshotHit, failureReason, true);
    }

    public static RebuildResult failure(
            final Duration duration, final boolean hit, final String reason, final boolean measured) {
        return new RebuildResult(false, duration, 0, hit, reason, measured);
    }
}
