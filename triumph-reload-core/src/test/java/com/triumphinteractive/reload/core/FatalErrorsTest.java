package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class FatalErrorsTest {
    private final OutOfMemoryError fatal = new OutOfMemoryError("fatal");
    private final IllegalStateException ordinary = new IllegalStateException("ordinary");

    @Test
    void onlyJvmFailuresAreFatal() {
        assertTrue(FatalErrors.isFatal(fatal));
        assertTrue(FatalErrors.isFatal(new StackOverflowError()));
        assertFalse(FatalErrors.isFatal(new NoClassDefFoundError()));
        assertFalse(FatalErrors.isFatal(new AssertionError()));
        assertFalse(FatalErrors.isFatal(ordinary));
        assertFalse(FatalErrors.isFatal(null));
        assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> FatalErrors.rethrow(fatal)));
        assertDoesNotThrow(() -> FatalErrors.rethrow(ordinary));
    }

    @Test
    void findsAFatalErrorBehindWrappers() {
        final Throwable wrapped = new ExecutionException(new IllegalStateException(fatal));
        assertFalse(FatalErrors.isFatal(wrapped));
        assertSame(fatal, FatalErrors.find(wrapped));
        assertSame(fatal, FatalErrors.unwrap(wrapped));
        assertSame(ordinary, FatalErrors.unwrap(ordinary));
        final Exception first = new Exception("first");
        first.initCause(new Exception("second", first));
        assertNull(FatalErrors.find(first), "a cause cycle must end");
    }

    @Test
    void aStackOverflowIsRecoverableOnlyWithoutAnotherFatalError() {
        assertTrue(FatalErrors.isOnlyStackOverflow(new StackOverflowError()));
        assertTrue(FatalErrors.isOnlyStackOverflow(new ExecutionException(new IllegalStateException(new StackOverflowError()))));
        assertFalse(FatalErrors.isOnlyStackOverflow(null));
        assertFalse(FatalErrors.isOnlyStackOverflow(ordinary));
        for (final Error other : new Error[] {fatal, new InternalError(), new UnknownError()}) {
            assertFalse(FatalErrors.isOnlyStackOverflow(other));
            assertFalse(FatalErrors.isOnlyStackOverflow(new IllegalStateException(other)));
            final StackOverflowError causedBy = new StackOverflowError();
            causedBy.initCause(other);
            assertFalse(FatalErrors.isOnlyStackOverflow(causedBy));
            final Throwable suppressing = new StackOverflowError();
            suppressing.addSuppressed(new IllegalStateException(other));
            assertFalse(FatalErrors.isOnlyStackOverflow(new ExecutionException(suppressing)));
        }
        final Exception first = new Exception("first");
        first.initCause(new Exception("second", first));
        assertFalse(FatalErrors.isOnlyStackOverflow(first), "a cause cycle must end");
    }

    @Test
    void failedRecoveryThrowsTheStackOverflowUnlessAStrongerErrorFollowed() {
        assertDoesNotThrow(() -> FatalErrors.rethrowAfterFailedRecovery(null, fatal));
        final StackOverflowError nested = new StackOverflowError("in recovery");
        for (final Throwable later : new Throwable[] {ordinary, nested, new IllegalStateException(nested)}) {
            final StackOverflowError overflow = new StackOverflowError("original");
            assertSame(overflow, assertThrows(StackOverflowError.class,
                () -> FatalErrors.rethrowAfterFailedRecovery(overflow, later)));
            assertArrayEquals(new Throwable[] {later}, overflow.getSuppressed());
            assertSame(overflow, assertThrows(StackOverflowError.class,
                () -> FatalErrors.rethrowAfterFailedRecovery(overflow, overflow)));
        }
        final StackOverflowError overflow = new StackOverflowError("original");
        assertSame(fatal, assertThrows(OutOfMemoryError.class,
            () -> FatalErrors.rethrowAfterFailedRecovery(overflow, new IllegalStateException(fatal))));
        assertArrayEquals(new Throwable[] {overflow}, fatal.getSuppressed());
    }

    @Test
    void fatalErrorBecomesPrimaryWithoutLosingTheOther() {
        assertSame(fatal, FatalErrors.combine(ordinary, fatal));
        assertArrayEquals(new Throwable[] {ordinary}, fatal.getSuppressed());

        final Exception later = new Exception("later");
        assertSame(ordinary, FatalErrors.combine(ordinary, later));
        assertArrayEquals(new Throwable[] {later}, ordinary.getSuppressed());
        assertSame(later, FatalErrors.combine(null, later));
        assertSame(later, FatalErrors.combine(later, null));
        assertSame(later, FatalErrors.combine(later, later));
        assertNull(FatalErrors.combine(null, null));
    }
}
