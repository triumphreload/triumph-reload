package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Rejects symbolic links between a configured resource root and an operation target. */
public final class ResourcePathGuard {
    private ResourcePathGuard() {
    }

    /**
     * Requires a candidate to remain lexically below its root without traversing a symbolic link.
     *
     * @param root configured source or output root
     * @param candidate path about to be read, written, or deleted
     * @throws IOException when containment or symbolic-link checks fail
     */
    public static void requireContainedWithoutSymbolicLinks(final Path root, final Path candidate) throws IOException {
        final Path normalizedRoot = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        final Path normalizedCandidate = Objects.requireNonNull(candidate, "candidate").toAbsolutePath().normalize();
        if (!normalizedCandidate.startsWith(normalizedRoot)) {
            throw new IOException("Resource path escapes configured root: " + normalizedCandidate);
        }
        Path inspected = normalizedRoot;
        rejectSymbolicLink(inspected);
        for (final Path part : normalizedRoot.relativize(normalizedCandidate)) {
            inspected = inspected.resolve(part);
            rejectSymbolicLink(inspected);
        }
    }

    private static void rejectSymbolicLink(final Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("Symbolic links are not allowed in resource publication paths: " + path);
        }
    }
}
