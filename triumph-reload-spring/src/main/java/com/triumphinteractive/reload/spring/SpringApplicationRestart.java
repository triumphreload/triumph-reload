package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationRunListener;
import org.springframework.boot.bootstrap.ConfigurableBootstrapContext;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.event.ApplicationStartingEvent;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import com.triumphinteractive.reload.browser.BrowserEndpoint;
import com.triumphinteractive.reload.core.FatalErrors;

/**
 * Starts a Spring Boot application again by running its own {@code main} method.
 *
 * <p>Only {@code main} knows how the application configures {@link SpringApplication}: extra sources,
 * initializers, listeners, default properties, or a subclass. Running it with the replacement class
 * loader applies all of that with the new classes. Spring Boot then does everything it does for an
 * ordinary start, such as registering {@code ApplicationArguments} and calling runners.</p>
 *
 * <p>{@code main} runs on a thread of its own, because it can block after the application is ready.
 * The first {@code SpringApplication} that it runs becomes the replacement.</p>
 *
 * <p>The wait for it is limited, and {@link RestartLifecycle} can end it at any time. A restart that was ended
 * can never close the current context, publish its own one or leave one behind: each step of the application
 * checks first whether it may continue. When application code ignores the interrupt, the caller releases the
 * context itself, so the next start finds the port free.</p>
 */
final class SpringApplicationRestart implements Supplier<ConfigurableApplicationContext> {
    /** Longer than Spring waits by default for one phase of a graceful shutdown. */
    private static final Duration RELEASE_TIMEOUT = Duration.ofSeconds(60);

    private final String mainClassName;
    private final String[] arguments;
    private final Supplier<ClassLoader> classLoader;
    private final RestartLifecycle lifecycle;

    /**
     * Creates a restart.
     *
     * @param mainClassName class whose {@code main} method starts the application
     * @param arguments arguments that the application passed to {@code SpringApplication.run}
     * @param classLoader supplies the loader for the application classes
     * @param lifecycle state that all restarts of the attached application share
     */
    SpringApplicationRestart(
        final String mainClassName,
        final String[] arguments,
        final Supplier<ClassLoader> classLoader,
        final RestartLifecycle lifecycle
    ) {
        this.mainClassName = Objects.requireNonNull(mainClassName, "mainClassName");
        this.arguments = arguments.clone();
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    }

    /** Not supported, because Spring Boot refreshes the context itself. */
    @Override
    public ConfigurableApplicationContext get() {
        throw new UnsupportedOperationException("Start the application through ContextRebuilder.");
    }

    /**
     * Runs the application until it is ready, failed, or was cancelled.
     *
     * @param beforeRefresh receives the prepared context right before Spring Boot refreshes it
     */
    Attempt start(final Consumer<ConfigurableApplicationContext> beforeRefresh) {
        final String stopped = lifecycle.shutdownReason();
        if (stopped != null) {
            return new Attempt(null, new RestartCancelledException(stopped), null);
        }
        final Startup startup = new Startup(classLoader.get(), beforeRefresh);
        try {
            if (!lifecycle.begin(startup)) {
                startup.state.cancel(lifecycle.shutdownReason());
                return startup.finish();
            }
            try {
                startup.thread.start();
            } catch (final RuntimeException | Error failure) {
                startup.state.fail(failure);
                startup.settled.countDown();
            }
            return startup.awaitOutcome();
        } finally {
            lifecycle.end(startup);
        }
    }

    private static Throwable closeLoader(final ClassLoader loader, final Throwable failure) {
        if (!(loader instanceof ReloadClassLoader reloadLoader)) {
            return failure;
        }
        try {
            reloadLoader.close();
            return failure;
        } catch (final IOException | RuntimeException | Error closeFailure) {
            return FatalErrors.combine(failure, closeFailure);
        }
    }

