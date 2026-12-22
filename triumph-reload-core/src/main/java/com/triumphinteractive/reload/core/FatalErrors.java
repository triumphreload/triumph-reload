package com.triumphinteractive.reload.core;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Decides which failures mean that the JVM itself is failing.
 *
 * <p>No engine step or framework adapter may turn such an error into an ordinary reload result. Each one
 * finishes its cleanup and then lets the error through as the primary failure. The one exception is
 * {@link #isOnlyStackOverflow}.</p>
 */
public final class FatalErrors {
    private FatalErrors() {
    }

    /**
     * Returns whether this failure is itself fatal, without looking at its cause.
     *
     * <p>{@code ThreadDeath} is matched by name because the JDK marks the type for removal.</p>
     *
     * @param failure failure to check, may be null
     */
    public static boolean isFatal(final Throwable failure) {
        return failure instanceof VirtualMachineError
            || failure != null && failure.getClass().getName().equals("java.lang.ThreadDeath");
    }

    /**
     * Finds a fatal error in a failure or its causes.
     *
     * <p>Spring Boot and {@code Future} wrap an error that application startup throws, so an adapter that
     * starts an application must look through the wrappers.</p>
     *
     * @param failure failure to check, may be null
     * @return the first fatal error of the cause chain, or null
     */
    public static Error find(final Throwable failure) {
        final Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && visited.add(current); current = current.getCause()) {
            if (isFatal(current)) {
                return (Error) current;
            }
        }
        return null;
    }

    /**
     * Returns the fatal error that a wrapper hides, or the failure itself when there is none.
     *
     * @param failure failure to unwrap
     */
    public static Throwable unwrap(final Throwable failure) {
        final Error fatal = find(failure);
        return fatal == null ? failure : fatal;
    }

    /**
     * Returns whether a stack overflow is the only fatal error in a failure, its causes, and everything
     * suppressed by them.
     *
     * <p>A bean that calls itself without end is an ordinary mistake in application code. The stack is free
     * again after the error unwinds, so an adapter may report it like any other startup failure. It may do so
     * only for the application code it starts, and only after its own cleanup succeeded. Everywhere else a
     * stack overflow stays fatal.</p>
     *
     * @param failure failure to check, may be null
     */
    public static boolean isOnlyStackOverflow(final Throwable failure) {
        final Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        final Deque<Throwable> pending = new ArrayDeque<>();
        if (failure != null) {
            pending.add(failure);
        }
        boolean overflow = false;
        while (!pending.isEmpty()) {
            final Throwable current = pending.remove();
            if (!visited.add(current)) {
                continue;
            }
            if (current instanceof StackOverflowError) {
                overflow = true;
            } else if (isFatal(current)) {
                return false;
            }
            if (current.getCause() != null) {
                pending.add(current.getCause());
            }
            Collections.addAll(pending, current.getSuppressed());
        }
        return overflow;
    }

    /**
     * Throws the failure if it is fatal and does nothing otherwise.
     *
     * @param failure failure to check, may be null
     */
    public static void rethrow(final Throwable failure) {
        if (isFatal(failure)) {
            throw (Error) failure;
        }
    }

    /**
     * Throws a stack overflow that looked recoverable, because the recovery from it failed.
     *
     * <p>The overflow stays primary with the later failure suppressed. Only another kind of fatal error, or
     * a wrapper around one, takes its place, because that says more about the state of the JVM.</p>
     *
     * @param overflow stack overflow that was kept until recovery finished, or null to do nothing
     * @param recoveryFailure failure of the output rollback or of the recovery
     */
    public static void rethrowAfterFailedRecovery(
        final StackOverflowError overflow,
        final Throwable recoveryFailure
    ) {
        if (overflow == null) {
            return;
        }
        final Error later = find(recoveryFailure);
        throw (Error) (later == null || later instanceof StackOverflowError
            ? combine(overflow, recoveryFailure) : combine(later, overflow));
    }

    /**
     * Combines two failures of one operation. The first one stays primary, unless only the second is fatal.
     *
     * @param first earlier failure, may be null
     * @param second later failure, may be null
     * @return the primary failure with the other one suppressed, or null when both are null
     */
    public static Throwable combine(final Throwable first, final Throwable second) {
        if (first == null || second == null || first == second) {
            return first == null ? second : first;
        }
        final boolean secondWins = isFatal(second) && !isFatal(first);
        final Throwable primary = secondWins ? second : first;
        primary.addSuppressed(secondWins ? first : second);
        return primary;
    }
}
