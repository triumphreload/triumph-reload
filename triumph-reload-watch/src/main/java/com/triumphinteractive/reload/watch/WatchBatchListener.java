package com.triumphinteractive.reload.watch;

/**
 * Receives debounced batches of source file changes.
 */
@FunctionalInterface
public interface WatchBatchListener {
    /**
     * Handles one debounced batch of source changes.
     *
     * @param batch the non-empty batch to handle
     */
    void onBatch(WatchBatch batch);
}
