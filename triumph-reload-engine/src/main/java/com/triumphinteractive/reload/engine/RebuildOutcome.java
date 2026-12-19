package com.triumphinteractive.reload.engine;

import java.time.Duration;
import java.util.Objects;

/**
 * Framework-neutral result of one application-context rebuild attempt.
 *
 * @param success whether the replacement context became active
 * @param duration elapsed framework rebuild time
 * @param detail non-null human-readable result detail
 */
public record RebuildOutcome(boolean success, Duration duration, String detail) {
    /** Creates a validated rebuild outcome. */
    public RebuildOutcome {
        duration = Objects.requireNonNull(duration, "duration");
        detail = Objects.requireNonNull(detail, "detail");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
    }

    /**
     * Creates a successful rebuild outcome.
     *
     * @param duration elapsed framework rebuild time
     * @param detail non-null human-readable result detail
     * @return a successful outcome
     */
    public static RebuildOutcome success(final Duration duration, final String detail) {
        return new RebuildOutcome(true, duration, detail);
    }

    /**
     * Creates a failed rebuild outcome.
     *
     * @param duration elapsed framework rebuild time
     * @param detail non-null human-readable failure detail
     * @return a failed outcome
     */
    public static RebuildOutcome failure(final Duration duration, final String detail) {
        return new RebuildOutcome(false, duration, detail);
    }
}
