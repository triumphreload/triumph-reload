package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileLockRetryTest {
    private static final Path FILE = Path.of("locked.class");

    @Test
    void repeatsALockedOperationWithGrowingPauses() throws IOException {
        final AtomicInteger calls = new AtomicInteger();
        final List<Long> pauses = new ArrayList<>();

        FileLockRetry.run(FILE, () -> {
            if (calls.incrementAndGet() < 4) {
                throw calls.get() == 2 ? new AccessDeniedException("locked") : new FileSystemException("in use");
            }
        }, pauses::add);

        assertEquals(4, calls.get());
        assertEquals(List.of(20L, 40L, 60L), pauses);
    }

    @Test
    void givesUpAfterTheLastAttemptWithTheFirstFailureAttached() {
        final List<FileSystemException> thrown = new ArrayList<>();

        final IOException failure = assertThrows(IOException.class, () -> FileLockRetry.run(FILE, () -> {
            thrown.add(new AccessDeniedException("attempt " + thrown.size()));
            throw thrown.getLast();
        }, millis -> { }));

        assertEquals(FileLockRetry.ATTEMPTS, thrown.size());
        assertSame(thrown.getLast(), failure);
        assertArrayEquals(new Throwable[] {thrown.getFirst()}, failure.getSuppressed());
    }

    @Test
    void oneExceptionInstanceThrownRepeatedlyIsNotSuppressedByItself() {
        final AccessDeniedException same = new AccessDeniedException("same");

        assertSame(same, assertThrows(IOException.class, () -> FileLockRetry.run(FILE, () -> {
            throw same;
        }, millis -> { })));

        assertEquals(0, same.getSuppressed().length);
    }

    @Test
    void neverRepeatsAFailureThatIsNotALock() {
        for (final Throwable failure : List.of(new NoSuchFileException("missing"),
            new FileAlreadyExistsException("exists"), new IOException("disk"), new SecurityException("denied"),
            new OutOfMemoryError("injected"), new StackOverflowError("injected"))) {
            final AtomicInteger calls = new AtomicInteger();
            assertSame(failure, assertThrows(Throwable.class, () -> FileLockRetry.run(FILE, () -> {
                calls.incrementAndGet();
                if (failure instanceof IOException exception) {
                    throw exception;
                }
                if (failure instanceof RuntimeException exception) {
                    throw exception;
                }
                throw (Error) failure;
            }, millis -> { })));
            assertEquals(1, calls.get(), failure::toString);
        }
    }

    @Test
    void anInterruptStopsTheRetriesAndStaysVisible() {
        final AtomicInteger calls = new AtomicInteger();
        Thread.currentThread().interrupt();
        final IOException failure;
        final boolean interrupted;
        try {
            failure = assertThrows(IOException.class, () -> FileLockRetry.run(FILE, () -> {
                calls.incrementAndGet();
                throw new AccessDeniedException("locked");
            }));
        } finally {
            interrupted = Thread.interrupted();
        }

        assertTrue(interrupted, "the interrupt flag must be restored");
        assertEquals(1, calls.get());
        assertInstanceOf(InterruptedException.class, failure.getCause());
        assertInstanceOf(AccessDeniedException.class, failure.getSuppressed()[0]);
    }

    @Test
    void replaceTriesAPlainMoveThenCopiesWhenTheLockStays() throws IOException {
        final ScriptedMoves moves = new ScriptedMoves();
        moves.atomicFailure = new AccessDeniedException("atomic");
        moves.plainFailure = new FileSystemException("plain");

        FileLockRetry.replace(Path.of("new"), FILE, moves, millis -> { });

        assertEquals(List.of("atomic", "plain", "atomic", "plain", "atomic", "plain", "atomic", "plain", "atomic",
            "plain", "copy"), moves.calls);
    }

    @Test
    void replaceReportsALockThatNeverEnds() {
        final ScriptedMoves moves = new ScriptedMoves();
        moves.atomicFailure = new AccessDeniedException("atomic");
        moves.plainFailure = moves.atomicFailure;
        moves.copyFailure = moves.atomicFailure;

        final IOException failure = assertThrows(IOException.class,
            () -> FileLockRetry.replace(Path.of("new"), FILE, moves, millis -> { }));

        assertTrue(failure.getMessage().startsWith("Cannot replace locked resource " + FILE + " after 5 attempts"),
            failure::getMessage);
    }

    @Test
    void replaceFallsBackAtOnceWithoutAtomicMoves() throws IOException {
        final ScriptedMoves moves = new ScriptedMoves();
        moves.atomicFailure = new AtomicMoveNotSupportedException("a", "b", "unsupported");

        FileLockRetry.replace(Path.of("new"), FILE, moves, millis -> { });

        assertEquals(List.of("atomic", "plain"), moves.calls);
    }

    @Test
    void replaceNeverCopiesAfterAFailureThatIsNotALock() {
        final ScriptedMoves moves = new ScriptedMoves();
        moves.atomicFailure = new NoSuchFileException("new");

        assertThrows(NoSuchFileException.class,
            () -> FileLockRetry.replace(Path.of("new"), FILE, moves, millis -> { }));

        assertEquals(List.of("atomic"), moves.calls);
    }

    @Test
    void replacesAndDeletesRealFiles(@TempDir final Path directory) throws IOException {
        final Path source = Files.writeString(directory.resolve("source"), "new");
        final Path target = Files.writeString(directory.resolve("target"), "old");

        FileLockRetry.replace(source, target);
        assertEquals("new", Files.readString(target));
        assertFalse(Files.exists(source));

        FileLockRetry.deleteIfExists(target);
        FileLockRetry.deleteIfExists(target);
        assertFalse(Files.exists(target));
    }

    private static final class ScriptedMoves implements FileLockRetry.Moves {
        private final List<String> calls = new ArrayList<>();
        private FileSystemException atomicFailure;
        private FileSystemException plainFailure;
        private FileSystemException copyFailure;

        @Override
        public void atomic(final Path source, final Path target) throws IOException {
            call("atomic", atomicFailure);
        }

        @Override
        public void plain(final Path source, final Path target) throws IOException {
            call("plain", plainFailure);
        }

        @Override
        public void copy(final Path source, final Path target) throws IOException {
            call("copy", copyFailure);
        }

        private void call(final String name, final FileSystemException failure) throws IOException {
            calls.add(name);
            if (failure != null) {
                throw failure;
            }
        }
    }
}
