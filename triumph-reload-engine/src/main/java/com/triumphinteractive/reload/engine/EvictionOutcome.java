package com.triumphinteractive.reload.engine;

import java.time.Duration;
import java.util.Objects;

/**
 * Framework-neutral result of one resource-cache eviction attempt.
 *
 * @param success whether the relevant resource caches were evicted
 * @param clearedCacheCount number of owning framework caches cleared
 * @param duration elapsed framework eviction time
 * @param detail non-null human-readable result detail
 */
public record EvictionOutcome(
    boolean success,
    int clearedCacheCount,
    Duration duration,
    String detail
) {
    private static final String TERMINAL_DETAIL_PREFIX = "\u0000triumph-reload:terminal-resource-failure:\u0000";

    /** Creates a validated eviction outcome. */
    public EvictionOutcome {
        duration = Objects.requireNonNull(duration, "duration");
        detail = Objects.requireNonNull(detail, "detail");
        if (clearedCacheCount < 0) {
            throw new IllegalArgumentException("clearedCacheCount must not be negative");
        }
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        if (success && isTerminalDetail(detail)) {
            throw new IllegalArgumentException("a successful eviction cannot be terminal");
        }
    }

    /**
     * Creates a successful eviction outcome.
     *
     * @param clearedCacheCount number of owning framework caches cleared
     * @param duration elapsed framework eviction time
     * @param detail non-null human-readable result detail
     * @return a successful outcome
     */
    public static EvictionOutcome success(final int clearedCacheCount, final Duration duration, final String detail) {
        return new EvictionOutcome(true, clearedCacheCount, duration, detail);
    }

    /**
     * Creates a failed eviction outcome.
     *
     * @param clearedCacheCount number of owning framework caches cleared before failure
     * @param duration elapsed framework eviction time
     * @param detail non-null human-readable failure detail
     * @return a failed outcome
     */
    public static EvictionOutcome failure(final int clearedCacheCount, final Duration duration, final String detail) {
        return new EvictionOutcome(false, clearedCacheCount, duration, detail);
    }

    /** Creates a terminal failure after resource rollback or cache reconciliation failed. */
    public static EvictionOutcome terminalFailure(
        final int clearedCacheCount,
        final Duration duration,
        final String detail
    ) {
        return new EvictionOutcome(false, clearedCacheCount, duration, terminalDetail(detail));
    }

    /**
     * Returns whether resource rollback or cache reconciliation failed and further reloads are unsafe.
     *
     * <p>The terminal marker is reserved for {@link #terminalFailure(int, Duration, String)} so the record's
     * public canonical constructor remains its original four-component API.</p>
     *
     * @return {@code true} when this is a terminal resource failure
     */
    public boolean terminal() {
        return isTerminalDetail(detail);
    }

    /** Returns the human-readable detail without the private terminal-state marker. */
    @Override
    public String detail() {
        return terminal() ? detail.substring(TERMINAL_DETAIL_PREFIX.length()) : detail;
    }

    private static String terminalDetail(final String detail) {
        return TERMINAL_DETAIL_PREFIX + Objects.requireNonNull(detail, "detail");
    }

    private static boolean isTerminalDetail(final String detail) {
        return detail.startsWith(TERMINAL_DETAIL_PREFIX);
    }
}
