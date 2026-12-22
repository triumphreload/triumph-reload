package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.engine.ResourcePathGuard;

/** Publishes changed source resources to runtime output and restores them on rollback. */
final class SpringResourceOutputPublisher {
    private static final int REPLACE_ATTEMPTS = 5;
    private static final long REPLACE_BACKOFF_MILLIS = 20L;
    private final List<Path> sourceRoots;
    private final Path outputDirectory;
    private final RestoreInterceptor restoreInterceptor;
    private final PublishInterceptor publishInterceptor;

    Path outputDirectory() {
        return outputDirectory;
    }

    SpringResourceOutputPublisher(final List<Path> sourceRoots, final Path outputDirectory) {
        this(sourceRoots, outputDirectory, target -> { }, (source, target) -> { });
    }

    SpringResourceOutputPublisher(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final RestoreInterceptor restoreInterceptor
    ) {
        this(sourceRoots, outputDirectory, restoreInterceptor, (source, target) -> { });
    }

    SpringResourceOutputPublisher(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final RestoreInterceptor restoreInterceptor,
        final PublishInterceptor publishInterceptor
    ) {
        this.sourceRoots = List.copyOf(Objects.requireNonNull(sourceRoots, "sourceRoots")).stream()
            .map(sourceRoot -> Objects.requireNonNull(sourceRoot, "sourceRoot").toAbsolutePath().normalize())
            .sorted(Comparator.comparingInt(Path::getNameCount).reversed())
            .toList();
        this.outputDirectory = Objects.requireNonNull(outputDirectory, "outputDirectory").toAbsolutePath().normalize();
        this.restoreInterceptor = Objects.requireNonNull(restoreInterceptor, "restoreInterceptor");
        this.publishInterceptor = Objects.requireNonNull(publishInterceptor, "publishInterceptor");
    }

    Optional<Path> targetFor(final Path changedResource) {
        if (changedResource == null) {
            return Optional.empty();
        }
        final Path source = changedResource.toAbsolutePath().normalize();
        if (source.getFileName() == null || source.getFileName().toString().endsWith(".java")) {
            return Optional.empty();
        }
        for (final Path sourceRoot : sourceRoots) {
            if (source.startsWith(sourceRoot)) {
                final Path target = outputDirectory.resolve(sourceRoot.relativize(source)).normalize();
                return Optional.of(target);
            }
        }
        return Optional.empty();
    }

    Publication publish(final List<Path> changedResources) throws IOException {
        return publish(changedResources, null);
    }

