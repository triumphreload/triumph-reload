package com.triumphinteractive.reload.agent;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable outcome of an attempted in-place class redefinition.
 */
public record RedefinitionResult(boolean success, int classCount, Duration duration, String failureReason) {
    /**
     * Validates result components.
     */
    public RedefinitionResult {
        if (classCount < 0) {
            throw new IllegalArgumentException("classCount must not be negative");
        }
        duration = Objects.requireNonNull(duration, "duration");
        failureReason = Objects.requireNonNull(failureReason, "failureReason");
    }

    /**
     * Creates a successful result.
     *
     * @param classCount number of redefined classes
     * @param duration elapsed duration
     * @return a successful result
     */
    public static RedefinitionResult success(final int classCount, final Duration duration) {
        return new RedefinitionResult(true, classCount, duration, "");
    }

    /**
     * Creates a failed result without elapsed work.
     *
     * @param failureReason human-readable explanation
     * @return a failed result
     */
    public static RedefinitionResult failure(final String failureReason) {
        return new RedefinitionResult(false, 0, Duration.ZERO,
            Objects.requireNonNull(failureReason, "failureReason"));
    }
}
