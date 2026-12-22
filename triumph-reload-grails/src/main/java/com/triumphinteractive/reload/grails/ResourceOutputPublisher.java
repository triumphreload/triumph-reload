package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.engine.ResourcePathGuard;

/** Atomically copies watched resources into runtime output directories with batch rollback. */
public final class ResourceOutputPublisher implements ResourcePublisher {
    private final List<Mapping> mappings;
    private final SnapshotRestorer snapshotRestorer;

    /**
     * Creates a publisher for source-root to runtime-output mappings.
     *
     * @param mappings non-null source/output mappings
     */
    public ResourceOutputPublisher(final List<Mapping> mappings) {
        this(mappings, ResourceOutputPublisher::restoreSnapshot);
    }

    ResourceOutputPublisher(final List<Mapping> mappings, final SnapshotRestorer snapshotRestorer) {
        this.mappings = List.copyOf(Objects.requireNonNull(mappings, "mappings")).stream()
            .sorted(Comparator.comparingInt((Mapping mapping) -> mapping.sourceRoot().getNameCount()).reversed())
            .toList();
        this.snapshotRestorer = Objects.requireNonNull(snapshotRestorer, "snapshotRestorer");
    }

    @Override
    public PublishedResources publish(final List<Path> changedPaths) throws IOException {
        final Map<Path, Snapshot> snapshots = new LinkedHashMap<>();
        final Map<Path, Path> runtimeResources = new LinkedHashMap<>();
        try {
            for (final Path changedPath : List.copyOf(Objects.requireNonNull(changedPaths, "changedPaths"))) {
                final Path source = Objects.requireNonNull(changedPath, "changed path").toAbsolutePath().normalize();
                if (source.getFileName().toString().endsWith(".java")) {
                    continue;
                }
                final Optional<Mapping> matching = mappingFor(source);
                if (matching.isEmpty()
                    && source.getFileName().toString().endsWith(".groovy")
                    && !hasDirectory(source, "conf")) {
                    continue;
                }
                final Mapping mapping = matching.orElseThrow(
                    () -> new IOException("No runtime resource output mapping exists for: " + source));
                final Path target = mapping.outputRoot().resolve(mapping.sourceRoot().relativize(source)).normalize();
                ResourcePathGuard.requireContainedWithoutSymbolicLinks(mapping.sourceRoot(), source);
                ResourcePathGuard.requireContainedWithoutSymbolicLinks(mapping.outputRoot(), target);
                if (!snapshots.containsKey(target)) {
                    snapshots.put(target, snapshot(mapping.outputRoot(), target));
                }
                publishOne(mapping.sourceRoot(), source, mapping.outputRoot(), target);
                runtimeResources.put(source, target);
            }
        } catch (final IOException | RuntimeException | Error failure) {
            final Throwable rollbackFailure = restore(new ArrayList<>(snapshots.values()));
            if (FatalErrors.isFatal(failure) || FatalErrors.isFatal(rollbackFailure)) {
                throw (Error) FatalErrors.combine(failure, rollbackFailure);
            }
            throw new ResourcePublicationException(failure, rollbackFailure);
        }
        return new Publication(new ArrayList<>(snapshots.values()), runtimeResources);
    }

    private Optional<Mapping> mappingFor(final Path source) {
        return mappings.stream()
            .filter(mapping -> source.startsWith(mapping.sourceRoot()))
            .findFirst();
    }

    private static Snapshot snapshot(final Path outputRoot, final Path target) throws IOException {
        return Files.exists(target)
            ? new Snapshot(outputRoot, target, true, Files.readAllBytes(target))
            : new Snapshot(outputRoot, target, false, new byte[0]);
    }

