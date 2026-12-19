package com.triumphinteractive.reload.engine;

import java.util.List;

/** Decides whether one complete structural-change batch may use enhanced redefinition. */
@FunctionalInterface
public interface EnhancedRedefinitionPolicy {
    /**
     * Returns whether the described batch may mutate live class output and loaded classes.
     *
     * @param request complete immutable structural-change request
     * @return {@code true} only when the complete batch is approved
     */
    boolean allows(EnhancedRedefinitionRequest request);

    /** Read-only post-mutation check. A veto requires context replacement, not byte rollback. */
    default boolean allowsAfterRedefinition(final EnhancedRedefinitionRequest request) {
        return true;
    }

    /** Returns a policy that denies every request. */
    static EnhancedRedefinitionPolicy denyAll() {
        return request -> false;
    }

    /**
     * Returns a fail-closed policy that requires every structural class change to be permitted by
     * at least one delegate. Body-only companion changes remain in the atomic redefine batch but do
     * not need framework approval.
     */
    static EnhancedRedefinitionPolicy anyOf(final EnhancedRedefinitionPolicy... policies) {
        if (policies == null || policies.length == 0) {
            return denyAll();
        }
        final EnhancedRedefinitionPolicy[] delegates = policies.clone();
        return new EnhancedRedefinitionPolicy() {
            @Override public boolean allows(final EnhancedRedefinitionRequest request) {
                return request == null ? anyDelegateAllows(delegates, null)
                    : request.generatedOutputChanges().isEmpty()
                        && request.classChanges().stream().filter(change -> change.delta().structural()).findAny().isPresent()
                        && request.classChanges().stream()
                            .filter(change -> change.delta().structural())
                            .allMatch(change -> anyDelegateAllows(delegates, new EnhancedRedefinitionRequest(
                                request.classifiedTier(), List.of(change.owningSource()), List.of(change))));
            }

            @Override public boolean allowsAfterRedefinition(final EnhancedRedefinitionRequest request) {
                for (final EnhancedRedefinitionPolicy delegate : delegates) {
                    if (delegate != null && !delegate.allowsAfterRedefinition(request)) {
                        return false;
                    }
                }
                return true;
            }
        };
    }

    private static boolean anyDelegateAllows(
        final EnhancedRedefinitionPolicy[] delegates,
        final EnhancedRedefinitionRequest request
    ) {
        for (final EnhancedRedefinitionPolicy policy : delegates) {
            if (policy == null) {
                continue;
            }
            try {
                if (policy.allows(request)) {
                    return true;
                }
            } catch (final RuntimeException | LinkageError ignored) {
                // Each delegate is independently fail-closed.
            }
        }
        return false;
    }
}
