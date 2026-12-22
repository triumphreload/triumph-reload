package com.triumphinteractive.reload.core;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/**
 * Repeats a file operation that another process blocks for a moment.
 *
 * <p>On Windows a virus scanner, an indexer or an IDE can hold a file open while the engine replaces it. The
 * operation then fails with {@link AccessDeniedException} or a plain {@link FileSystemException}, and works a
 * few milliseconds later. Every other failure, such as a missing file, is thrown at once. An {@link Error} is
 * never caught here.</p>
 */
public final class FileLockRetry {
    static final int ATTEMPTS = 5;
    private static final long BACKOFF_MILLIS = 20L;

    private FileLockRetry() {
    }

    /** One file operation that can be repeated. */
    @FunctionalInterface
    public interface FileOperation {
        /** Runs the operation once. */
        void run() throws IOException;
    }

    /** Waits before the next attempt. */
    @FunctionalInterface
    interface Pause {
        void beforeRetry(long millis) throws InterruptedException;
    }

    /**
     * Runs an operation and repeats it while the file is locked.
     *
     * @param path file to name when the wait is interrupted
     * @param operation operation to run; it must leave the files unchanged when it fails
     * @throws IOException the last failure with the first one suppressed, or a failure that is not a lock
     */
    public static void run(final Path path, final FileOperation operation) throws IOException {
        run(path, operation, Thread::sleep);
    }

    static void run(final Path path, final FileOperation operation, final Pause pause) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(operation, "operation");
        FileSystemException first = null;
        for (int attempt = 1; ; attempt++) {
            try {
                operation.run();
                return;
            } catch (final FileSystemException failure) {
                if (first == null) {
                    first = failure;
                } else if (first != failure) {
                    failure.addSuppressed(first);
                }
                if (attempt == ATTEMPTS || !isLockFailure(failure)) {
                    throw failure;
                }
                pause(attempt, path, failure, pause);
            }
        }
    }

    /**
     * Replaces a target file with a prepared file, atomically when the target is not locked.
     *
     * <p>When every move fails because the target is locked, the content is copied as the last resort. A
     * caller must therefore be able to restore the target.</p>
     *
     * @param source prepared file in the directory of the target
     * @param target file to create or replace
     * @throws IOException when the target cannot be replaced
     */
    public static void replace(final Path source, final Path target) throws IOException {
        replace(source, target, new NioMoves(), Thread::sleep);
    }

    static void replace(
        final Path source,
        final Path target,
        final Moves moves,
        final Pause pause
    ) throws IOException {
        try {
            run(target, () -> {
                try {
                    moves.atomic(source, target);
                } catch (final AtomicMoveNotSupportedException unsupported) {
                    moves.plain(source, target);
                } catch (final FileSystemException atomicFailure) {
                    if (!isLockFailure(atomicFailure)) {
                        throw atomicFailure;
                    }
                    // Windows denies an atomic replacement of an open file, but may allow a plain one.
                    try {
                        moves.plain(source, target);
                    } catch (final FileSystemException plainFailure) {
                        if (plainFailure != atomicFailure) {
                            plainFailure.addSuppressed(atomicFailure);
                        }
                        throw plainFailure;
                    }
                }
            }, pause);
        } catch (final FileSystemException locked) {
            if (!isLockFailure(locked)) {
                throw locked;
            }
            try {
                moves.copy(source, target);
            } catch (final IOException copyFailure) {
                if (copyFailure != locked) {
                    copyFailure.addSuppressed(locked);
                }
                throw new IOException("Cannot replace locked resource " + target + " after " + ATTEMPTS
                    + " attempts: " + copyFailure.getMessage(), copyFailure);
            }
        }
    }

    /**
     * Deletes a file if it exists and repeats the deletion while the file is locked.
     *
     * @param path file to delete
     * @throws IOException when the file cannot be deleted
     */
    public static void deleteIfExists(final Path path) throws IOException {
        run(path, () -> Files.deleteIfExists(path));
    }

    static boolean isLockFailure(final FileSystemException failure) {
        return failure instanceof AccessDeniedException || failure.getClass() == FileSystemException.class;
    }

    private static void pause(
        final int attempt,
        final Path path,
        final FileSystemException failure,
        final Pause pause
    ) throws IOException {
        try {
            pause.beforeRetry(BACKOFF_MILLIS * attempt);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            final IOException stopped = new IOException("Interrupted while replacing locked resource " + path, interrupted);
            stopped.addSuppressed(failure);
            throw stopped;
        }
    }

    /** The file system calls behind {@link #replace(Path, Path)}. */
    interface Moves {
        void atomic(Path source, Path target) throws IOException;

        void plain(Path source, Path target) throws IOException;

        void copy(Path source, Path target) throws IOException;
    }

    private static final class NioMoves implements Moves {
        @Override
        public void atomic(final Path source, final Path target) throws IOException {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override
        public void plain(final Path source, final Path target) throws IOException {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override
        public void copy(final Path source, final Path target) throws IOException {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
