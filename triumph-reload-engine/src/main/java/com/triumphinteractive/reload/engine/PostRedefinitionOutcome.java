package com.triumphinteractive.reload.engine;

import java.time.Duration;
import java.util.Objects;

/**
 * Result of framework refresh work after successful JVM class redefinition.
 *
 * @param success whether framework state now agrees with the redefined classes
 * @param duration elapsed framework refresh time
 * @param detail non-null human-readable result detail
 */
public record PostRedefinitionOutcome(
    boolean success,
    Duration duration,
    String detail,
    boolean contextRebuildRequired
) {
    /** Creates a validated immutable outcome. */
    public PostRedefinitionOutcome {
        duration = Objects.requireNonNull(duration, "duration");
        detail = Objects.requireNonNull(detail, "detail");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        if (success && contextRebuildRequired) {
            throw new IllegalArgumentException("context rebuild is not an in-place success");
        }
    }

    /** Creates an outcome that is not a context-rebuild request. */
    public PostRedefinitionOutcome(final boolean success, final Duration duration, final String detail) {
        this(success, duration, detail, false);
    }

    /**
     * Creates a successful framework refresh outcome.
     *
     * @param duration elapsed refresh time
     * @param detail non-null success detail
     * @return a non-null successful outcome
     */
    public static PostRedefinitionOutcome success(final Duration duration, final String detail) {
        return new PostRedefinitionOutcome(true, duration, detail, false);
    }

    /**
     * Creates a failed framework refresh outcome.
     *
     * @param duration elapsed refresh time
     * @param detail non-null failure detail
     * @return a non-null failed outcome
     */
    public static PostRedefinitionOutcome failure(final Duration duration, final String detail) {
        return new PostRedefinitionOutcome(false, duration, detail, false);
    }

    /**
     * Asks the engine to run the configured context rebuild instead of rolling back.
     *
     * @param duration elapsed refresh time
     * @param detail non-null rebuild detail
     * @return a non-null rebuild request that is not an in-place success
     */
    public static PostRedefinitionOutcome contextRebuild(final Duration duration, final String detail) {
        return new PostRedefinitionOutcome(false, duration, detail, true);
    }
}
