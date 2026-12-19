package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Produces inexpensive deterministic fingerprints for compiled application output.
 *
 * <p>The hash intentionally uses only relative class-file paths, sizes, and modification times.
 * It never reads class-file contents, keeping detection that any compiled output changed cheap.
 * It is deliberately distinct from {@link ComponentSetHasher}, whose bytecode inspection creates
 * the stable cache key for bean-definition metadata.</p>
 */
public final class ClasspathHasher {
    private ClasspathHasher() {
    }

    /**
     * Hashes all class files below the supplied output directories.
     *
     * @param outputDirectories application output directories
     * @return a stable SHA-256 hexadecimal digest
     */
    public static String hash(final List<Path> outputDirectories) {
        Objects.requireNonNull(outputDirectories, "outputDirectories");
        final List<ClassFileMetadata> metadata = new ArrayList<>();
        for (int directoryIndex = 0; directoryIndex < outputDirectories.size(); directoryIndex++) {
            final Path outputDirectory = Objects.requireNonNull(
                    outputDirectories.get(directoryIndex), "outputDirectories entry").toAbsolutePath().normalize();
            collectClassFiles(metadata, directoryIndex, outputDirectory);
        }
        metadata.sort(Comparator.comparing(ClassFileMetadata::sortKey));
        return digest(metadata);
    }

    private static void collectClassFiles(
            final List<ClassFileMetadata> metadata, final int directoryIndex, final Path outputDirectory) {
        if (!Files.exists(outputDirectory)) {
            return;
        }
        try (var paths = Files.walk(outputDirectory)) {
            paths.filter(path -> Files.isRegularFile(path) && path.toString().endsWith(".class"))
                    .forEach(path -> metadata.add(createMetadata(directoryIndex, outputDirectory, path)));
        } catch (final IOException exception) {
            throw new UncheckedIOException("Cannot inspect output directory " + outputDirectory, exception);
        }
    }

    private static ClassFileMetadata createMetadata(
            final int directoryIndex, final Path outputDirectory, final Path classFile) {
        try {
            return new ClassFileMetadata(
                    directoryIndex,
                    outputDirectory.relativize(classFile).toString().replace('\\', '/'),
                    Files.size(classFile),
                    Files.getLastModifiedTime(classFile).toMillis());
        } catch (final IOException exception) {
            throw new UncheckedIOException("Cannot inspect class file " + classFile, exception);
        }
    }

    private static String digest(final List<ClassFileMetadata> metadata) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (final ClassFileMetadata entry : metadata) {
                digest.update(entry.sortKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record ClassFileMetadata(int directoryIndex, String relativePath, long size, long lastModifiedMillis) {
        private String sortKey() {
            return directoryIndex + ":" + relativePath + ":" + size + ":" + lastModifiedMillis;
        }
    }
}
