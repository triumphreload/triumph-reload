package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Consumer;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import com.triumphinteractive.reload.browser.BrowserEndpoint;
import com.triumphinteractive.reload.core.FatalErrors;

/**
 * Replaces a Spring application context rather than attempting an unsupported second refresh.
 *
 * <p>This rebuilder deliberately closes the old context, creates a new one through the supplied
 * factory, and refreshes that replacement exactly once. An attached Spring Boot application is started
 * again through its own {@code SpringApplication} instead, so nothing that Spring Boot does at startup
 * is missing after a rebuild.</p>
 *
 * <p>Every rebuild scans components again. {@link RebuildResult} still has the components that described a
 * bean-definition snapshot cache, but no rebuild measures one.</p>
 */
public final class ContextRebuilder {
    /** Creates a rebuilder. */
    public ContextRebuilder() {
    }

    /**
     * Closes the old context and refreshes a newly supplied context exactly once.
     *
     * @param request fresh-context factory and rebuild options
     * @return a success or failure result; only an error that means the JVM is failing escapes
     */
    public RebuildResult rebuild(final RebuildRequest request) {
        final ReplacementAttempt replacement = replace(request);
        if (!replacement.recoveryRequired()) {
            return replacement.result();
        }
        final RebuildResult recovery;
        try {
            recovery = recover(request, replacement.result().failureReason());
        } catch (final Error failure) {
            FatalErrors.rethrowAfterFailedRecovery(replacement.recoverableOverflow(), failure);
            throw failure;
        }
        if (!recovery.success()) {
            FatalErrors.rethrowAfterFailedRecovery(
                    replacement.recoverableOverflow(), new IllegalStateException(recovery.failureReason()));
        }
        return recovery.success()
                ? RebuildResult.failure(recovery.duration(), false,
                        replacement.result().failureReason() + "; rollback context recovered", false)
                : recovery;
    }

    /** Attempts replacement without recovering the old context. Only a fatal JVM error escapes. */
    public ReplacementAttempt replace(final RebuildRequest request) {
        final long startedAt = System.nanoTime();
        boolean startingApplication = false;
        Throwable startCleanupFailure = null;
        final AtomicBoolean closingCurrent = new AtomicBoolean();
        ConfigurableApplicationContext candidate = null;
        try {
            if (request == null) {
                return ReplacementAttempt.completed(RebuildResult.failure(
                    elapsedSince(startedAt), false, "Rebuild request must not be null", false));
            }
            // A context without a class loader of its own answers with the one of the thread that asks. That must
            // not be a thread of the replacement.
            final ClassLoader currentClassLoader = request.currentClassLoader() == null
                    ? request.currentContext().getClassLoader() : request.currentClassLoader();
            if (request.contextFactory() instanceof SpringApplicationRestart restart) {
                final SpringApplicationRestart.Attempt attempt = restart.start(prepared -> {
                    addLazyInitialization(request, prepared);
                    closingCurrent.set(true);
                    closeWithContextClassLoader(request.currentContext(), currentClassLoader);
                    closingCurrent.set(false);
                });
                candidate = attempt.context();
                if (attempt.failure() != null) {
                    startCleanupFailure = attempt.cleanupFailure();
                    startingApplication = !closingCurrent.get();
                    throw attempt.failure();
                }
            } else {
                startingApplication = true;
                candidate = Objects.requireNonNull(
                        request.contextFactory().get(), "contextFactory returned null");
                startingApplication = false;
                addLazyInitialization(request, candidate);
                closeWithContextClassLoader(request.currentContext(), currentClassLoader);
                startingApplication = true;
                refreshWithContextClassLoader(candidate);
                startingApplication = false;
            }
            request.contextPublisher().accept(candidate);
            return ReplacementAttempt.completed(RebuildResult.success(
                    elapsedSince(startedAt), candidate.getBeanDefinitionCount(), false, false));
        } catch (final Throwable failure) {
            final Throwable cleanupFailure = closeUnusedReloadClassLoader(
                    candidate, closeQuietly(candidate, startCleanupFailure));
            final Throwable primary = FatalErrors.unwrap(failure);
            // Endless recursion in a new bean is a mistake in the edit, not a failing JVM.
            if (!startingApplication || cleanupFailure != null || !FatalErrors.isOnlyStackOverflow(failure)) {
                FatalErrors.rethrow(FatalErrors.combine(primary, cleanupFailure));
            }
            final RebuildResult result = unmeasuredFailure(startedAt, describe(failure));
            // A context stays active until it is closed completely, but it is of no use from the first step on.
            return !request.currentContext().isActive()
                    || failure instanceof RestartCancelledException && closingCurrent.get()
                    ? ReplacementAttempt.recoveryRequired(
                            result, primary instanceof StackOverflowError overflow ? overflow : null)
                    : ReplacementAttempt.completed(result);
        }
    }

