package com.triumphinteractive.reload.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/**
 * Finds symbolic links and Windows directory junctions.
 *
 * <p>Java reports a junction as an ordinary directory, even with {@link LinkOption#NOFOLLOW_LINKS}, and
 * {@link Files#isSymbolicLink(Path)} returns false for it. A walk or a containment check that only looks for
 * symbolic links therefore leaves the configured directory without noticing.</p>
 */
public final class DirectoryLinks {
    private DirectoryLinks() {
    }

    /**
     * Returns whether a path itself is a symbolic link or a junction. A path that does not exist is neither.
     *
     * @param path path to inspect; links above it do not matter
     * @throws IOException when the path cannot be inspected
     */
    public static boolean isLink(final Path path) throws IOException {
        final BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (final NoSuchFileException absent) {
            return false;
        }
        return isLink(path, attributes);
    }

    /**
     * Returns whether a path itself is a symbolic link or a junction.
     *
     * @param path path to inspect; links above it do not matter
     * @param attributes attributes of the path, read without following links
     * @throws IOException when the path cannot be inspected
     */
    public static boolean isLink(final Path path, final BasicFileAttributes attributes) throws IOException {
        if (attributes.isSymbolicLink()) {
            return true;
        }
        if (!attributes.isOther()) {
            return false;
        }
        // Windows marks a junction as "other", but also a directory that a cloud client manages. Only the
        // real path tells them apart, because the managed directory really is where it appears to be.
        final Path absolute = path.toAbsolutePath().normalize();
        final Path parent = absolute.getParent();
        if (parent == null) {
            return false;
        }
        final Path expected = parent.toRealPath().resolve(
            absolute.toRealPath(LinkOption.NOFOLLOW_LINKS).getFileName());
        try {
            return !absolute.toRealPath().equals(expected);
        } catch (final NoSuchFileException targetMissing) {
            return true;
        }
    }

    /**
     * Returns the first link between a root and a path below it, both included, or null when there is none.
     * The part of the path that does not exist is ignored.
     *
     * @param root directory that must contain the path
     * @param path path below the root
     * @throws IOException when the path is not below the root or cannot be inspected
     */
    public static Path firstLink(final Path root, final Path path) throws IOException {
        final Path normalizedRoot = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        final Path normalized = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        if (!normalized.startsWith(normalizedRoot)) {
            throw new IOException("Path is outside " + normalizedRoot + ": " + normalized);
        }
        if (isLink(normalizedRoot)) {
            return normalizedRoot;
        }
        if (normalized.equals(normalizedRoot)) {
            return null;
        }
        Path inspected = normalizedRoot;
        for (final Path part : normalizedRoot.relativize(normalized)) {
            inspected = inspected.resolve(part);
            if (isLink(inspected)) {
                return inspected;
            }
        }
        return null;
    }
}
