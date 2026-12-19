package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Performs result-bearing framework refresh work after successful class redefinition. */
@FunctionalInterface
public interface PostRedefinitionHandler {
    /** Holds framework lookup locks across JVM mutation and metadata publication. */
    default RedefinitionScope beforeRedefinition(final List<Path> changedSources) {
        return () -> { };
    }

    /**
     * Plans a single compiled body change against a prior compiler snapshot or observed Java class bytes.
     * The byte arrays are private copies. All other changes use the normal framework scope.
     */
    default RedefinitionScope beforeBodyRedefinition(final List<Path> sources, final Class<?> owner,
        final byte[] previous, final byte[] candidate) {
        return beforeRedefinition(sources);
    }

    /** A single body change with one direct subclass whose JVM replacement is byte-identical. */
    default RedefinitionScope beforeBodyRedefinition(final List<Path> sources, final Class<?> owner,
        final byte[] previous, final byte[] candidate, final Class<?> unchangedSubclass) {
        return beforeRedefinition(sources);
    }

    /** A certified stateless GORM finder addition whose service family is validated separately. */
    default RedefinitionScope beforeFinderRedefinition(final List<Path> changedSources,
        final EnhancedRedefinitionRequest request) {
        return beforeRedefinition(changedSources);
    }

    /** A thread-confined framework lookup fence with non-throwing release. */
    @FunctionalInterface
    interface RedefinitionScope extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Refreshes framework state for successfully redefined sources.
     *
     * @param changedSources changed source paths whose classes were redefined
     * @return a non-null outcome that can downgrade the overall reload
     */
    PostRedefinitionOutcome afterRedefinition(List<Path> changedSources);

    /** Refreshes an atomic engine transaction with its exact approval request and redefined class identities. */
    default PostRedefinitionOutcome afterRedefinition(
        final List<Path> changedSources,
        final Optional<EnhancedRedefinitionRequest> request,
        final List<Class<?>> redefinedClasses
    ) {
        return afterRedefinition(changedSources);
    }

    /** Notifies framework observers after publication when no affected classes were loaded or redefined. */
    default PostRedefinitionOutcome afterPublication(final List<Path> changedSources) {
        return PostRedefinitionOutcome.success(java.time.Duration.ZERO, "No publication-only framework refresh required.");
    }

    /** Reconciles framework effects after class/output rollback; failure makes further reloads unsafe. */
    default PostRedefinitionOutcome afterRollback(final List<Path> changedSources) {
        return PostRedefinitionOutcome.success(java.time.Duration.ZERO, "No framework rollback reconciliation required.");
    }
}
