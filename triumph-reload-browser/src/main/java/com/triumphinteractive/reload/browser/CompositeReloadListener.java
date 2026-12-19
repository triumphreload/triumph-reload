package com.triumphinteractive.reload.browser;

import java.time.Duration;
import java.util.List;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.ReloadDecision;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;

/**
 * Forwards lifecycle callbacks to each listener. One listener failure does not skip the others,
 * so console reporting stays intact when browser feedback throws.
 */
public final class CompositeReloadListener implements ReloadListener {
    private final List<ReloadListener> listeners;

    /**
     * Creates a composite.
     *
     * @param listeners listeners in call order
     */
    public CompositeReloadListener(final ReloadListener... listeners) {
        this.listeners = List.of(listeners);
    }

    @Override
    public void onClassified(final ChangeSet set, final ReloadTier tier) {
        each(listener -> listener.onClassified(set, tier));
    }

    @Override
    public void onReloadStarted(final ReloadTier tier) {
        each(listener -> listener.onReloadStarted(tier));
    }

    @Override
    public void onReloadCompleted(final ReloadTier tier, final Duration duration) {
        each(listener -> listener.onReloadCompleted(tier, duration));
    }

    @Override
    public void onReloadCompleted(
        final ReloadTier tier,
        final boolean applied,
        final String detail,
        final Duration duration
    ) {
        each(listener -> listener.onReloadCompleted(tier, applied, detail, duration));
    }

    @Override
    public void onReloadFailed(final ReloadTier tier, final Throwable error) {
        each(listener -> listener.onReloadFailed(tier, error));
    }

    @Override
    public void onReloadDecided(final ReloadDecision decision) {
        each(listener -> listener.onReloadDecided(decision));
    }

    private void each(final java.util.function.Consumer<ReloadListener> callback) {
        for (final ReloadListener listener : listeners) {
            try {
                callback.accept(listener);
            } catch (final RuntimeException exception) {
                System.err.println("[triumph] reload listener failed: " + exception.getMessage());
            }
        }
    }
}
