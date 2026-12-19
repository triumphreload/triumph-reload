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

/** Records that published classes were produced from an exact source snapshot. */
public final class CompilationProvenance {
    public static final String FILE_NAME = ".triumph-reload-provenance";

    private CompilationProvenance() {
    }

    public static void capture(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Path snapshotFile
    ) throws IOException {
        Files.deleteIfExists(outputDirectory.resolve(FILE_NAME));
        writeAtomically(snapshotFile, sourceDigest(sourceRoots) + System.lineSeparator());
    }

    public static void publish(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Path snapshotFile
    ) throws IOException {
        try {
            final String captured = Files.readString(snapshotFile, StandardCharsets.UTF_8).strip();
            final String current = sourceDigest(sourceRoots);
            if (!captured.equals(current)) {
                Files.deleteIfExists(outputDirectory.resolve(FILE_NAME));
                throw new IOException("Compilation sources changed while classes were being produced.");
            }
            Files.createDirectories(outputDirectory);
            writeAtomically(outputDirectory.resolve(FILE_NAME), current + System.lineSeparator()
                + classDigest(outputDirectory) + System.lineSeparator());
        } finally {
            Files.deleteIfExists(snapshotFile);
        }
    }

    public static boolean matches(final List<Path> sourceRoots, final Path outputDirectory) {
        try {
            final List<String> lines = Files.readAllLines(outputDirectory.resolve(FILE_NAME), StandardCharsets.UTF_8);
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
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> paths = Files.walk(root)) {
                files.addAll(paths.filter(Files::isRegularFile)
                    .filter(path -> {
                        final String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                        return name.endsWith(".java") || name.endsWith(".groovy");
                    }).toList());
            }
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