    private static void invokeMain(final Class<?> type, final String[] arguments) throws Exception {
        final Method main = mainMethod(type);
        main.setAccessible(true);
        Object target = null;
        try {
            if (!Modifier.isStatic(main.getModifiers())) {
                final Constructor<?> constructor = type.getDeclaredConstructor();
                constructor.setAccessible(true);
                target = constructor.newInstance();
            }
            if (main.getParameterCount() == 0) {
                main.invoke(target);
            } else {
                main.invoke(target, (Object) arguments);
            }
        } catch (final InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Error error) {
                throw error;
            }
            throw wrapped.getCause() instanceof Exception exception ? exception : wrapped;
        }
    }

    private static Method mainMethod(final Class<?> type) throws NoSuchMethodException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (final Class<?>[] parameters : new Class<?>[][] {{String[].class}, {}}) {
                try {
                    return current.getDeclaredMethod("main", parameters);
                } catch (final NoSuchMethodException absent) {
                    continue;
                }
            }
        }
        throw new NoSuchMethodException(type.getName() + " has no main method");
    }

    /**
     * Result of one start.
     *
     * @param context started or failed context, or null when none was created or when the application of a
     *     cancelled start still runs, whose context was already released
     * @param failure reason why the application did not become ready, or null after a success
     * @param cleanupFailure failure to close what the failed start created, or null
     */
    record Attempt(ConfigurableApplicationContext context, Throwable failure, Throwable cleanupFailure) {
    }

    final class Startup implements Runnable, SpringApplicationRunListener {
        private final ClassLoader loader;
        private final Consumer<ConfigurableApplicationContext> beforeRefresh;
        private final RestartState state = new RestartState(mainClassName);
        private final Thread previousMain = lifecycle.mainThread();
        private final Thread thread;
        /** Opens when {@code main} ended, or when the JVM exits and it may never end. */
        private final CountDownLatch settled = new CountDownLatch(1);
        private ConfigurableBootstrapContext bootstrapContext;
        private ConfigurableEnvironment environment;
        private volatile RestartedContext context;
        /** Opens when the context of a blocked application was released, or when the JVM exits. */
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile boolean exiting;
        private Throwable cleanupFailure;
        private boolean closingCurrent;
        private boolean unwound;
        private boolean abandoned;

        private Startup(final ClassLoader loader, final Consumer<ConfigurableApplicationContext> beforeRefresh) {
            this.loader = loader;
            this.beforeRefresh = beforeRefresh;
            // Threads that the application creates inherit this. A daemon would let the JVM exit under them.
            thread = Thread.ofPlatform().daemon(false).name("triumph-application-main").unstarted(this);
            thread.setContextClassLoader(loader);
            state.register(loader, thread);
        }

        private Attempt awaitOutcome() {
            boolean interrupted = false;
            try {
                final Duration limit = lifecycle.startupTimeout();
                interrupted = awaitUninterruptibly(state.outcome(), limit);
                if (state.isStarting()) {
                    cancel(mainClassName + " was not ready within " + limit.toSeconds() + " s; raise "
                        + RestartLifecycle.STARTUP_TIMEOUT + " if the application needs longer", true);
                }
                if (!state.isReady()) {
                    // A recovery must not start while Spring Boot still reports this failure.
                    interrupted |= awaitUninterruptibly(settled, lifecycle.unwindTimeout());
                }
                return finish();
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /** Hands the result to the caller, or everything that is left to the thread that still uses it. */
        private Attempt finish() {
            if (state.isReady()) {
                lifecycle.mainStarted(thread);
                state.end();
                return new Attempt(context.context(), null, null);
            }
            final Throwable failure = state.failure();
            final boolean stillRunning;
            Throwable cleanup;
            synchronized (this) {
                stillRunning = thread.isAlive() && !unwound;
                abandoned = stillRunning && state.isCancelled();
                cleanup = cleanupFailure;
            }
            cleanup = RestartState.releaseAll(state.end(), cleanup);
            if (abandoned) {
                return new Attempt(null, failure, FatalErrors.combine(cleanup, releaseAbandoned()));
            }
            if (stillRunning) {
                // A main method that catches the failure can still block. Nothing needs this thread any more.
                thread.interrupt();
            }
            final RestartedContext failed = context;
            return new Attempt(failed == null ? null : failed.context(), failure, closeLoader(loader, cleanup));
        }

        /**
         * Releases the context of a cancelled start whose own thread still runs. A runner that ignores interrupts
         * would otherwise keep the port of a refreshed context, so not even the previous application could start.
         */
        private Throwable releaseAbandoned() {
            final RestartedContext blocked = context;
            if (blocked == null || exiting) {
                // An exiting JVM closes its contexts itself, and the thread may be the one that waits for it.
                return null;
            }
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean finished = new AtomicBoolean();
            final Thread releasing = Thread.ofPlatform().daemon(true).name("triumph-release-cancelled-application")
                .unstarted(() -> {
                    try {
                        failure.set(blocked.release());
                    } finally {
                        finished.set(true);
                        released.countDown();
                    }
                });
            releasing.setContextClassLoader(loader);
            releasing.start();
            if (awaitUninterruptibly(released, RELEASE_TIMEOUT)) {
                Thread.currentThread().interrupt();
            }
            if (finished.get() || exiting) {
                return failure.get();
            }
            final String message = "The context of the cancelled restart of " + mainClassName
                + " did not close within " + RELEASE_TIMEOUT.toSeconds() + " s and may still hold its resources";
            System.err.println("[triumph] " + message);
            return new IllegalStateException(message);
        }

        void shutdown(final String reason, final boolean jvmExit) {
            if (!jvmExit) {
                cancel(reason, false);
                return;
            }
            exiting = true;
            state.cancel(reason);
            // The thread may be the one that waits for the exit, so neither wait for it nor disturb it.
            settled.countDown();
            released.countDown();
        }

        /**
         * Cancels the start unless it is already decided.
         *
         * @param always whether to interrupt the thread even while it closes the current context
         */
        private void cancel(final String reason, final boolean always) {
            final boolean interrupt;
            synchronized (this) {
                interrupt = state.cancel(reason) && (always || !closingCurrent);
            }
            if (interrupt) {
                thread.interrupt();
            }
        }

        @Override
        public void run() {
            try {
                state.requireAccepted();
                SpringApplication.withHook(this::listenerFor, () -> {
                    invokeMain(Class.forName(mainClassName, true, loader), arguments.clone());
                    return null;
                });
                if (!state.isReady()) {
                    state.fail(new IllegalStateException(context == null
                        ? mainClassName + ".main returned without running a SpringApplication on its own thread; "
                            + "restart the JVM to apply this change"
                        : "The application closed its context before it was ready"));
                }
            } catch (final Throwable thrown) {
                if (state.isReady()) {
                    finishAfterReady(thrown);
                } else {
                    recordFailure(thrown);
                }
            } finally {
                final boolean closeHere;
                synchronized (this) {
                    unwound = true;
                    closeHere = abandoned;
                }
                settled.countDown();
                if (closeHere) {
                    closeAbandoned();
                }
            }
        }

        /** Closes what a cancelled start created after its caller stopped waiting. */
        private void closeAbandoned() {
            // Another thread may still release the context, and needs the class loader for that.
            final RestartedContext late = context;
            final Throwable failure = closeLoader(loader, late == null ? null : late.close());
            if (failure != null) {
                System.err.println("[triumph] Closing the cancelled restart of " + mainClassName + " failed: "
                    + failure);
                FatalErrors.rethrow(failure);
            }
        }

        /** Spring Cloud and similar libraries run an application inside another one. Only the first counts. */
        private SpringApplicationRunListener listenerFor(final SpringApplication started) {
            return state.claim(started) ? this : null;
        }

        @Override
        public void starting(final ConfigurableBootstrapContext startingContext) {
            state.requireAccepted();
            bootstrapContext = startingContext;
        }

        @Override
        public void environmentPrepared(
            final ConfigurableBootstrapContext startingContext,
            final ConfigurableEnvironment preparedEnvironment
        ) {
            state.requireAccepted();
            environment = preparedEnvironment;
        }

        @Override
        public void contextPrepared(final ConfigurableApplicationContext prepared) {
            context = RestartedContext.track(prepared, state);
            state.requireAccepted();
            // Without this, the context answers with the class loader of whatever thread asks.
            prepared.setClassLoader(loader);
        }

        @Override
        public void contextLoaded(final ConfigurableApplicationContext loaded) {
            context.loaded();
            BrowserEndpoint.registerInitializer(loaded);
            synchronized (this) {
                // From here on, a cancellation comes too late to keep the current context.
                state.requireAccepted();
                closingCurrent = true;
            }
            try {
                beforeRefresh.accept(loaded);
            } finally {
                synchronized (this) {
                    closingCurrent = false;
                }
            }
            state.requireAccepted();
            lifecycle.stopMain(previousMain);
            initializeLogging();
        }

        /** Closing the old context shut the logging system down, so it needs the new configuration again. */
        private void initializeLogging() {
            final SpringApplication application = state.application();
            if (application == null) {
                // The start was cancelled meanwhile. The next step ends it.
                return;
            }
            for (final ApplicationListener<?> listener : application.getListeners()) {
                if (listener instanceof LoggingApplicationListener logging) {
                    logging.onApplicationEvent(
                        new ApplicationStartingEvent(bootstrapContext, application, arguments));
                    logging.onApplicationEvent(new ApplicationEnvironmentPreparedEvent(
                        bootstrapContext, application, arguments, environment));
                }
            }
        }

        @Override
        public void started(final ConfigurableApplicationContext started, final Duration timeTaken) {
            context.markRefreshed();
            state.requireAccepted();
        }

        @Override
        public void ready(final ConfigurableApplicationContext started, final Duration timeTaken) {
            if (!state.succeed(started)) {
                closeFailed();
                state.requireAccepted();
            }
        }

        @Override
        public void failed(final ConfigurableApplicationContext failedContext, final Throwable thrown) {
            // Spring Boot only logs a failure to close the context, but the caller must know about it.
            if (failedContext != null) {
                if (context == null) {
                    context = RestartedContext.track(failedContext, state);
                }
                closeFailed();
            }
            state.fail(thrown);
        }

        private void closeFailed() {
            final Throwable closeFailure = context.close();
            synchronized (this) {
                cleanupFailure = FatalErrors.combine(cleanupFailure, closeFailure);
            }
        }

        /** Keeps the failure that Spring Boot reported. Only another fatal error is worth adding to it. */
        private void recordFailure(final Throwable thrown) {
            if (state.fail(thrown)) {
                return;
            }
            final Error fatal = FatalErrors.find(thrown);
            final Throwable known = state.failure();
            if (fatal != null && (known == null || fatal != FatalErrors.find(known))) {
                synchronized (this) {
                    cleanupFailure = FatalErrors.combine(cleanupFailure, fatal);
                }
            }
        }

        private void finishAfterReady(final Throwable thrown) {
            FatalErrors.rethrow(FatalErrors.unwrap(thrown));
            if (!(thrown instanceof InterruptedException) && !(thrown.getCause() instanceof InterruptedException)) {
                System.err.println("[triumph] " + mainClassName + ".main failed after the application was ready: "
                    + thrown);
            }
        }
    }

    /** Waits for a latch at most for the given time and returns whether the caller was interrupted meanwhile. */
    private static boolean awaitUninterruptibly(final CountDownLatch latch, final Duration limit) {
        final long deadline = System.nanoTime() + limit.toNanos();
        boolean interrupted = false;
        while (true) {
            try {
                latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                return interrupted;
            } catch (final InterruptedException interruption) {
                interrupted = true;
            }
        }
    }
}
