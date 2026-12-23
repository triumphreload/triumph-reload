package com.triumphinteractive.reload.spring;

import java.time.Duration;
import java.util.Objects;

/**
 * State that all restarts of one attached application share: the limits, the thread of the last {@code main}
 * method, and whether anything may still start.
 *
 * <p>A reload transaction waits for a restart while it holds the lock that closing the engine needs. Whoever
 * closes the engine therefore has to end the restart first. That matters most when the JVM exits, because the
 * replacement may have asked for the exit itself and never continues.</p>
 */
final class RestartLifecycle {
    static final String STARTUP_TIMEOUT = "triumph.reload.spring.startupTimeoutSeconds";
    private static final int DEFAULT_STARTUP_SECONDS = 300;
    private static final int MAX_STARTUP_SECONDS = 3600;
    private static final Duration DEFAULT_UNWIND_TIMEOUT = Duration.ofSeconds(10);

    private final Duration startupTimeout;
    private final Duration unwindTimeout;
    private Thread mainThread;
    private SpringApplicationRestart.Startup current;
    private String shutdownReason;

    /** Creates a lifecycle with the configured startup timeout. */
    RestartLifecycle() {
        this(configuredStartupTimeout(), DEFAULT_UNWIND_TIMEOUT);
    }

    /**
     * Creates a lifecycle.
     *
     * @param startupTimeout longest time from the start of {@code main} until the application is ready
     * @param unwindTimeout longest time that a failed or cancelled application gets to end before the caller
     *     continues without it
     */
    RestartLifecycle(final Duration startupTimeout, final Duration unwindTimeout) {
        this.startupTimeout = Objects.requireNonNull(startupTimeout, "startupTimeout");
        this.unwindTimeout = Objects.requireNonNull(unwindTimeout, "unwindTimeout");
    }

    private static Duration configuredStartupTimeout() {
        final String value = System.getProperty(STARTUP_TIMEOUT);
        if (value == null) {
            return Duration.ofSeconds(DEFAULT_STARTUP_SECONDS);
        }
        try {
            final int seconds = Integer.parseInt(value.trim());
            if (seconds >= 1 && seconds <= MAX_STARTUP_SECONDS) {
                return Duration.ofSeconds(seconds);
            }
        } catch (final NumberFormatException invalid) {
            // Reported below together with a number outside the range.
        }
        throw new IllegalArgumentException(STARTUP_TIMEOUT + " must be a whole number of seconds from 1 to "
            + MAX_STARTUP_SECONDS + ", but was '" + value + "'");
    }

    Duration startupTimeout() {
        return startupTimeout;
    }

    Duration unwindTimeout() {
        return unwindTimeout;
    }

    /** Returns why nothing may start any more, or null. */
    synchronized String shutdownReason() {
        return shutdownReason;
    }

    /** Returns false when nothing may start any more. */
    synchronized boolean begin(final SpringApplicationRestart.Startup startup) {
        if (shutdownReason != null) {
            return false;
        }
        current = startup;
        return true;
    }

    synchronized void end(final SpringApplicationRestart.Startup startup) {
        if (current == startup) {
            current = null;
        }
    }

    /**
     * Ends the restart that is under way and prevents every later one. Never waits.
     *
     * @param reason why, for the outcome of the reload
     * @param jvmExit whether the JVM is exiting, so the threads of the application cannot be expected to end
     */
    void shutdown(final String reason, final boolean jvmExit) {
        final SpringApplicationRestart.Startup active;
        synchronized (this) {
            if (shutdownReason == null) {
                shutdownReason = reason;
            }
            active = current;
        }
        if (active != null) {
            active.shutdown(reason, jvmExit);
        }
    }

    synchronized Thread mainThread() {
        return mainThread;
    }

    synchronized void mainStarted(final Thread thread) {
        mainThread = thread;
    }

    /**
     * Stops the {@code main} method of the application that was just closed, if it still blocks. Its stack
     * would otherwise keep the old classes alive. The thread that started the JVM is never interrupted.
     *
     * @param previous thread that was current when the restart began, or null
     */
    void stopMain(final Thread previous) {
        synchronized (this) {
            if (previous == null || mainThread != previous) {
                return;
            }
            mainThread = null;
        }
        previous.interrupt();
    }
}
