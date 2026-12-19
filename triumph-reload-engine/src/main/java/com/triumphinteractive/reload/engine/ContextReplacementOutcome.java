package com.triumphinteractive.reload.engine;

import java.util.Objects;

/** Result of attempting the replacement phase of a transactional context rebuild. */
public record ContextReplacementOutcome(RebuildOutcome outcome, boolean recoveryRequired) {
    /** Validates phase invariants. */
    public ContextReplacementOutcome {
        Objects.requireNonNull(outcome, "outcome");
        if (outcome.success() && recoveryRequired) {
            throw new IllegalArgumentException("Successful replacement cannot require recovery");
        }
    }

    /** Creates a completed replacement result. */
    public static ContextReplacementOutcome completed(final RebuildOutcome outcome) {
        return new ContextReplacementOutcome(outcome, false);
    }

    /** Creates a failed replacement result that requires output rollback before recovery. */
    public static ContextReplacementOutcome recoveryRequired(final RebuildOutcome outcome) {
        return new ContextReplacementOutcome(outcome, true);
    }
}
