package com.triumphinteractive.reload.gradle;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.agent.EnhancedRuntimeRequirement;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ReloadEngine;

/**
 * Development-only entry point that starts Triumph Reload before invoking an application's main class.
 */
public final class TriumphReloadLauncher {
    private static final String APPLICATION_MAIN_CLASS = "triumph.reload.application-main-class";
    private static final String SOURCE_ROOTS = "triumph.reload.source-roots";
    private static final String OUTPUT_DIRECTORY = "triumph.reload.output-directory";
    private static final String POLL_INTERVAL_MILLIS = "triumph.reload.poll-interval-ms";
    private static final String QUIET_PERIOD_MILLIS = "triumph.reload.quiet-period-ms";

    private TriumphReloadLauncher() {
    }

    /**
     * Starts the development reload engine and invokes the application main class configured by the Gradle plugin.
     *
     * @param args arguments forwarded to the configured application main class
     * @throws Exception when the configured application main class cannot run
     */
    public static void main(final String[] args) throws Exception {
        EnhancedRuntimeRequirement.requireForActiveReload();
        if (autoAttachEnabled()) {
            System.out.println("[triumph] deferring engine start until the application context is ready");
        } else {
            final ReloadEngine engine = startEngine();
            Runtime.getRuntime().addShutdownHook(new Thread(engine::close, "triumph-reload-engine-shutdown"));
        }
        invokeApplication(args);
    }

    static boolean autoAttachEnabled() {
        return "auto".equalsIgnoreCase(System.getProperty("triumph.reload.attach", "launcher"));
    }

    private static ReloadEngine startEngine() {
        final EngineConfig config = new EngineConfig(
            sourceRoots(),
            Path.of(requiredProperty(OUTPUT_DIRECTORY)),
            Duration.ofMillis(longProperty(POLL_INTERVAL_MILLIS)),
            Duration.ofMillis(longProperty(QUIET_PERIOD_MILLIS)),
            Thread.currentThread().getContextClassLoader());
        final ReloadEngine engine = new ReloadEngine(config, new ConsoleReloadListener());
        engine.start();
        System.out.println("[triumph] watching source roots with the Gradle development launcher");
        return engine;
    }

    /** Returns every configured root. The watcher picks up a root that does not exist yet once it is created. */
    static List<Path> sourceRoots() {
        final List<Path> roots = Arrays.stream(requiredProperty(SOURCE_ROOTS).split(";")).map(Path::of).toList();
        if (roots.stream().noneMatch(Files::isDirectory)) {
            throw new IllegalStateException("Triumph Reload source roots are missing or not directories");
        }
        return roots;
    }

    private static long longProperty(final String propertyName) {
        return Long.parseLong(requiredProperty(propertyName));
    }

    private static String requiredProperty(final String propertyName) {
        final String value = System.getProperty(propertyName);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required Triumph Reload property: " + propertyName);
        }
        return value;
    }

    private static void invokeApplication(final String[] args) throws Exception {
        final Class<?> application = Class.forName(requiredProperty(APPLICATION_MAIN_CLASS));
        final Method main = application.getMethod("main", String[].class);
        try {
            main.invoke(null, (Object) args);
        } catch (final InvocationTargetException exception) {
            rethrowApplicationFailure(exception.getCause());
        }
    }

    private static void rethrowApplicationFailure(final Throwable failure) throws Exception {
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Application main failed.", failure);
    }

    private static final class ConsoleReloadListener implements ReloadListener {
        private final AtomicLong startedAt = new AtomicLong();

        @Override
        public void onClassified(final ChangeSet set, final ReloadTier tier) {
        }

        @Override
        public void onReloadStarted(final ReloadTier tier) {
            startedAt.set(System.nanoTime());
        }

        @Override
        public void onReloadCompleted(
            final ReloadTier tier,
            final boolean applied,
            final String detail,
            final Duration duration
        ) {
            print(tier, applied, duration, detail);
        }

        @Override
        public void onReloadDecided(final com.triumphinteractive.reload.core.ReloadDecision decision) {
            System.out.printf(
                "[triumph] decision classified=%s selected=%s enhancedCandidate=%s enhancedSupported=%s policyAllowed=%s mutationAttempted=%s denyReason=%s%n",
                decision.classifiedTier(),
                decision.selectedTier(),
                decision.enhancedCandidate(),
                decision.enhancedSupported(),
                decision.policyAllowed(),
                decision.mutationAttempted(),
                decision.denyReason().isEmpty() ? "none" : decision.denyReason());
        }

        @Override
        public void onReloadFailed(final ReloadTier tier, final Throwable error) {
            final ReloadTier reportedTier = tier == ReloadTier.IN_PLACE ? ReloadTier.CONTEXT_REBUILD : tier;
            final long start = startedAt.get();
            final Duration duration = start == 0L ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - start);
            final String detail = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            print(reportedTier, false, duration, detail);
        }

        private static String requiredAction(final ReloadTier tier) {
            return tier == ReloadTier.JVM_RESTART
                ? "Restart the JVM to apply the change."
                : "Rebuild the application context to apply the structural change.";
        }

        private static void print(
            final ReloadTier tier,
            final boolean applied,
            final Duration duration,
            final String detail
        ) {
            System.out.printf(
                "[triumph] tier=%s applied=%s in %dms - %s%n",
                tier,
                applied,
                duration.toMillis(),
                detail);
        }
    }
}
