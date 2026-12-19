package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

final class ClasspathSnapshot {
    private final Map<Path, Map<Path, byte[]>> directories = new LinkedHashMap<>();
    private final java.util.Set<Path> originalDirectories = new java.util.LinkedHashSet<>();
    private final Path root;

    private ClasspathSnapshot(final Path root) {
        this.root = root;
    }

    static ClasspathSnapshot capture(final List<String> jvmArgs, final Path workingDirectory) throws IOException {
        final Path root = workingDirectory.toRealPath();
        final Path checkout = workingDirectory.toAbsolutePath().normalize();
        final ClasspathSnapshot snapshot = new ClasspathSnapshot(root);
        for (int index = 0; index + 1 < jvmArgs.size(); index++) {
            if (!List.of("-cp", "-classpath", "--class-path").contains(jvmArgs.get(index))) {
                continue;
            }
            for (final String entry : jvmArgs.get(index + 1).split(Pattern.quote(System.getProperty("path.separator")))) {
                final Path candidate = checkout.resolve(entry).normalize();
                if (!Files.isDirectory(candidate)) {
                    if (candidate.startsWith(checkout) || candidate.startsWith(root)) {
                        System.err.println("Skipping non-directory repository classpath entry: " + candidate);
                    }
                    continue;
                }
                final Path directory = repositoryPath(candidate, root);
                if (directory == null) {
                    if (candidate.startsWith(checkout) || candidate.startsWith(root)
                        || candidate.toRealPath().startsWith(root)) {
                        System.err.println("Skipping repository classpath entry without a checkout boundary: " + candidate);
                    }
                    continue;
                }
                snapshot.validate(directory);
                final Map<Path, byte[]> files = new LinkedHashMap<>();
                try (Stream<Path> paths = Files.walk(directory)) {
                    for (final Path file : paths.toList()) {
                        snapshot.validate(file);
                        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                            snapshot.originalDirectories.add(file);
                        } else {
                            files.put(file, Files.readAllBytes(file));
                        }
                    }
                }
                snapshot.directories.put(directory, files);
            }
        }
        return snapshot;
    }

    private static Path repositoryPath(final Path candidate, final Path root) throws IOException {
        for (Path ancestor = candidate; ancestor != null; ancestor = ancestor.getParent()) {
            if (ancestor.toRealPath().equals(root)) {
                return root.resolve(ancestor.relativize(candidate));
            }
        }
        return null;
    }

    void restore() throws IOException {
        for (final var entry : directories.entrySet()) {
            final Path directory = entry.getKey();
            validate(directory);
            final Map<Path, byte[]> files = entry.getValue();
            if (Files.isDirectory(directory)) {
                try (Stream<Path> paths = Files.walk(directory)) {
                    for (final Path file : paths.toList().reversed()) {
                        if (!files.containsKey(file) && !originalDirectories.contains(file)) {
                            validate(file);
                            Files.delete(file);
                        }
                    }
                }
            }
            for (final var file : files.entrySet()) {
                final Path path = file.getKey();
                validate(path);
                // Timestamps and sizes cannot prove that a class was left untouched.
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && Arrays.equals(file.getValue(), Files.readAllBytes(path))) {
                    continue;
                }
                Files.createDirectories(path.getParent());
                validate(path);
                ReloadProofServer.atomicReplace(path, file.getValue());
            }
        }
        for (final Path directory : originalDirectories) {
            validate(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(directory);
            }
        }
    }

    private void validate(final Path path) throws IOException {
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IOException("Classpath snapshot must be a generated output under the repository: " + path);
        }
        final Path relative = root.relativize(path);
        boolean generated = false;
        for (int index = 0; index < relative.getNameCount(); index++) {
            final String part = relative.getName(index).toString();
            if (part.equalsIgnoreCase(".git") || !generated && (part.equalsIgnoreCase("src")
                || part.equalsIgnoreCase("grails-app"))) {
                throw new IOException("Unsafe classpath snapshot path: " + path);
            }
            if (part.equals("build") && index + 1 < relative.getNameCount()) {
                generated = true;
            }
        }
        if (!generated) {
            throw new IOException("Classpath snapshot must be below build/: " + path);
        }
        // toRealPath resolves the whole chain, including Windows junctions. Resolve it once per
        // validation, starting at the deepest existing component when restoring deleted files.
        // NOFOLLOW keeps a dangling link in the chain so resolution fails instead of skipping it.
        Path existing = path;
        while (!existing.equals(root) && Files.notExists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (!existing.toRealPath().equals(existing)) {
            throw new IOException("Classpath snapshot ancestry changed or contains a link: " + existing);
        }
    }
}
