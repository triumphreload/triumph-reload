package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.PublishedContent;
import com.triumphinteractive.reload.engine.ResourceEvictionHandler;

/** Routes tier 0 resource changes to Grails' GSP and tag-library caches. */
public final class GrailsResourceEvictionHandler implements ResourceEvictionHandler {
    private final GrailsRuntime runtime;
    private final ResourcePublisher resourcePublisher;
    private final GrailsPluginChangeBridge pluginChanges;
    private final AtomicReference<EvictionOutcome> lastOutcome = new AtomicReference<>();

    /**
     * Creates a Grails cache eviction handler.
     *
     * @param runtime active Grails runtime bridge
     */
    public GrailsResourceEvictionHandler(final GrailsRuntime runtime) {
        this(runtime, ResourcePublisher.rejectingUnmappedResources());
    }

    /**
     * Creates a Grails cache eviction handler that publishes changed resource bytes first.
     *
     * @param runtime active Grails runtime bridge
     * @param resourcePublisher publishes resources to runtime outputs
     */
    public GrailsResourceEvictionHandler(
        final GrailsRuntime runtime,
        final ResourcePublisher resourcePublisher
    ) {
        this(runtime, resourcePublisher, GrailsPluginChangeBridge.none());
    }

    /**
     * Creates a handler that publishes resources, evicts Triumph-owned caches, then notifies plugins.
     *
     * @param runtime active Grails runtime bridge
     * @param resourcePublisher publishes resources to runtime outputs
     * @param pluginChanges notifies plugins after publication, skipping paths Triumph already refreshed
     */
    public GrailsResourceEvictionHandler(
        final GrailsRuntime runtime,
        final ResourcePublisher resourcePublisher,
        final GrailsPluginChangeBridge pluginChanges
    ) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.resourcePublisher = Objects.requireNonNull(resourcePublisher, "resourcePublisher");
        this.pluginChanges = Objects.requireNonNull(pluginChanges, "pluginChanges");
    }

    /**
     * Evicts Grails template caches for the changed resource batch.
     *
     * @param changedResources immutable changed resources
     * @return a non-null truthful eviction outcome
     */
    @Override
    public EvictionOutcome evict(final List<Path> changedResources) {
        return evict(changedResources, content -> { });
    }

    /**
     * Evicts the same caches as {@link #evict(List)} and reports the published bytes and deletions.
     *
     * @param changedResources immutable changed resources
     * @param published receives what a successful eviction wrote to the runtime output
     * @return a non-null truthful eviction outcome
     */
    @Override
    public EvictionOutcome evict(final List<Path> changedResources, final Consumer<PublishedContent> published) {
        Objects.requireNonNull(published, "published");
        final long startedAt = System.nanoTime();
        final List<Path> resources = List.copyOf(Objects.requireNonNull(changedResources, "changedResources"));
        ResourcePublisher.PublishedResources publication = ResourcePublisher.PublishedResources.none();
        GrailsPluginChangeBridge.Dispatch pluginDispatch = GrailsPluginChangeBridge.Dispatch.none();
        boolean rollbackAttempted = false;
        try {
            publication = Objects.requireNonNull(resourcePublisher.publish(resources), "resource publication");
            final List<GrailsOperationResult> operations = new ArrayList<>();
            if (resources.stream().anyMatch(GrailsResourceEvictionHandler::isI18nResource)) {
                operations.add(Objects.requireNonNull(
                    runtime.evictMessageSourceCache(), "message-source eviction result"));
            }
            if (resources.stream().anyMatch(GrailsResourceEvictionHandler::isTemplateResource)) {
                operations.add(Objects.requireNonNull(
                    runtime.evictTemplateCaches(), "template eviction result"));
            }
            if (!operations.isEmpty()) {
                final GrailsOperationResult result = GrailsOperationResult.combine(operations);
                if (!result.successful() || result.completedCount() == 0) {
                    final String detail = !result.successful()
                        ? "Grails resource cache eviction degraded: " + String.join("; ", result.failures())
                        : "The active Grails context exposes no owning cache for the changed resources.";
                    rollbackAttempted = true;
                    return failAndRollback(publication, pluginDispatch, resources, result.completedCount(),
                        startedAt, detail);
                }
            }
            pluginDispatch = pluginChanges.dispatch(resources, List.of());
            final GrailsOperationResult plugins = pluginDispatch.result();
            if (!plugins.successful()) {
                rollbackAttempted = true;
                return failAndRollback(publication, pluginDispatch, resources, plugins.completedCount(), startedAt,
                    "Grails plugin refresh failed: " + String.join("; ", plugins.failures()));
            }
            publication.commit();
            published.accept(publication.publishedContent());
            if (operations.isEmpty()) {
                return record(EvictionOutcome.success(plugins.completedCount(), elapsed(startedAt),
                    "Published direct resources; no Grails framework cache owns this batch."));
            }
            final int cleared = GrailsOperationResult.combine(operations).completedCount();
            return record(EvictionOutcome.success(cleared, elapsed(startedAt),
                "Cleared " + cleared + " owning Grails cache(s)."));
        } catch (final ResourcePublicationException exception) {
            final String detail = "Grails resource publication failed: " + describe(exception.publicationFailure());
            if (exception.rollbackFailed()) {
                return record(EvictionOutcome.terminalFailure(0, elapsed(startedAt),
                    detail + "; resource rollback also failed: "
                        + describe(exception.rollbackFailure().orElseThrow())));
            }
            return record(EvictionOutcome.failure(0, elapsed(startedAt), detail));
        } catch (final IOException | RuntimeException exception) {
            return failAndRollback(publication, pluginDispatch, resources, 0, startedAt,
                "Grails resource publication or cache eviction failed: " + describe(exception));
        } catch (final Error error) {
            if (!FatalErrors.isFatal(error)) {
                return failAndRollback(publication, pluginDispatch, resources, 0, startedAt,
                    "Grails resource publication or cache eviction failed: " + describe(error));
            }
            // The error must reach the engine, but the rejected files must not stay published.
            if (!rollbackAttempted) {
                try {
                    publication.rollback();
                } catch (final IOException | RuntimeException | Error rollbackFailure) {
                    FatalErrors.combine(error, rollbackFailure);
                }
            }
            throw error;
        }
    }

    /**
     * Returns the most recent eviction outcome recorded by this handler.
     *
     * @return a non-null optional containing the latest outcome after an eviction attempt
     */
    public Optional<EvictionOutcome> lastOutcome() {
        return Optional.ofNullable(lastOutcome.get());
    }

    private EvictionOutcome record(final EvictionOutcome outcome) {
        lastOutcome.set(outcome);
        return outcome;
    }

    private EvictionOutcome failAndRollback(
        final ResourcePublisher.PublishedResources publication,
        final GrailsPluginChangeBridge.Dispatch pluginDispatch,
        final List<Path> resources,
        final int clearedCacheCount,
        final long startedAt,
        final String detail
    ) {
        Throwable rollbackFailure = null;
        try {
            publication.rollback();
        } catch (final Throwable failure) {
            FatalErrors.rethrow(failure);
            rollbackFailure = failure;
        }
        final GrailsOperationResult reconciliation = reconcileOwningCaches(resources);
        final GrailsOperationResult pluginRestore = rollbackFailure != null
            ? GrailsOperationResult.completed(0)
            : renotifyPlugins(pluginDispatch, publication);
        if (rollbackFailure != null || !reconciliation.successful() || !pluginRestore.successful()) {
            final List<String> terminalFailures = new ArrayList<>();
            if (rollbackFailure != null) {
                terminalFailures.add("resource rollback failed: " + describe(rollbackFailure));
            }
            terminalFailures.addAll(reconciliation.failures());
            if (!pluginRestore.successful()) {
                terminalFailures.add("plugin re-notification after rollback failed, plugin state is at the"
                    + " rejected generation: " + String.join("; ", pluginRestore.failures()));
            }
            return record(EvictionOutcome.terminalFailure(clearedCacheCount, elapsed(startedAt),
                detail + "; " + String.join("; ", terminalFailures)));
        }
        return record(EvictionOutcome.failure(clearedCacheCount, elapsed(startedAt), detail));
    }

    private static GrailsOperationResult renotifyPlugins(
        final GrailsPluginChangeBridge.Dispatch pluginDispatch,
        final ResourcePublisher.PublishedResources publication
    ) {
        try {
            return Objects.requireNonNull(pluginDispatch.renotifyAfterRollback(publication), "plugin re-notification result");
        } catch (final Throwable failure) {
            FatalErrors.rethrow(failure);
            return GrailsOperationResult.failed(describe(failure));
        }
    }

    private GrailsOperationResult reconcileOwningCaches(final List<Path> resources) {
        final List<GrailsOperationResult> reconciliations = new ArrayList<>();
        if (resources.stream().anyMatch(GrailsResourceEvictionHandler::isI18nResource)) {
            reconciliations.add(reconcile("message-source cache reconciliation", runtime::evictMessageSourceCache));
        }
        if (resources.stream().anyMatch(GrailsResourceEvictionHandler::isTemplateResource)) {
            reconciliations.add(reconcile("template cache reconciliation", runtime::evictTemplateCaches));
        }
        return GrailsOperationResult.combine(reconciliations);
    }

    private static GrailsOperationResult reconcile(
        final String operation,
        final Supplier<GrailsOperationResult> reconciliation
    ) {
        try {
            final GrailsOperationResult result = Objects.requireNonNull(reconciliation.get(), operation + " result");
            return result.successful() ? result : GrailsOperationResult.failed(
                operation + " failed: " + String.join("; ", result.failures()));
        } catch (final Throwable failure) {
            // An escaping linkage error would look like an ordinary failure although the cache is stale.
            FatalErrors.rethrow(failure);
            return GrailsOperationResult.failed(operation + " failed: " + describe(failure));
        }
    }

    private static boolean isI18nResource(final Path path) {
        final String filename = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return filename.endsWith(".properties")
            && (filename.startsWith("messages") || hasDirectory(path, "i18n"));
    }

    private static boolean isTemplateResource(final Path path) {
        final String filename = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return filename.endsWith(".gsp");
    }

    private static boolean hasDirectory(final Path path, final String directory) {
        for (final Path part : path) {
            if (part.toString().equalsIgnoreCase(directory)) {
                return true;
            }
        }
        return false;
    }

    private static Duration elapsed(final long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    private static String describe(final Throwable failure) {
        final String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }
}
