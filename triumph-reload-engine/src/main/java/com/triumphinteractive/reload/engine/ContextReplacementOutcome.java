package com.triumphinteractive.reload.engine;

import com.triumphinteractive.reload.core.FatalErrors;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Result of attempting the replacement phase of a transactional context rebuild.
 *
 * @param outcome result to report
 * @param recoveryRequired whether the engine must restore output and then recover the previous context
 * @param terminal whether the handler left application output in a state that only a JVM restart repairs
 * @param recoverableOverflow stack overflow of the application that required the recovery, or null. It stays
 *     recoverable only while the output rollback and the recovery succeed.
 */
public record ContextReplacementOutcome(
    RebuildOutcome outcome,
    boolean recoveryRequired,
    boolean terminal,
    StackOverflowError recoverableOverflow
) {
    /** Validates phase invariants. */
    public ContextReplacementOutcome {
        Objects.requireNonNull(outcome, "outcome");
        if (outcome.success() && recoveryRequired) {
            throw new IllegalArgumentException("Successful replacement cannot require recovery");
        }
        if (terminal && (outcome.success() || recoveryRequired)) {
            throw new IllegalArgumentException("Terminal replacement must be a failure without recovery");
        }
        if (recoverableOverflow != null && !recoveryRequired) {
            throw new IllegalArgumentException("Only a replacement that requires recovery can keep a stack overflow");
        }
    }

    /** Creates a result that does not require a JVM restart. */
    public ContextReplacementOutcome(final RebuildOutcome outcome, final boolean recoveryRequired) {
        this(outcome, recoveryRequired, false, null);
    }

    /** Creates a failed replacement result that no recovery can repair. */
    public static ContextReplacementOutcome terminal(final RebuildOutcome outcome) {
        return new ContextReplacementOutcome(outcome, false, true, null);
    }

    /** Creates a completed replacement result. */
    public static ContextReplacementOutcome completed(final RebuildOutcome outcome) {
        return new ContextReplacementOutcome(outcome, false);
    }

    /** Creates a failed replacement result that requires output rollback before recovery. */
    public static ContextReplacementOutcome recoveryRequired(final RebuildOutcome outcome) {
        return recoveryRequired(outcome, null);
    }

    /**
     * Creates a failed replacement result that keeps the stack overflow which caused it.
     *
     * @param outcome failed replacement
     * @param recoverableOverflow stack overflow to throw if the rollback or the recovery fails, or null
     */
    public static ContextReplacementOutcome recoveryRequired(
        final RebuildOutcome outcome,
        final StackOverflowError recoverableOverflow
    ) {
        return new ContextReplacementOutcome(outcome, true, false, recoverableOverflow);
    }

    /**
     * Runs the recovery of the previous context. When it fails, a kept stack overflow is thrown instead.
     *
     * @param recovery recovery that runs after the output rollback
     * @return the outcome of the recovery, which is successful whenever a stack overflow was kept
     */
    public RebuildOutcome recover(final Supplier<RebuildOutcome> recovery) {
        final RebuildOutcome recovered;
        try {
            recovered = Objects.requireNonNull(recovery.get(), "Transactional context recovery returned null");
        } catch (final Throwable failure) {
            FatalErrors.rethrowAfterFailedRecovery(recoverableOverflow, failure);
            throw failure;
        }
        if (!recovered.success()) {
            FatalErrors.rethrowAfterFailedRecovery(recoverableOverflow, new IllegalStateException(recovered.detail()));
        }
        return recovered;
    }
}
