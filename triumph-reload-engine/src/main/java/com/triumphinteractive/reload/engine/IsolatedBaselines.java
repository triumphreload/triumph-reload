package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Same-compiler bytes for committed Groovy text, compiled in isolation off the reload path.
 *
 * <p>An entry stands in for the reload-time snapshot compile only when the committed source bytes,
 * the target loader instance, the published class files and the reload generation all still match
 * what the entry was compiled against. Every reload transaction advances the generation, so an
 * entry never survives a publication, rollback or context rebuild.</p>
 */
final class IsolatedBaselines {
    private final Map<Path, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong();

    long generation() {
        return generation.get();
    }

    /** Discards every entry. Called when a reload transaction ends, whatever its outcome. */
    void invalidate() {
        generation.incrementAndGet();
        entries.clear();
    }

    /**
     * Records an isolated compile of {@code sourceBytes}. An entry compiled before the current
     * generation is refused.
     */
    boolean offer(
        final Path source,
        final byte[] sourceBytes,
        final ClassLoader loader,
        final long compiledGeneration,
        final OutputStamp stamp,
        final Map<String, byte[]> classBytes
    ) {
        return offer(source, sourceBytes, loader, compiledGeneration, stamp, classBytes,
            StagedGroovyWorker.snapshotCompilerProperties());
    }

    boolean offer(
        final Path source,
        final byte[] sourceBytes,
        final ClassLoader loader,
        final long compiledGeneration,
        final OutputStamp stamp,
        final Map<String, byte[]> classBytes,
        final Map<String, String> compilerProperties
    ) {
        if (sourceBytes == null || loader == null || stamp == null || classBytes == null || classBytes.isEmpty()
            || compilerProperties == null || compiledGeneration != generation.get()
            || !compilerProperties.equals(StagedGroovyWorker.snapshotCompilerProperties())) {
            return false;
        }
        final Map<String, byte[]> copy = new LinkedHashMap<>();
        classBytes.forEach((name, bytes) -> copy.put(name, bytes.clone()));
        entries.put(key(source), new Entry(sourceBytes.clone(), loader, compiledGeneration, stamp,
            Map.copyOf(compilerProperties), copy));
        return true;
    }

    /**
     * Returns the isolated bytes for {@code source} only when every piece of evidence still matches.
     * A mismatching entry is removed.
     */
    Optional<Map<String, byte[]>> lookup(
        final Path source,
        final byte[] committedSource,
        final ClassLoader loader,
        final Supplier<OutputStamp> currentStamp
    ) {
        final Path key = key(source);
        final Entry entry = entries.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        final OutputStamp current = currentStamp.get();
        if (entry.generation() != generation.get()
            || entry.loader() != loader
            || committedSource == null
            || !Arrays.equals(entry.source(), committedSource)
            || current == null
            || !entry.stamp().equals(current)
            || !entry.compilerProperties().equals(StagedGroovyWorker.snapshotCompilerProperties())) {
            entries.remove(key, entry);
            return Optional.empty();
        }
        final Map<String, byte[]> copy = new LinkedHashMap<>();
        entry.classBytes().forEach((name, bytes) -> copy.put(name, bytes.clone()));
        return Optional.of(copy);
    }

    boolean contains(final Path source) {
        return entries.containsKey(key(source));
    }

    private static Path key(final Path source) {
        return source.toAbsolutePath().normalize();
    }

    private record Entry(
        byte[] source,
        ClassLoader loader,
        long generation,
        OutputStamp stamp,
        Map<String, String> compilerProperties,
        Map<String, byte[]> classBytes
    ) {
    }

    /** Names, sizes and modification times of every published class file. */
    record OutputStamp(Map<String, FileStamp> files) {
        /**
         * Reads the stamp of {@code directory}, or null when it cannot be read. A null stamp never
         * matches, so an unreadable output always falls back to compiling the snapshot.
         */
        static OutputStamp of(final Path directory) {
            final Map<String, FileStamp> files = new HashMap<>();
            if (!Files.isDirectory(directory)) {
                return new OutputStamp(Map.of());
            }
            try {
                // Directory enumeration already supplies attributes for regular files.
                Files.walkFileTree(directory, new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public java.nio.file.FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                        throws IOException {
                        if (file.getFileName().toString().endsWith(".class")) {
                            if (attributes.isRegularFile()) {
                                files.put(directory.relativize(file).toString(),
                                    new FileStamp(attributes.size(), attributes.lastModifiedTime()));
                            } else if (attributes.isSymbolicLink() && Files.isRegularFile(file)) {
                                final BasicFileAttributes target = Files.readAttributes(file, BasicFileAttributes.class);
                                if (target.isRegularFile()) {
                                    files.put(directory.relativize(file).toString(),
                                        new FileStamp(target.size(), target.lastModifiedTime()));
                                }
                            }
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                });
            } catch (final IOException | UncheckedIOException failure) {
                return null;
            }
            return new OutputStamp(Map.copyOf(files));
        }
    }

    record FileStamp(long size, FileTime modified) {
    }
}
