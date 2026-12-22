package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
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
 * <p>When explicitly enabled, a {@code cachedDefinitionSnapshotHit} result means a matching cached definition
 * snapshot was found using {@link ComponentSetHasher}. It is observational: the hit does not alter how the
 * replacement context is created or refreshed, and it is not used to bypass component scanning.</p>
 *
 * <p>Using it to skip scanning is deliberately not attempted. {@link ComponentSetHasher} keys on
 * each class's binary name, access flags, declared superclass and ordered interface names,
 * type-level annotations including bytecode-present attribute values, annotated methods (access,
 * name, descriptor, and their annotations including attribute values), annotation-default values,
 * and {@code META-INF/spring} discovery resources plus explicitly supplied dependency files, so a {@code @Bean} method added to a
 * {@code @Configuration} class, a change to a {@code @Bean}/{@code @Component} name attribute, a
 * changed declared supertype name, a class access-flag change, an annotation-default change, or a
 * discovery-resource or dependency change changes the digest. Property sources, active profiles,
 * and evaluated condition outcomes remain outside the key.
 * {@link BeanDefinitionSnapshot} records bean names rather than reusable definitions.
 * A bypass gated on this key could therefore still publish a context that does not match what
 * a fresh scan would produce. Any future attempt needs an explicit input-invalidation contract
 * and a measured scan cost first.</p>
 */
public final class ContextRebuilder {
    private final BeanDefinitionCache definitionCache;
    private final boolean measureSnapshotCache;

    /** Creates a fast rebuilder with observational hashing disabled. */
    public ContextRebuilder() {
        this(new BeanDefinitionCache());
    }

    /**
     * Creates a rebuilder using the supplied cache.
     *
     * @param definitionCache cache of definition metadata
     */
    public ContextRebuilder(final BeanDefinitionCache definitionCache) {
        this(definitionCache, false);
    }

    /** Enables observational hashing explicitly; fast rebuilds skip hashing by default. */
    public ContextRebuilder(final BeanDefinitionCache definitionCache, final boolean measureSnapshotCache) {
        this.definitionCache = Objects.requireNonNull(definitionCache, "definitionCache");
        this.measureSnapshotCache = measureSnapshotCache;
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
                ? RebuildResult.failure(recovery.duration(), replacement.result().cachedDefinitionSnapshotHit(),
                        replacement.result().failureReason() + "; rollback context recovered",
                        replacement.result().cachedDefinitionSnapshotMeasured())
                : recovery;
    }

    /** Attempts replacement without recovering the old context. Only a fatal JVM error escapes. */
    public ReplacementAttempt replace(final RebuildRequest request) {
        final long startedAt = System.nanoTime();
        boolean cachedDefinitionSnapshotHit = false;
        boolean startingApplication = false;
        Throwable startCleanupFailure = null;
        final AtomicBoolean closingCurrent = new AtomicBoolean();
        ConfigurableApplicationContext candidate = null;
        try {
            if (request == null) {
                return ReplacementAttempt.completed(RebuildResult.failure(
                    elapsedSince(startedAt), false, "Rebuild request must not be null", false));
            }
            String componentSetHash = null;
            if (measureSnapshotCache) {
                componentSetHash = ComponentSetHasher.hash(
                        request.outputDirectories(), request.resourceDirectories(), request.dependencyInputs());
                cachedDefinitionSnapshotHit = definitionCache.get(componentSetHash).isPresent();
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
            if (measureSnapshotCache) {
                definitionCache.put(new BeanDefinitionSnapshot(
                        componentSetHash, List.of(candidate.getBeanDefinitionNames()), Instant.now()));
            }
            request.contextPublisher().accept(candidate);
            return ReplacementAttempt.completed(RebuildResult.success(
                    elapsedSince(startedAt), candidate.getBeanDefinitionCount(),
                    cachedDefinitionSnapshotHit, measureSnapshotCache));
        } catch (final Throwable failure) {
            final Throwable cleanupFailure = closeUnusedReloadClassLoader(
                    candidate, closeQuietly(candidate, startCleanupFailure));
            final Throwable primary = FatalErrors.unwrap(failure);
            // Endless recursion in a new bean is a mistake in the edit, not a failing JVM.
            if (!startingApplication || cleanupFailure != null || !FatalErrors.isOnlyStackOverflow(failure)) {
                FatalErrors.rethrow(FatalErrors.combine(primary, cleanupFailure));
            }
            final RebuildResult result = RebuildResult.failure(
                elapsedSince(startedAt), cachedDefinitionSnapshotHit,
                describe(failure), measureSnapshotCache);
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
     * @param outputDirectories application output directories inspected for the metadata cache key
     * @param resourceDirectories application resource output directories inspected in precedence order
     * @param dependencyInputs dependency files inspected in runtime classpath order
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

        /** Creates a request with rollback support and class-only hashing for source compatibility. */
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