    /** Recovers the previous context after the caller has restored old class output. */
    public RebuildResult recover(final RebuildRequest request, final String replacementFailure) {
        final long startedAt = System.nanoTime();
        if (request.recoveryContextFactory() == null) {
            return unmeasuredFailure(startedAt,
                    replacementFailure + "; rollback recovery unavailable; JVM restart required");
        }
        ConfigurableApplicationContext recovery = null;
        try {
            if (request.recoveryContextFactory() instanceof SpringApplicationRestart restart) {
                final SpringApplicationRestart.Attempt attempt = restart.start(
                        prepared -> addLazyInitialization(request, prepared));
                recovery = attempt.context();
                if (attempt.failure() != null) {
                    throw FatalErrors.combine(FatalErrors.unwrap(attempt.failure()), attempt.cleanupFailure());
                }
            } else {
                recovery = Objects.requireNonNull(
                        request.recoveryContextFactory().get(), "recoveryContextFactory returned null");
                addLazyInitialization(request, recovery);
                refreshWithContextClassLoader(recovery);
            }
            request.contextPublisher().accept(recovery);
            return RebuildResult.success(
                    elapsedSince(startedAt), recovery.getBeanDefinitionCount(), false, false);
        } catch (final Throwable recoveryFailure) {
            FatalErrors.rethrow(closeQuietly(recovery, FatalErrors.unwrap(recoveryFailure)));
            return unmeasuredFailure(startedAt,
                    replacementFailure + "; rollback failed: " + describe(recoveryFailure)
                            + "; JVM restart required");
        }
    }

    /**
     * Typed result indicating whether output rollback must precede context recovery.
     *
     * @param result result of the replacement
     * @param recoveryRequired whether the previous context must be recovered
     * @param recoverableOverflow stack overflow of the application that required the recovery, or null. The
     *     caller must throw it when the output rollback or the recovery fails.
     */
    public record ReplacementAttempt(
            RebuildResult result, boolean recoveryRequired, StackOverflowError recoverableOverflow) {
        public ReplacementAttempt {
            Objects.requireNonNull(result, "result");
            if (recoverableOverflow != null && !recoveryRequired) {
                throw new IllegalArgumentException("Only an attempt that requires recovery can keep a stack overflow");
            }
        }

        /** Creates an attempt that keeps no stack overflow. */
        public ReplacementAttempt(final RebuildResult result, final boolean recoveryRequired) {
            this(result, recoveryRequired, null);
        }

        public static ReplacementAttempt completed(final RebuildResult result) {
            return new ReplacementAttempt(result, false);
        }

        public static ReplacementAttempt recoveryRequired(final RebuildResult result) {
            return new ReplacementAttempt(result, true);
        }

        /** Creates an attempt that keeps the stack overflow which required the recovery, or null. */
        public static ReplacementAttempt recoveryRequired(
                final RebuildResult result, final StackOverflowError recoverableOverflow) {
            return new ReplacementAttempt(result, true, recoverableOverflow);
        }
    }

    /** Closes a failed context and returns the primary failure. Only a fatal close replaces an ordinary one. */
    private static Throwable closeQuietly(final ConfigurableApplicationContext context, final Throwable failure) {
        if (context == null) {
            return failure;
        }
        try {
            context.close();
            return failure;
        } catch (final Throwable closeFailure) {
            return FatalErrors.combine(failure, FatalErrors.unwrap(closeFailure));
        }
    }

    private static Throwable closeUnusedReloadClassLoader(
        final ConfigurableApplicationContext candidate,
        final Throwable failure
    ) {
        if (candidate == null || !(candidate.getClassLoader() instanceof ReloadClassLoader loader)) {
            return failure;
        }
        try {
            loader.close();
            return failure;
        } catch (final IOException | RuntimeException | Error closeFailure) {
            return FatalErrors.combine(failure, closeFailure);
        }
    }

    private static void addLazyInitialization(
            final RebuildRequest request, final ConfigurableApplicationContext context) {
        if (request.lazyInitialization()) {
            context.addBeanFactoryPostProcessor(new LazyInitializationPostProcessor());
        }
    }

    private static void closeWithContextClassLoader(
            final ConfigurableApplicationContext context, final ClassLoader classLoader) {
        final Thread thread = Thread.currentThread();
        final ClassLoader previousClassLoader = thread.getContextClassLoader();
        thread.setContextClassLoader(classLoader);
        try {
            context.close();
            // The context announces its end to them too, but an application can handle its events asynchronously.
            RestartState.closeOthersOf(context);
        } finally {
            thread.setContextClassLoader(previousClassLoader);
        }
    }

    private static void refreshWithContextClassLoader(final ConfigurableApplicationContext context) {
        final Thread thread = Thread.currentThread();
        final ClassLoader previousClassLoader = thread.getContextClassLoader();
        thread.setContextClassLoader(context.getClassLoader());
        try {
            BrowserEndpoint.registerInitializer(context);
            context.refresh();
        } finally {
            thread.setContextClassLoader(previousClassLoader);
        }
    }

