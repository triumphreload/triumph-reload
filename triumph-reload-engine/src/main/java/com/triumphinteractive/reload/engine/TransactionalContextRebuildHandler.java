package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Optional two-phase context rebuild SPI for frameworks that can restore the previous context.
 * Recovery is invoked only after the engine has restored the previously published class output.
 */
public interface TransactionalContextRebuildHandler extends ContextRebuildHandler {
    /** Attempts to replace the current context using the newly published output. */
    ContextReplacementOutcome replace(List<Path> changedSources);

    /**
     * Attempts to replace the current context, with the classes of every deleted source in the batch.
     *
     * <p>A framework whose class loader also reads outputs that the engine does not publish to must
     * remove the {@linkplain RetiredClasses#siblings() sibling classes} there, and must check that each
     * file is still the verified one. No names mean the source is known to have left no class.</p>
     *
     * @param changedSources immutable source paths in the reload batch
     * @param retiredClasses classes by deleted source, verified by the engine
     */
    default ContextReplacementOutcome replace(
        final List<Path> changedSources,
        final Map<Path, RetiredClasses> retiredClasses
    ) {
        return replace(changedSources);
    }

    /** Restores a context using the previous output after replacement failed. */
    RebuildOutcome recover(List<Path> changedSources);

    /** Adapts this transactional handler to the legacy one-call SPI. */
    @Override
    default RebuildOutcome rebuild(final List<Path> changedSources) {
        final ContextReplacementOutcome replacement = replace(changedSources);
        return replacement.recoveryRequired()
            ? replacement.recover(() -> recover(changedSources)) : replacement.outcome();
    }
}
