package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiPredicate;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.PostRedefinitionHandler;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

/**
 * Clears GORM data-service dispatch caches, then forwards each post-redefinition callback.
 *
 * <p>Override every non-static {@link PostRedefinitionHandler} method and forward it to the
 * delegate. An inherited interface default does not call the delegate, so a lambda or a partial
 * implementation silently drops callbacks such as {@code afterPublication} and
 * {@code afterRollback}. Do not inherit those defaults.
 * The reflection test fails until each new method is overridden.</p>
 */
public final class GormDataServiceRefreshingHandler implements PostRedefinitionHandler {
    private final BiPredicate<Optional<EnhancedRedefinitionRequest>, List<Class<?>>> refreshAfterRedefinition;
    private final Runnable clearApproval;
    private final boolean verifiesGormFamily;
    private final PostRedefinitionHandler delegate;

    /**
     * Creates a handler that invalidates the approved GORM data-service family before delegating.
     *
     * @param dataServicePolicy policy holding the family approved for the last in-place redefine
     * @param delegate remaining framework refresh, invoked after invalidation for {@code afterRedefinition}
     */
    public GormDataServiceRefreshingHandler(
        final GrailsGormDataServiceEnhancedRedefinitionPolicy dataServicePolicy,
        final PostRedefinitionHandler delegate
    ) {
        this(Objects.requireNonNull(dataServicePolicy, "dataServicePolicy")::tryRefreshAfterRedefinition,
            dataServicePolicy::clearApproval, delegate, true);
    }

    /** Test seam for callback ordering and forwarding. */
    GormDataServiceRefreshingHandler(
        final Runnable refreshAfterRedefinition,
        final PostRedefinitionHandler delegate
    ) {
        this((request, types) -> {
            refreshAfterRedefinition.run();
            return true;
        }, () -> { }, delegate, false);
    }

    private GormDataServiceRefreshingHandler(
        final BiPredicate<Optional<EnhancedRedefinitionRequest>, List<Class<?>>> refreshAfterRedefinition,
        final Runnable clearApproval,
        final PostRedefinitionHandler delegate, final boolean verifiesGormFamily
    ) {
        this.verifiesGormFamily = verifiesGormFamily;
        this.refreshAfterRedefinition = Objects.requireNonNull(refreshAfterRedefinition, "refreshAfterRedefinition");
        this.clearApproval = Objects.requireNonNull(clearApproval, "clearApproval");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public RedefinitionScope beforeBodyRedefinition(final List<Path> sources, final Class<?> owner,
        final byte[] previous, final byte[] candidate) {
        return delegate.beforeBodyRedefinition(sources, owner, previous, candidate);
    }

    @Override
    public RedefinitionScope beforeBodyRedefinition(final List<Path> sources, final Class<?> owner,
        final byte[] previous, final byte[] candidate, final Class<?> unchangedSubclass) {
        return delegate.beforeBodyRedefinition(sources, owner, previous, candidate, unchangedSubclass);
    }

    @Override
    public RedefinitionScope beforeRedefinition(final List<Path> changedSources) {
        return delegate.beforeRedefinition(changedSources);
    }

    @Override
    public RedefinitionScope beforeFinderRedefinition(final List<Path> changedSources,
        final EnhancedRedefinitionRequest request) {
        return delegate.beforeFinderRedefinition(changedSources, request);
    }

    @Override
    public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
        refreshAfterRedefinition.test(Optional.empty(), List.of());
        return delegate.afterRedefinition(changedSources);
    }

    @Override
    public PostRedefinitionOutcome afterRedefinition(
        final List<Path> changedSources,
        final Optional<EnhancedRedefinitionRequest> request,
        final List<Class<?>> redefinedClasses
    ) {
        final boolean matched = refreshAfterRedefinition.test(request, redefinedClasses);
        if (verifiesGormFamily && request.isPresent() && request.orElseThrow().statelessGormFinder()) {
            if (!matched) {
                return PostRedefinitionOutcome.contextRebuild(java.time.Duration.ZERO,
                    "Redefined classes did not match the approved GORM service family.");
            }
            if (delegate instanceof GrailsPostRedefinitionHandler grails) {
                return grails.afterFrameworkRefresh(changedSources, request, redefinedClasses, true);
            }
        }
        return delegate.afterRedefinition(changedSources, request, redefinedClasses);
    }

    @Override
    public PostRedefinitionOutcome afterPublication(final List<Path> changedSources) {
        clearApproval.run();
        return delegate.afterPublication(changedSources);
    }

    @Override
    public PostRedefinitionOutcome afterRollback(final List<Path> changedSources) {
        clearApproval.run();
        return delegate.afterRollback(changedSources);
    }
}
