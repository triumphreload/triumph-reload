package com.triumphinteractive.reload.core;

import java.nio.file.Path;
import java.util.Objects;

/**
 * The bytes and kind of one changed file.
 *
 * <p>A modified class may intentionally have absent bytes to represent an unreadable input;
 * classification must fail upward in that case.</p>
 *
 * @param path the changed file path
 * @param kind the filesystem operation
 * @param previousBytes bytes before the change, when available
 * @param currentBytes bytes after the change, when available
 */
public record FileChange(Path path, ChangeKind kind, byte[] previousBytes, byte[] currentBytes) {
    /**
     * Creates a file change and defensively copies available class bytes.
     */
    public FileChange {
        path = Objects.requireNonNull(path, "path");
        kind = Objects.requireNonNull(kind, "kind");
        previousBytes = copyOrNull(previousBytes);
        currentBytes = copyOrNull(currentBytes);
    }

    @Override
    public byte[] previousBytes() {
        return copyOrNull(previousBytes);
    }

    @Override
    public byte[] currentBytes() {
        return copyOrNull(currentBytes);
    }

    private static byte[] copyOrNull(final byte[] bytes) {
        return bytes == null ? null : bytes.clone();
    }
}