    private static void publishOne(
        final Path sourceRoot,
        final Path source,
        final Path outputRoot,
        final Path target
    ) throws IOException {
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(sourceRoot, source);
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        if (!Files.exists(source)) {
            Files.deleteIfExists(target);
            return;
        }
        final Path parent = Objects.requireNonNull(target.getParent(), "resource target parent");
        Files.createDirectories(parent);
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        replaceThroughTemporary(Files.createTempFile(parent, ".triumph-reload-", ".tmp"), target,
            temporary -> Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING));
    }

    private static void replaceThroughTemporary(
        final Path temporary,
        final Path target,
        final ContentWriter content
    ) throws IOException {
        try {
            content.write(temporary);
            moveReplacing(temporary, target);
        } catch (final IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (final IOException | RuntimeException | Error cleanupFailure) {
                // Only a fatal cleanup failure may replace the original one.
                FatalErrors.rethrow(FatalErrors.combine(failure, cleanupFailure));
            }
            throw failure;
        }
    }

    /** Tries every file, even after one fails, and returns the combined failure or null. A fatal one is primary. */
    private Throwable restore(final List<Snapshot> snapshots) {
        Throwable failure = null;
        for (int index = snapshots.size() - 1; index >= 0; index--) {
            final Snapshot snapshot = snapshots.get(index);
            try {
                snapshotRestorer.restore(
                    snapshot.outputRoot(), snapshot.target(), snapshot.existed(), snapshot.bytes());
            } catch (final IOException | RuntimeException | Error exception) {
                failure = FatalErrors.combine(failure, exception);
            }
        }
        return failure;
    }

    private static void restoreSnapshot(
        final Path outputRoot,
        final Path target,
        final boolean existed,
        final byte[] bytes
    ) throws IOException {
        if (existed) {
            writeAtomically(outputRoot, target, bytes);
        } else {
            ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
            Files.deleteIfExists(target);
        }
    }

    private static void writeAtomically(final Path outputRoot, final Path target, final byte[] bytes) throws IOException {
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        final Path parent = Objects.requireNonNull(target.getParent(), "resource target parent");
        Files.createDirectories(parent);
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        replaceThroughTemporary(Files.createTempFile(parent, ".triumph-reload-rollback-", ".tmp"), target,
            temporary -> Files.write(temporary, bytes));
    }

    private static void moveReplacing(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean hasDirectory(final Path path, final String directory) {
        for (final Path part : path) {
            if (part.toString().equalsIgnoreCase(directory)) {
                return true;
            }
        }
        return false;
    }

    /** Maps one watched source root to the runtime output root that receives its relative files. */
    public record Mapping(Path sourceRoot, Path outputRoot) {
        /** Creates a normalized absolute mapping. */
        public Mapping {
            sourceRoot = Objects.requireNonNull(sourceRoot, "sourceRoot").toAbsolutePath().normalize();
            outputRoot = Objects.requireNonNull(outputRoot, "outputRoot").toAbsolutePath().normalize();
        }
    }

    private record Snapshot(Path outputRoot, Path target, boolean existed, byte[] bytes) {
        private Snapshot {
            target = Objects.requireNonNull(target, "target");
            bytes = Objects.requireNonNull(bytes, "bytes").clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    private final class Publication implements PublishedResources {
        private final List<Snapshot> snapshots;
        private final Map<Path, Path> runtimeResources;
        private boolean completed;

        private Publication(final List<Snapshot> snapshots, final Map<Path, Path> runtimeResources) {
            this.snapshots = List.copyOf(snapshots);
            this.runtimeResources = Map.copyOf(runtimeResources);
        }

        @Override
        public Optional<Path> restoredResource(final Path source) {
            return Optional.ofNullable(runtimeResources.get(source.toAbsolutePath().normalize()));
        }

        @Override
        public synchronized void commit() {
            completed = true;
        }

        @Override
        public synchronized void rollback() throws IOException {
            if (!completed) {
                final Throwable failure = restore(snapshots);
                FatalErrors.rethrow(failure);
                if (failure instanceof IOException exception) {
                    throw exception;
                }
                if (failure != null) {
                    throw new IOException("Resource restoration failed: " + failure, failure);
                }
                completed = true;
            }
        }
    }

    @FunctionalInterface
    private interface ContentWriter {
        void write(Path temporary) throws IOException;
    }

    @FunctionalInterface
    interface SnapshotRestorer {
        void restore(Path outputRoot, Path target, boolean existed, byte[] bytes) throws IOException;
    }
}
