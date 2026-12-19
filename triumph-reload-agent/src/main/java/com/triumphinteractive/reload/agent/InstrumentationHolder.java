package com.triumphinteractive.reload.agent;

import java.lang.instrument.Instrumentation;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe process-wide access to the JVM instrumentation service supplied to the agent.
 */
public final class InstrumentationHolder {
    private static final AtomicReference<Instrumentation> INSTRUMENTATION = new AtomicReference<>();

    private InstrumentationHolder() {
    }

    /**
     * Stores the first instrumentation instance supplied by an agent entry point.
     *
     * @param instrumentation the JVM instrumentation service
     * @return {@code true} when this call stored the instance
     */
    public static boolean set(final Instrumentation instrumentation) {
        return INSTRUMENTATION.compareAndSet(null, Objects.requireNonNull(instrumentation, "instrumentation"));
    }

    /**
     * Returns the installed instrumentation service when the agent has been attached.
     *
     * @return the instrumentation service, if available
     */
    public static Optional<Instrumentation> get() {
        return Optional.ofNullable(INSTRUMENTATION.get());
    }

    /**
     * Reports whether instrumentation has been installed.
     *
     * @return {@code true} when instrumentation is available
     */
    public static boolean isAvailable() {
        return INSTRUMENTATION.get() != null;
    }
}
