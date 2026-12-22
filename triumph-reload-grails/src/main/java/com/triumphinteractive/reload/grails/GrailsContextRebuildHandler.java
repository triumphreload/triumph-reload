package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.RetiredClasses;
import com.triumphinteractive.reload.engine.TransactionalContextRebuildHandler;

/**
 * Bridges engine structural-change callbacks to the Grails refresh sequencer.
 */
public final class GrailsContextRebuildHandler implements TransactionalContextRebuildHandler {
    private final GrailsRefreshSequencer sequencer;
    private final GrailsRuntime runtime;
    private final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver;
    private final GrailsContextReplacement contextReplacement;
    private final GrailsPluginChangeBridge pluginChanges;

    /**
     * Creates a handler using a caller-supplied path-to-artefact resolver.
     *
     * @param sequencer Grails refresh sequencer
     * @param runtime framework runtime bridge
     * @param artefactResolver resolves engine paths to Grails artefacts
     */
    public GrailsContextRebuildHandler(
        final GrailsRefreshSequencer sequencer,
        final GrailsRuntime runtime,
        final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver
    ) {
        this(sequencer, runtime, artefactResolver, new GrailsContextReplacement() {
            @Override
            public RebuildOutcome replace(final List<Path> changed) {
                return RebuildOutcome.failure(Duration.ZERO, "Grails context replacement is not configured.");
            }
        });
    }

    /**
     * Creates a handler that executes a fresh Grails context replacement when required.
     *
     * @param sequencer Grails refresh sequencer
     * @param runtime framework runtime bridge
     * @param artefactResolver resolves engine paths to Grails artefacts
     * @param contextReplacement fresh context and classloader replacement
     */
    public GrailsContextRebuildHandler(
        final GrailsRefreshSequencer sequencer,
        final GrailsRuntime runtime,
        final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver,
        final GrailsContextReplacement contextReplacement
    ) {
        this(sequencer, runtime, artefactResolver, contextReplacement, GrailsPluginChangeBridge.none());
    }

    /**
     * Creates a handler that replaces the context when required and otherwise notifies watched plugins.
     *
     * @param sequencer Grails refresh sequencer
     * @param runtime framework runtime bridge
     * @param artefactResolver resolves engine paths to Grails artefacts
     * @param contextReplacement fresh context and classloader replacement
     * @param pluginChanges notifies plugins after an in-place Triumph refresh
     */
    public GrailsContextRebuildHandler(
        final GrailsRefreshSequencer sequencer,
        final GrailsRuntime runtime,
        final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver,
        final GrailsContextReplacement contextReplacement,
        final GrailsPluginChangeBridge pluginChanges
    ) {
        this.sequencer = Objects.requireNonNull(sequencer, "sequencer");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.artefactResolver = Objects.requireNonNull(artefactResolver, "artefactResolver");
        this.contextReplacement = Objects.requireNonNull(contextReplacement, "contextReplacement");
        this.pluginChanges = Objects.requireNonNull(pluginChanges, "pluginChanges");
    }

    /**
     * Domain, URL mapping, and BootStrap sources rebuild through {@code GrailsApp.run} before any
     * in-place redefine.
     *
     * <p>A body-only domain, UrlMappings, or BootStrap class would otherwise classify as
     * {@code IN_PLACE}. MappingContext, Hibernate metamodel, and the URL mappings holder live in
     * the replacement context. BootStrap init and destroy run only on context startup and
     * shutdown, so a body redefine would leave the previous init side effects in place.</p>
     */
    @Override
    public boolean requiresRebuild(final List<Path> changedSources) {
        return List.copyOf(Objects.requireNonNull(changedSources, "changedSources")).stream()
            .anyMatch(source -> GrailsReloadPolicies.forType(ArtefactClassifier.classify(source), false)
                .requiresContextRebuild());
    }

