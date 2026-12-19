package com.triumphinteractive.reload.verification.proof;

import java.time.Duration;

/** Pure reduction of timestamped HTTP polls, in nanoseconds since source-write-start. */
record ComparisonVisibility(long firstAt, long candidateAt, long observedThrough,
                            long completionAt, int postFirstMatchFailures,
                            long unavailableSince, long longestUnavailable, boolean completionPending,
                            int matchingPolls) {
    static final Duration WINDOW = Duration.ofSeconds(90);
    static final long HORIZON = Duration.ofSeconds(60).toNanos();
    static final long HOLD = Duration.ofSeconds(5).toNanos();
    static final Duration MAX_OBSERVATION = WINDOW.plusNanos(HORIZON);

    static ComparisonVisibility empty() {
        return awaitingCompletion(false);
    }

    static ComparisonVisibility awaitingCompletion(final boolean required) {
        return new ComparisonVisibility(-1, -1, 0, -1, 0, -1, 0, required, 0);
    }

    ComparisonVisibility poll(final long at, final boolean matches) {
        // A final in-flight request can finish just after the cap. It may only confirm
        // a suffix that was already eligible by the cap, never establish a late candidate.
        if ((firstAt < 0 && at > WINDOW.toNanos()) || (at > MAX_OBSERVATION.toNanos()
            && (observedThrough >= MAX_OBSERVATION.toNanos() || at > MAX_OBSERVATION.plusSeconds(6).toNanos()))) {
            return this;
        }
        final long first = firstAt < 0 && matches ? at : firstAt;
        final long unavailable = firstAt >= 0 && !matches && unavailableSince < 0
            ? observedThrough : unavailableSince;
        final long longest = unavailable < 0 ? longestUnavailable
            : Math.max(longestUnavailable, at - unavailable);
        return new ComparisonVisibility(first, matches ? (candidateAt < 0 ? at : candidateAt) : -1,
            at, completionAt, postFirstMatchFailures + (firstAt >= 0 && !matches ? 1 : 0),
            matches ? -1 : unavailable, longest, completionPending, matchingPolls + (matches ? 1 : 0));
    }

    ComparisonVisibility logCompletion(final long at) {
        return completion(at, completionPending);
    }

    ComparisonVisibility completion(final long at) {
        return completion(at, false);
    }

    private ComparisonVisibility completion(final long at, final boolean pending) {
        return new ComparisonVisibility(firstAt, candidateAt, observedThrough, Math.max(completionAt, at),
            postFirstMatchFailures, unavailableSince, longestUnavailable, pending, matchingPolls);
    }

    long observationDeadlineNanos() {
        if (firstAt < 0) {
            return WINDOW.toNanos();
        }
        if (completionPending || candidateAt < 0) {
            return MAX_OBSERVATION.toNanos();
        }
        return Math.min(MAX_OBSERVATION.toNanos(), Math.max(firstAt + HORIZON, Math.max(candidateAt, completionAt) + HOLD));
    }

    boolean confirmed() {
        return !completionPending && firstAt >= 0 && candidateAt >= 0
            && Math.max(candidateAt, completionAt) + HOLD <= MAX_OBSERVATION.toNanos()
            && observedThrough >= firstAt + HORIZON
            && observedThrough >= candidateAt + HOLD
            && (completionAt < 0 || observedThrough >= completionAt + HOLD);
    }

    Double firstVisibleMillis() {
        return firstAt < 0 ? null : firstAt / 1_000_000.0;
    }

    Double stableVisibleMillis() {
        return confirmed() ? candidateAt / 1_000_000.0 : null;
    }

    String outcome() {
        return confirmed() ? "stable" : firstAt >= 0 ? "stability-unconfirmed" : "not-visible";
    }
}
