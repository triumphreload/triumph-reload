package com.triumphinteractive.reload.core;

import java.util.List;
import java.util.Objects;

/**
 * A batch of file changes to classify as one reload operation.
 *
 * <p>The classifier must select the highest required tier across this set so uncertainty
 * always fails upward.</p>
 *
 * @param changes the immutable changed-file list
 */
public record ChangeSet(List<FileChange> changes) {
    /**
     * Creates a change set with an immutable change list.
     */
    public ChangeSet {
        changes = List.copyOf(Objects.requireNonNull(changes, "changes"));
    }
}
