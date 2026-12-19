package com.triumphinteractive.reload.core;

import java.time.Duration;
import java.util.Objects;

/**
 * One terminal reload decision: classified tier, selected tier, enhanced-gate outcome, and mutation.
 *
 * <p>{@code denyReason} is empty when enhanced redefinition was not considered or was allowed.
 * {@code mutationAttempted} is {@code true} only after live class bytes were submitted to
 * redefinition.</p>
 */
public record ReloadDecision(
    ReloadTier classifiedTier,
    ReloadTier selectedTier,
    boolean enhancedCandidate,
    boolean enhancedSupported,
    boolean policyAllowed,
    String denyReason,
    boolean mutationAttempted,
    boolean applied,
    String detail,
    Duration duration
) {
    /** No enhanced denial; the gate was not used or the policy allowed the request. */
    public static final String DENY_NONE = "";
    /** Structural batch was not an enhanced-redefinition candidate. */
    public static final String DENY_NOT_CANDIDATE = "not-an-enhanced-candidate";
    /** The executing VM does not support enhanced class redefinition. */
    public static final String DENY_UNSUPPORTED_RUNTIME = "enhanced-redefinition-unsupported";
    /** An enhanced policy rejected the request before mutation. */
    public static final String DENY_POLICY = "enhanced-policy-denied";
    /** An enhanced policy threw; the request is denied. */
    public static final String DENY_POLICY_FAILED = "enhanced-policy-failed";

    /** Creates a validated reload decision. */
    public ReloadDecision {
        classifiedTier = Objects.requireNonNull(classifiedTier, "classifiedTier");
        selectedTier = Objects.requireNonNull(selectedTier, "selectedTier");
        denyReason = Objects.requireNonNull(denyReason, "denyReason");
        detail = Objects.requireNonNull(detail, "detail");
        duration = Objects.requireNonNull(duration, "duration");
    }
}
