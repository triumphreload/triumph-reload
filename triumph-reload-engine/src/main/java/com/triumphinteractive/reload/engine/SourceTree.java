package com.triumphinteractive.reload.engine;

import com.triumphinteractive.reload.core.DirectoryLinks;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Finds files below a source root without ever following a symbolic link or a Windows junction. */
final class SourceTree {
    private SourceTree() {
    }

    /** Returns whether a source root is a directory, and not a link to one. */
    static boolean isPlainDirectory(final Path path) {
        try {
            return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !DirectoryLinks.isLink(path);
        } catch (final IOException unavailable) {
            return false;
        }
    }

    /** Returns whether a path below a source root is a regular file that no link leads to. */
    static boolean isPlainFile(final Path root, final Path path) {
        try {
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && DirectoryLinks.firstLink(root, path) == null;
        } catch (final IOException unavailable) {
            return false;
        }
    }

    /**
     * Returns the regular files below a directory. Nothing is returned when a link leads to the directory.
     *
     * @param root source root that contains the directory
     * @param start directory to search
     * @param excluded directories to leave out
     * @param included files to return
     * @throws IOException when a directory that is not excluded cannot be read
     */
    static List<Path> files(
        final Path root,
        final Path start,
        final Predicate<Path> excluded,
        final Predicate<Path> included
    ) throws IOException {
        final List<Path> files = new ArrayList<>();
        if (DirectoryLinks.firstLink(root, start) != null) {
            return files;
        }
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(final Path directory, final BasicFileAttributes attributes)
                throws IOException {
                return excluded.test(directory) || DirectoryLinks.isLink(directory, attributes)
                    ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && included.test(file)) {
                    files.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(final Path path, final IOException failure) throws IOException {
                // The walk opens a directory before it asks whether to enter it, also when that is a dangling link.
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !excluded.test(path)
                    && !DirectoryLinks.isLink(path)) {
                    throw failure;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }
}
