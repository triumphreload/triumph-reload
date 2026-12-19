package com.triumphinteractive.reload.core;

import java.time.Duration;

/**
 * Observes reload classification and execution lifecycle events.
 *
 * <p>Listeners must preserve the safety rule that uncertain classification fails upward and
 * must never reinterpret a selected tier as a less disruptive action.</p>
 */
public interface ReloadListener {
    /**
     * Receives the tier selected for a change set.
     *
     * @param set the classified changes
     * @param tier the selected safe tier
     */
    default void onClassified(final ChangeSet set, final ReloadTier tier) {
    }

    /**
     * Receives notification that a reload began.
     *
     * @param tier the selected safe tier
     */
    default void onReloadStarted(final ReloadTier tier) {
    }

    /**
     * Receives notification that a reload completed.
     *
     * @param tier the selected safe tier
     * @param duration elapsed reload duration
     */
    default void onReloadCompleted(final ReloadTier tier, final Duration duration) {
    }

    /**
     * Receives the complete terminal outcome of a reload.
     *
     * <p>The default preserves source compatibility for listeners that only observe tier and
     * duration. Listeners that report application state should override this method instead of
     * inferring success from the selected tier.</p>
     *
     * @param tier the selected safe tier
     * @param applied whether the changed behavior was applied
     * @param detail terminal outcome detail
     * @param duration elapsed reload duration
     */
    default void onReloadCompleted(
        final ReloadTier tier,
        final boolean applied,
        final String detail,
        final Duration duration
    ) {
        onReloadCompleted(tier, duration);
    }

    /**
     * Receives notification that a reload failed.
     *
     * @param tier the selected safe tier
     * @param error the failure
     */
    default void onReloadFailed(final ReloadTier tier, final Throwable error) {
    }

    /**
     * Receives the structured terminal decision for one reload.
     *
     * <p>The default is a no-op so existing listeners keep compiling. Listeners that explain
     * deny-by-default should override this instead of parsing {@code detail}.</p>
     *
     * @param decision classified tier, selected tier, enhanced-gate outcome, and mutation
     */
    default void onReloadDecided(final ReloadDecision decision) {
    }
}