    /**
     * Reports the Grails rebuild boundary selected for the engine batch.
     *
     * <p>The runtime bridge deliberately does no partial in-place work when the report requires
     * context replacement. Context/classloader replacement is owned by the engine host.</p>
     *
     * @param changedSources changed sources supplied by the engine
     * @return a non-null engine rebuild outcome
     */
    @Override
    public ContextReplacementOutcome replace(final List<Path> changedSources) {
        return replaceContext(changedSources, null);
    }

    /**
     * Reports the Grails rebuild boundary for a batch with deleted sources.
     *
     * <p>A removed class can only leave a running application with its class loader, so the context is
     * replaced even when the artefact policies would allow an in-place refresh.</p>
     */
    @Override
    public ContextReplacementOutcome replace(
        final List<Path> changedSources,
        final Map<Path, RetiredClasses> retiredClasses
    ) {
        return replaceContext(changedSources, Map.copyOf(Objects.requireNonNull(retiredClasses, "retiredClasses")));
    }

    private ContextReplacementOutcome replaceContext(
        final List<Path> changedSources,
        final Map<Path, RetiredClasses> retiredClasses
    ) {
        final long startedAt = System.nanoTime();
        final List<Path> sources = List.copyOf(Objects.requireNonNull(changedSources, "changedSources"));
        final List<GrailsRefreshSequencer.ChangedArtefact> artefacts = List.copyOf(
            Objects.requireNonNull(artefactResolver.apply(sources), "artefactResolver result"));
        final ClassChangeTrackingRuntime tracked = new ClassChangeTrackingRuntime(runtime);
        final GrailsRefreshSequencer.RefreshReport report = sequencer.refresh(artefacts, tracked);
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        if (report.jvmRestartRequired()) {
            return ContextReplacementOutcome.completed(
                RebuildOutcome.failure(duration, "Grails reload requires JVM restart."));
        }
        final boolean classesRetired = retiredClasses != null
            && retiredClasses.values().stream().anyMatch(retired -> !retired.names().isEmpty());
        if (report.contextRebuildRequired() || classesRetired) {
            final Runnable afterReplacement = () -> {
                final GrailsOperationResult plugins = pluginChanges.notifyRebuiltConfig(sources);
                if (!plugins.successful()) {
                    throw new IllegalStateException("Grails plugin refresh failed: " + String.join("; ", plugins.failures()));
                }
            };
            final ContextReplacementOutcome outcome = Objects.requireNonNull(retiredClasses == null
                ? contextReplacement.replacePhase(sources, afterReplacement)
                : contextReplacement.replacePhase(sources, retiredClasses, afterReplacement),
                "contextReplacement result");
            if (outcome.outcome().success()
                && DefaultGrailsRuntime.liveMessageRereadRequested()
                && runtime instanceof DefaultGrailsRuntime grailsRuntime) {
                grailsRuntime.enableLiveMessageReread();
            }
            return outcome;
        }
        if (report.degraded()) {
            final RebuildOutcome failure = RebuildOutcome.failure(duration,
                "Grails refresh degraded; failed steps: " + String.join(" | ", report.failedSteps()));
            return tracked.attempted() ? ContextReplacementOutcome.recoveryRequired(failure)
                : ContextReplacementOutcome.completed(failure);
        }
        final GrailsOperationResult plugins = tracked.dispatch(pluginChanges, sources, artefacts).result();
        if (!plugins.successful()) {
            return ContextReplacementOutcome.recoveryRequired(RebuildOutcome.failure(duration,
                "Grails plugin refresh failed: " + String.join("; ", plugins.failures())));
        }
        return ContextReplacementOutcome.completed(
            RebuildOutcome.success(duration, "Grails refresh completed in place."));
    }

    @Override
    public RebuildOutcome recover(final List<Path> changedSources) {
        final List<Path> sources = List.copyOf(Objects.requireNonNull(changedSources, "changedSources"));
        final RebuildOutcome outcome = Objects.requireNonNull(
            contextReplacement.recover(sources), "contextRecovery result");
        if (outcome.success()
            && DefaultGrailsRuntime.liveMessageRereadRequested()
            && runtime instanceof DefaultGrailsRuntime grailsRuntime) {
            grailsRuntime.enableLiveMessageReread();
        }
        return outcome;
    }
}
