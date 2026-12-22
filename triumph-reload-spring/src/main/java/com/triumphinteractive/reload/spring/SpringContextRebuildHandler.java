package com.triumphinteractive.reload.spring;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import com.triumphinteractive.reload.engine.ContextRebuildHandler;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.TransactionalContextRebuildHandler;

/**
 * Adapts Spring's fresh-context rebuilding lifecycle to the framework-neutral reload-engine SPI.
 */
public final class SpringContextRebuildHandler implements TransactionalContextRebuildHandler {
    private final ContextRebuilder contextRebuilder;
    private final Function<List<Path>, ContextRebuilder.RebuildRequest> requestFactory;
    private final Runnable cancellation;
    private ContextRebuilder.RebuildRequest pendingRecovery;
    private String pendingReplacementFailure;

    /**
     * Creates a Spring context rebuild handler.
     *
     * @param contextRebuilder rebuilder that enforces Spring's one-refresh constraint
     * @param requestFactory factory for a fresh-context request for each changed source batch
     */
    public SpringContextRebuildHandler(
        final ContextRebuilder contextRebuilder,
        final Function<List<Path>, ContextRebuilder.RebuildRequest> requestFactory
    ) {
        this(contextRebuilder, requestFactory, () -> { });
    }

    /**
     * Creates a handler whose rebuild can be cancelled.
     *
     * @param cancellation ends the rebuild that is under way, without waiting for it
     */
    SpringContextRebuildHandler(
        final ContextRebuilder contextRebuilder,
        final Function<List<Path>, ContextRebuilder.RebuildRequest> requestFactory,
        final Runnable cancellation
    ) {
        this.contextRebuilder = Objects.requireNonNull(contextRebuilder, "contextRebuilder");
        this.requestFactory = Objects.requireNonNull(requestFactory, "requestFactory");
        this.cancellation = Objects.requireNonNull(cancellation, "cancellation");
    }

    /** Not synchronized, because the rebuild that it ends holds the lock. */
    @Override
    public void cancelRebuild() {
        cancellation.run();
    }

    /**
     * Rebuilds Spring using a newly created context and maps its result to the engine SPI.
     *
     * @param changedSources immutable source paths in the structural reload batch
     * @return a non-null engine rebuild outcome
     */
    @Override
    public synchronized ContextReplacementOutcome replace(final List<Path> changedSources) {
        final List<Path> sources = List.copyOf(Objects.requireNonNull(changedSources, "changedSources"));
        final ContextRebuilder.RebuildRequest request = Objects.requireNonNull(
            requestFactory.apply(sources), "requestFactory returned null");
        final ContextRebuilder.ReplacementAttempt attempt = contextRebuilder.replace(request);
        final RebuildOutcome outcome = map(attempt.result());
        if (attempt.recoveryRequired()) {
            pendingRecovery = request;
            pendingReplacementFailure = attempt.result().failureReason();
            return ContextReplacementOutcome.recoveryRequired(outcome, attempt.recoverableOverflow());
        }
        pendingRecovery = null;
        pendingReplacementFailure = null;
        return ContextReplacementOutcome.completed(outcome);
    }

    @Override
    public synchronized RebuildOutcome recover(final List<Path> changedSources) {
        if (pendingRecovery == null) {
            return RebuildOutcome.failure(java.time.Duration.ZERO, "No Spring context recovery is pending");
        }
        final ContextRebuilder.RebuildRequest request = pendingRecovery;
        final String replacementFailure = pendingReplacementFailure;
        pendingRecovery = null;
        pendingReplacementFailure = null;
        return map(contextRebuilder.recover(request, replacementFailure));
    }

    private static RebuildOutcome map(final RebuildResult result) {
        final String cacheDetail = result.cachedDefinitionSnapshotMeasured()
            ? "bean-definition snapshot cache hit=" + result.cachedDefinitionSnapshotHit()
            : "bean-definition snapshot cache not measured";
        if (result.success()) {
            return RebuildOutcome.success(
                result.duration(),
                "Rebuilt Spring context with " + result.beanDefinitionCount() + " bean definition(s); " + cacheDetail + '.');
        }
        return RebuildOutcome.failure(
            result.duration(),
            "Spring context rebuild failed; " + cacheDetail + ": " + result.failureReason());
    }
}
