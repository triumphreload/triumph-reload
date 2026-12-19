package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;

/**
 * Optional two-phase context rebuild SPI for frameworks that can restore the previous context.
 * Recovery is invoked only after the engine has restored the previously published class output.
 */
public interface TransactionalContextRebuildHandler extends ContextRebuildHandler {
    /** Attempts to replace the current context using the newly published output. */
    ContextReplacementOutcome replace(List<Path> changedSources);

    /** Restores a context using the previous output after replacement failed. */
    RebuildOutcome recover(List<Path> changedSources);

    /** Adapts this transactional handler to the legacy one-call SPI. */
    @Override
    default RebuildOutcome rebuild(final List<Path> changedSources) {
        final ContextReplacementOutcome replacement = replace(changedSources);
        return replacement.recoveryRequired() ? recover(changedSources) : replacement.outcome();
    }
}