    private static RebuildResult unmeasuredFailure(final long startedAt, final String reason) {
        return RebuildResult.failure(elapsedSince(startedAt), false, reason, false);
    }

    /** Wall-clock {@link Instant} can stay unchanged across a rebuild on Windows; monotonic time cannot. */
    private static Duration elapsedSince(final long startedNanos) {
        final long elapsed = System.nanoTime() - startedNanos;
        return Duration.ofNanos(elapsed < 0L ? 0L : elapsed);
    }

    /** Names the failure and its root cause, because Spring only names the bean that could not be created. */
    private static String describe(final Throwable failure) {
        final Throwable root = NestedExceptionUtils.getMostSpecificCause(failure);
        final String description = describeOne(failure);
        return root == failure || description.contains(describeOne(root))
                ? description : description + "; caused by " + describeOne(root);
    }

    private static String describeOne(final Throwable failure) {
        final String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /**
     * Inputs for one scoped rebuild.
     *
     * @param currentContext currently running context to close
     * @param contextFactory factory for an unrefreshed replacement context
     * @param recoveryContextFactory factory for an unrefreshed rollback context, or {@code null}
     * @param outputDirectories application output directories. Kept for compatibility; a rebuild doesn't read them
     * @param resourceDirectories application resource output directories. Kept for compatibility, like the above
     * @param dependencyInputs dependency files. Kept for compatibility, like the above
     * @param lazyInitialization whether to defer singletons whose definition does not ask for either mode
     * @param contextPublisher publishes the replacement only after refresh succeeds
     * @param currentClassLoader class loader of the classes in the current context, which its beans see as the
     *     thread context class loader while they are destroyed, or {@code null} to ask the context itself
     */
    public record RebuildRequest(
            ConfigurableApplicationContext currentContext,
            Supplier<ConfigurableApplicationContext> contextFactory,
            Supplier<ConfigurableApplicationContext> recoveryContextFactory,
            List<java.nio.file.Path> outputDirectories,
            List<java.nio.file.Path> resourceDirectories,
            List<java.nio.file.Path> dependencyInputs,
            boolean lazyInitialization,
            Consumer<ConfigurableApplicationContext> contextPublisher,
            ClassLoader currentClassLoader) {
        /** Creates a request whose current context knows its class loader. */
        public RebuildRequest(
                final ConfigurableApplicationContext currentContext,
                final Supplier<ConfigurableApplicationContext> contextFactory,
                final Supplier<ConfigurableApplicationContext> recoveryContextFactory,
                final List<java.nio.file.Path> outputDirectories,
                final List<java.nio.file.Path> resourceDirectories,
                final List<java.nio.file.Path> dependencyInputs,
                final boolean lazyInitialization,
                final Consumer<ConfigurableApplicationContext> contextPublisher) {
            this(currentContext, contextFactory, recoveryContextFactory, outputDirectories, resourceDirectories,
                    dependencyInputs, lazyInitialization, contextPublisher, null);
        }

        /** Creates a request for callers that manage the successful replacement separately. */
        public RebuildRequest(
                final ConfigurableApplicationContext currentContext,
                final Supplier<ConfigurableApplicationContext> contextFactory,
                final List<java.nio.file.Path> outputDirectories,
                final boolean lazyInitialization) {
            this(currentContext, contextFactory, null, outputDirectories, List.of(), List.of(),
                    lazyInitialization, ignored -> { });
        }

        /** Creates a request without rollback support for source compatibility. */
        public RebuildRequest(
                final ConfigurableApplicationContext currentContext,
                final Supplier<ConfigurableApplicationContext> contextFactory,
                final List<java.nio.file.Path> outputDirectories,
                final boolean lazyInitialization,
                final Consumer<ConfigurableApplicationContext> contextPublisher) {
            this(currentContext, contextFactory, null, outputDirectories, List.of(), List.of(), lazyInitialization, contextPublisher);
        }

        /** Creates a request with rollback support for source compatibility. */
        public RebuildRequest(
                final ConfigurableApplicationContext currentContext,
                final Supplier<ConfigurableApplicationContext> contextFactory,
                final Supplier<ConfigurableApplicationContext> recoveryContextFactory,
                final List<java.nio.file.Path> outputDirectories,
                final boolean lazyInitialization,
                final Consumer<ConfigurableApplicationContext> contextPublisher) {
            this(currentContext, contextFactory, recoveryContextFactory, outputDirectories, List.of(), List.of(),
                    lazyInitialization, contextPublisher);
        }

        /** Validates that all required rebuild inputs are supplied. */
        public RebuildRequest {
            Objects.requireNonNull(currentContext, "currentContext");
            Objects.requireNonNull(contextFactory, "contextFactory");
            Objects.requireNonNull(contextPublisher, "contextPublisher");
            outputDirectories = List.copyOf(outputDirectories);
            resourceDirectories = List.copyOf(resourceDirectories);
            dependencyInputs = List.copyOf(dependencyInputs);
        }
    }
}
