package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * Records that published classes were produced from an exact source snapshot.
 *
 * <p>The record is a marker file with a digest of the sources and one of the classes. A build writes it
 * outside the class output, so that it is never packaged into an archive, and names it to the application
 * JVM with {@link #FILE_PROPERTY}. Without that property the marker is looked for in the class output
 * under {@link #FILE_NAME}, where callers that pass no marker file write it.</p>
 *
 * <p>The marker is only an optimization. An engine that finds none, or one that does not match, compiles
 * its own startup baseline instead.</p>
 */
public final class CompilationProvenance {
    /** Name of the marker when it is kept in the class output directory. */
    public static final String FILE_NAME = ".triumph-reload-provenance";

    /** System property of the application JVM with the absolute path of the marker file. */
    public static final String FILE_PROPERTY = "triumph.reload.provenance-file";

    private CompilationProvenance() {
    }

    /**
     * Returns the marker file an engine reads for a class output directory.
     *
     * @param outputDirectory class output directory
     * @return the file named by {@link #FILE_PROPERTY}, or {@link #FILE_NAME} in the output directory
     */
    public static Path markerFile(final Path outputDirectory) {
        final String configured = System.getProperty(FILE_PROPERTY);
        if (configured != null && !configured.isBlank()) {
            try {
                return Path.of(configured);
            } catch (final java.nio.file.InvalidPathException invalid) {
                // An unusable path names no marker. The fallback below then simply does not match.
            }
        }
        return outputDirectory.resolve(FILE_NAME);
    }

    /** Captures the sources for a marker in the class output directory. */
    public static void capture(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Path snapshotFile
    ) throws IOException {
        capture(sourceRoots, outputDirectory, snapshotFile, outputDirectory.resolve(FILE_NAME));
    }

    /**
     * Remembers the sources before they are compiled, and removes the marker of the previous compilation.
     *
     * @param sourceRoots roots of the sources that are about to be compiled
     * @param outputDirectory class output directory. A marker that an earlier version left in it is removed
     * @param snapshotFile where to keep the source digest until {@code publish}
     * @param markerFile marker to remove
     */
    public static void capture(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Path snapshotFile,
        final Path markerFile
    ) throws IOException {
        discard(outputDirectory, markerFile);
        writeAtomically(snapshotFile, sourceDigest(sourceRoots) + System.lineSeparator());
    }

    /**
     * Publishes a marker in the class output directory.
     *
     * @throws IOException when the sources changed since the capture, or there was no capture
     */
    public static void publish(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Path snapshotFile
    ) throws IOException {
        if (!publish(sourceRoots, outputDirectory, snapshotFile, outputDirectory.resolve(FILE_NAME))) {
            throw new IOException("Compilation sources changed while classes were being produced.");
        }
    }

    /**
     * Writes the marker if the sources are still the ones that were captured before the compilation.
     *
     * <p>They are not when something rewrote a source in between, for example a formatter that runs
     * before the compiler, or a save in the middle of the build. The classes may then come from either
     * state, so no marker is written and the one of an earlier compilation is removed.</p>
     *
     * @param sourceRoots roots of the compiled sources
     * @param outputDirectory class output directory
     * @param snapshotFile digest written by {@code capture}; it is always removed
     * @param markerFile marker to write
     * @return whether the marker was written
     * @throws IOException when there was no capture, or a file can't be read or written. No marker is left
     */
    public static boolean publish(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Path snapshotFile,
        final Path markerFile
    ) throws IOException {
        boolean published = false;
        try {
            final String captured = Files.readString(snapshotFile, StandardCharsets.UTF_8).strip();
            final String current = sourceDigest(sourceRoots);
            if (captured.equals(current)) {
                writeAtomically(markerFile, current + System.lineSeparator()
                    + classDigest(outputDirectory) + System.lineSeparator());
                published = true;
            }
            return published;
        } finally {
            try {
                if (!published) {
                    discard(outputDirectory, markerFile);
                }
            } finally {
                Files.deleteIfExists(snapshotFile);
            }
        }
    }

    /**
     * Removes the marker, and one that an earlier version left in the class output directory.
     *
     * @param outputDirectory class output directory
     * @param markerFile marker to remove
     */
    public static void discard(final Path outputDirectory, final Path markerFile) throws IOException {
        try {
            Files.deleteIfExists(markerFile);
        } finally {
            Files.deleteIfExists(outputDirectory.resolve(FILE_NAME));
        }
    }

    /** Checks the marker that {@link #markerFile(Path)} selects. */
    public static boolean matches(final List<Path> sourceRoots, final Path outputDirectory) {
        return matches(sourceRoots, outputDirectory, markerFile(outputDirectory));
    }

    /**
     * Returns whether the marker certifies the present sources and classes.
     *
     * @param sourceRoots roots of the sources
     * @param outputDirectory class output directory
     * @param markerFile marker to check
     * @return false when the marker is missing, unreadable, or about other sources or classes
     */
    public static boolean matches(final List<Path> sourceRoots, final Path outputDirectory, final Path markerFile) {
        try {
            final List<String> lines = Files.readAllLines(markerFile, StandardCharsets.UTF_8);
            return lines.size() == 2
                && lines.get(0).equals(sourceDigest(sourceRoots))
                && lines.get(1).equals(classDigest(outputDirectory));
        } catch (final IOException | RuntimeException failure) {
            return false;
        }
    }

    private static String sourceDigest(final List<Path> roots) throws IOException {
        final List<Path> files = new ArrayList<>();
        for (final Path root : roots) {
            if (!SourceTree.isPlainDirectory(root)) {
                continue;
            }
            files.addAll(SourceTree.files(root, root, directory -> false, path -> {
                final String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                return name.endsWith(".java") || name.endsWith(".groovy");
            }));
        }
        return digest(files);
    }

    private static String classDigest(final Path outputDirectory) throws IOException {
        if (!Files.isDirectory(outputDirectory)) {
            return digest(List.of());
        }
        try (Stream<Path> paths = Files.walk(outputDirectory)) {
            return digest(paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(".class"))
                .toList());
        }
    }

    private static String digest(final List<Path> files) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
        final List<Path> canonicalFiles = new ArrayList<>();
        for (final Path file : files) {
            canonicalFiles.add(file.toRealPath());
        }
        for (final Path file : canonicalFiles.stream().distinct().sorted().toList()) {
            digest.update(file.toString().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(Files.readAllBytes(file));
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void writeAtomically(final Path target, final String content) throws IOException {
        Files.createDirectories(target.toAbsolutePath().normalize().getParent());
        final Path temporary = Files.createTempFile(target.toAbsolutePath().normalize().getParent(),
            target.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (final java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
