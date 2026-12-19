package com.triumphinteractive.reload.watch;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/**
 * A source file change detected by a {@link SourceWatcher}.
 *
 * @param path the changed path
 * @param kind the coalesced change kind
 * @param detectedAt the time the most recent event for this path was detected
 */
public record WatchedFile(Path path, WatchEventKind kind, Instant detectedAt) {
    /**
     * Creates an immutable description of one detected source change.
     */
    public WatchedFile {
        Objects.requireNonNull(path, "path must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(detectedAt, "detectedAt must not be null");
    }
}
