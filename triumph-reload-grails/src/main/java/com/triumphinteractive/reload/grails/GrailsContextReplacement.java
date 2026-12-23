package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.RetiredClasses;

/** Replaces a running Grails application context and its application class loader. */
@FunctionalInterface
public interface GrailsContextReplacement {
    /** Replaces the current application. */
    RebuildOutcome replace(List<Path> changedSources);

    /** Attempts replacement using newly published output without automatic recovery. */
    default ContextReplacementOutcome replacePhase(final List<Path> changedSources) {
        return ContextReplacementOutcome.completed(replace(changedSources));
    }

    /** Runs replacement validation before discarding the state needed for recovery. */
    default ContextReplacementOutcome replacePhase(final List<Path> changedSources, final Runnable afterReplacement) {
        final ContextReplacementOutcome result = replacePhase(changedSources);
        if (!result.outcome().success()) {
            return result;
        }
        try {
            afterReplacement.run();
            return result;
        } catch (final RuntimeException failure) {
            return ContextReplacementOutcome.recoveryRequired(RebuildOutcome.failure(java.time.Duration.ZERO,
                "Grails replacement validation failed: " + failure.getMessage()));
        }
    }

    /**
     * Runs a replacement for a batch that contains deleted sources.
     *
     * <p>An implementation whose class loader also reads a Java output that the engine does not publish to
     * must remove the sibling classes there, and only while each file is still the verified one.</p>
     *
     * @param changedSources changed sources of the batch
     * @param retiredClasses verified classes by deleted source
     * @param afterReplacement validation that runs before recovery state is discarded
     */
    default ContextReplacementOutcome replacePhase(
        final List<Path> changedSources,
        final Map<Path, RetiredClasses> retiredClasses,
        final Runnable afterReplacement
    ) {
        return replacePhase(changedSources, afterReplacement);
    }

    /** Restarts the previous application after the engine restores its output. */
    default RebuildOutcome recover(final List<Path> changedSources) {
        return RebuildOutcome.failure(java.time.Duration.ZERO, "No Grails context recovery is pending.");
    }
}