    Publication publish(final List<Path> changedResources, final InputSnapshot inputs) throws IOException {
        final Map<Path, Snapshot> snapshots = new LinkedHashMap<>();
        try {
            if (inputs != null) {
                inputs.verifyUnchanged();
            }
            for (final Path changedResource : List.copyOf(changedResources)) {
                final Path source = Objects.requireNonNull(changedResource, "changed resource")
                    .toAbsolutePath().normalize();
                if (source.getFileName().toString().endsWith(".java")) {
                    continue;
                }
                final Path sourceRoot = sourceRoots.stream().filter(source::startsWith).findFirst().orElseThrow(
                    () -> new IOException("No runtime resource output mapping exists for: " + source));
                final Path target = outputDirectory.resolve(sourceRoot.relativize(source)).normalize();
                ResourcePathGuard.requireContainedWithoutSymbolicLinks(sourceRoot, source);
                ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputDirectory, target);
                snapshots.putIfAbsent(target, snapshot(outputDirectory, target));
                publish(sourceRoot, source, outputDirectory, target, publishInterceptor, inputs);
            }
        } catch (final IOException | RuntimeException | Error failure) {
            throw rollback(new ArrayList<>(snapshots.values()), restoreInterceptor, failure);
        }
        final Publication publication = new Publication(
            sourceRoots, outputDirectory, Map.of(), new ArrayList<>(snapshots.values()),
            restoreInterceptor, publishInterceptor);
        publication.published = true;
        return publication;
    }

    Publication prepare(final List<Path> changedResources) throws IOException {
        final Map<Path, Snapshot> snapshots = new LinkedHashMap<>();
        final Map<Path, Path> mappings = new LinkedHashMap<>();
        for (final Path changedResource : List.copyOf(changedResources)) {
            final Path source = Objects.requireNonNull(changedResource, "changed resource")
                .toAbsolutePath().normalize();
            if (source.getFileName().toString().endsWith(".java")) {
                continue;
            }
            final Path sourceRoot = sourceRoots.stream().filter(source::startsWith).findFirst().orElseThrow(
                () -> new IOException("No runtime resource output mapping exists for: " + source));
            final Path target = outputDirectory.resolve(sourceRoot.relativize(source)).normalize();
            ResourcePathGuard.requireContainedWithoutSymbolicLinks(sourceRoot, source);
            ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputDirectory, target);
            snapshots.putIfAbsent(target, snapshot(outputDirectory, target));
            mappings.put(source, target);
        }
        return new Publication(sourceRoots, outputDirectory, mappings, new ArrayList<>(snapshots.values()),
            restoreInterceptor, publishInterceptor);
    }

    private static Snapshot snapshot(final Path outputRoot, final Path target) throws IOException {
        return Files.exists(target)
            ? new Snapshot(outputRoot, target, true, Files.readAllBytes(target))
            : new Snapshot(outputRoot, target, false, new byte[0]);
    }

    private static void publish(
        final Path sourceRoot,
        final Path source,
        final Path outputRoot,
        final Path target,
        final PublishInterceptor publishInterceptor
    ) throws IOException {
        publish(sourceRoot, source, outputRoot, target, publishInterceptor, null);
    }

    private static void publish(
        final Path sourceRoot,
        final Path source,
        final Path outputRoot,
        final Path target,
        final PublishInterceptor publishInterceptor,
        final InputSnapshot inputs
    ) throws IOException {
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(sourceRoot, source);
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        publishInterceptor.beforePublish(source, target);
        if (inputs != null) {
            inputs.verifyUnchanged(source);
            if (inputs.existed(source)) {
                writeAtomically(outputRoot, target, inputs.read(source));
            } else {
                Files.deleteIfExists(target);
            }
            return;
        }
        if (!Files.exists(source)) {
            Files.deleteIfExists(target);
            return;
        }
        writeAtomically(outputRoot, target, Files.readAllBytes(source));
    }

    /** Restores every file, then returns the failure to throw. A fatal error is thrown directly instead. */
    private static PublicationFailure rollback(
        final List<Snapshot> snapshots,
        final RestoreInterceptor restoreInterceptor,
        final Throwable original
    ) {
        IOException rollbackFailure = null;
        try {
            restore(snapshots, restoreInterceptor);
        } catch (final IOException failure) {
            rollbackFailure = failure;
        } catch (final Error fatal) {
            throw (Error) FatalErrors.combine(original, fatal);
        }
        if (FatalErrors.isFatal(original)) {
            throw (Error) FatalErrors.combine(original, rollbackFailure);
        }
        return new PublicationFailure(original, rollbackFailure);
    }

    /** Tries every file. Only a fatal error escapes as anything other than an {@link IOException}. */
    private static void restore(
        final List<Snapshot> snapshots,
        final RestoreInterceptor restoreInterceptor
    ) throws IOException {
        RestoreFailure failure = null;
        Throwable fatal = null;
        for (int index = snapshots.size() - 1; index >= 0; index--) {
            final Snapshot snapshot = snapshots.get(index);
            try {
                restoreInterceptor.beforeRestore(snapshot.target());
                if (snapshot.existed()) {
                    writeAtomically(snapshot.outputRoot(), snapshot.target(), snapshot.bytes());
                } else {
                    ResourcePathGuard.requireContainedWithoutSymbolicLinks(
                        snapshot.outputRoot(), snapshot.target());
                    Files.deleteIfExists(snapshot.target());
                }
            } catch (final IOException | RuntimeException | Error exception) {
                if (FatalErrors.isFatal(exception)) {
                    fatal = FatalErrors.combine(fatal, exception);
                } else if (failure == null) {
                    failure = new RestoreFailure(exception);
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        FatalErrors.rethrow(FatalErrors.combine(fatal, failure));
        if (failure != null) {
            throw failure;
        }
    }

    private static void writeAtomically(final Path outputRoot, final Path target, final byte[] bytes) throws IOException {
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        final Path parent = Objects.requireNonNull(target.getParent(), "resource target parent");
        Files.createDirectories(parent);
        ResourcePathGuard.requireContainedWithoutSymbolicLinks(outputRoot, target);
        final Path temporary = Files.createTempFile(parent, ".triumph-reload-", ".tmp");
        try {
            Files.write(temporary, bytes);
            replace(temporary, target);
            if (!Arrays.equals(bytes, Files.readAllBytes(target))) {
                throw new IOException("Published resource was not replaced: " + target);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // Windows MoveFileEx(REPLACE_EXISTING) denies an atomic replace while the target is open, even with delete share.
    private static void replace(final Path temporary, final Path target) throws IOException {
        FileSystemException lastFailure = null;
        for (int attempt = 1; attempt <= REPLACE_ATTEMPTS; attempt++) {
            try {
                moveReplacing(temporary, target);
                return;
            } catch (final FileSystemException atomicFailure) {
                if (!retryableReplaceFailure(atomicFailure)) {
                    throw atomicFailure;
                }
                lastFailure = atomicFailure;
                try {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                    return;
                } catch (final FileSystemException nonAtomicFailure) {
                    if (!retryableReplaceFailure(nonAtomicFailure)) {
                        nonAtomicFailure.addSuppressed(atomicFailure);
                        throw nonAtomicFailure;
                    }
                    nonAtomicFailure.addSuppressed(atomicFailure);
                    lastFailure = nonAtomicFailure;
                }
            }
            if (attempt < REPLACE_ATTEMPTS) {
                pauseBeforeReplaceRetry(attempt, target);
            }
        }
        try {
            Files.copy(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException copyFailure) {
            if (lastFailure != null) {
                copyFailure.addSuppressed(lastFailure);
            }
            throw new IOException("Cannot replace locked resource " + target + " after " + REPLACE_ATTEMPTS
                + " attempts: " + copyFailure.getMessage(), copyFailure);
        }
    }

    private static void moveReplacing(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean retryableReplaceFailure(final FileSystemException failure) {
        return failure instanceof AccessDeniedException || failure.getClass() == FileSystemException.class;
    }

    private static void pauseBeforeReplaceRetry(final int attempt, final Path target) throws IOException {
        try {
            Thread.sleep(REPLACE_BACKOFF_MILLIS * attempt);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while replacing locked resource " + target, interrupted);
        }
    }

    static String diagnosticMessage(final Throwable failure) {
        // Application code may throw one exception instance several times, so failures can suppress each other.
        return diagnosticMessage(failure, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
    }

    private static String diagnosticMessage(final Throwable failure, final java.util.Set<Throwable> reported) {
        reported.add(failure);
        final StringBuilder diagnostic = new StringBuilder(String.valueOf(failure.getMessage()));
        for (final Throwable suppressed : failure.getSuppressed()) {
            if (!reported.contains(suppressed)) {
                diagnostic.append("; additional rollback failure: ").append(diagnosticMessage(suppressed, reported));
            }
        }
        return diagnostic.toString();
    }

    static final class Publication {
        private final List<Path> sourceRoots;
        private final Path outputDirectory;
        private final Map<Path, Path> mappings;
        private final List<Snapshot> snapshots;
        private final RestoreInterceptor restoreInterceptor;
        private final PublishInterceptor publishInterceptor;
        private boolean published;
        private boolean completed;

        Publication(
            final List<Path> sourceRoots,
            final Path outputDirectory,
            final Map<Path, Path> mappings,
            final List<Snapshot> snapshots,
            final RestoreInterceptor restoreInterceptor,
            final PublishInterceptor publishInterceptor
        ) {
            this.sourceRoots = List.copyOf(sourceRoots);
            this.outputDirectory = Objects.requireNonNull(outputDirectory, "outputDirectory");
            this.mappings = Map.copyOf(mappings);
            this.snapshots = List.copyOf(snapshots);
            this.restoreInterceptor = Objects.requireNonNull(restoreInterceptor, "restoreInterceptor");
            this.publishInterceptor = Objects.requireNonNull(publishInterceptor, "publishInterceptor");
        }

        void publish() throws IOException {
            try {
                for (final Map.Entry<Path, Path> mapping : mappings.entrySet()) {
                    final Path source = mapping.getKey();
                    final Path target = mapping.getValue();
                    final Path sourceRoot = sourceRoots.stream().filter(source::startsWith).findFirst().orElseThrow();
                    SpringResourceOutputPublisher.publish(
                        sourceRoot, source, outputDirectory, target, publishInterceptor);
                }
                published = true;
            } catch (final IOException | RuntimeException | Error failure) {
                throw SpringResourceOutputPublisher.rollback(snapshots, restoreInterceptor, failure);
            }
        }

        void commit() {
            completed = true;
        }

        void rollback() throws IOException {
            if (!completed && published) {
                restore(snapshots, restoreInterceptor);
                completed = true;
            }
        }
    }

    @FunctionalInterface
    interface RestoreInterceptor {
        void beforeRestore(Path target) throws IOException;
    }

    @FunctionalInterface
    interface PublishInterceptor {
        void beforePublish(Path source, Path target) throws IOException;
    }

    private static final class RestoreFailure extends IOException {
        private static final long serialVersionUID = 1L;

        private RestoreFailure(final Throwable cause) {
            super(cause.getMessage(), cause);
        }
    }

    static final class PublicationFailure extends IOException {
        private static final long serialVersionUID = 1L;
        private final boolean restoreFailed;

        private PublicationFailure(final Throwable publicationFailure, final IOException restoreFailure) {
            super(publicationFailure.getMessage(), publicationFailure);
            restoreFailed = restoreFailure != null;
            if (restoreFailure != null) {
                addSuppressed(restoreFailure);
            }
        }

        boolean restoreFailed() {
            return restoreFailed;
        }

        String diagnosticMessage() {
            if (!restoreFailed) {
                return getMessage();
            }
            return getMessage() + "; resource rollback failed: "
                + SpringResourceOutputPublisher.diagnosticMessage(getSuppressed()[0]);
        }
    }

    /** One byte snapshot shared by classification, logging preparation and publication. */
    static final class InputSnapshot {
        private final Map<Path, Snapshot> files = new LinkedHashMap<>();

        byte[] read(final Path path) throws IOException {
            final Path normalized = path.toAbsolutePath().normalize();
            if (!files.containsKey(normalized)) {
                files.put(normalized, snapshot(normalized.getParent(), normalized));
            }
            return files.get(normalized).bytes();
        }

        boolean existed(final Path path) throws IOException {
            read(path);
            return files.get(path.toAbsolutePath().normalize()).existed();
        }

        void verifyUnchanged() throws IOException {
            for (final Path path : files.keySet()) {
                verifyUnchanged(path);
            }
        }

        void verifyUnchanged(final Path path) throws IOException {
            final Snapshot captured = files.get(path.toAbsolutePath().normalize());
            if (captured == null || captured.existed() != Files.exists(path)
                || (captured.existed() && !Arrays.equals(captured.bytes(), Files.readAllBytes(path)))) {
                throw new IOException("Resource changed after its reload snapshot was captured: " + path);
            }
        }
    }

    private record Snapshot(Path outputRoot, Path target, boolean existed, byte[] bytes) {
        private Snapshot {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }
}
