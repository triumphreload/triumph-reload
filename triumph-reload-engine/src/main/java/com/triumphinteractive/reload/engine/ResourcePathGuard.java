package com.triumphinteractive.reload.engine;

import com.triumphinteractive.reload.core.DirectoryLinks;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.Optional;

/** Rejects symbolic links and Windows junctions between a configured resource root and an operation target. */
public final class ResourcePathGuard {
    private ResourcePathGuard() {
    }

    /**
     * Requires a candidate to remain below its root without traversing a symbolic link or a junction.
     *
     * @param root configured source or output root
     * @param candidate path about to be read, written, or deleted
     * @throws IOException when containment or link checks fail
     */
    public static void requireContainedWithoutSymbolicLinks(final Path root, final Path candidate) throws IOException {
        final Path normalizedRoot = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        final Path normalizedCandidate = Objects.requireNonNull(candidate, "candidate").toAbsolutePath().normalize();
        if (!normalizedCandidate.startsWith(normalizedRoot)) {
            throw new IOException("Resource path escapes configured root: " + normalizedCandidate);
        }
        final Path link = DirectoryLinks.firstLink(normalizedRoot, normalizedCandidate);
        if (link != null) {
            throw new IOException("Symbolic links are not allowed below a source or output root: " + link);
        }
    }

    /**
     * Reads a file only after checking that it is a regular file below its root that no link leads to.
     *
     * @param root configured source or output root
     * @param candidate file to read
     * @return the content, or empty when the file does not exist
     * @throws IOException when the checks fail or the file cannot be read
     */
    public static Optional<byte[]> read(final Path root, final Path candidate) throws IOException {
        requireContainedWithoutSymbolicLinks(root, candidate);
        final BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(candidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (final NoSuchFileException absent) {
            return Optional.empty();
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("Resource is not a regular file: " + candidate);
        }
        // Not following links here also covers a file that was replaced by one after the check.
        try (InputStream input = Files.newInputStream(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.of(input.readAllBytes());
        }
    }
}
