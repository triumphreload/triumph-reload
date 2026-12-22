package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.DefaultPropertiesPropertySource;
import org.springframework.boot.env.ConfigTreePropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import com.triumphinteractive.reload.browser.BrowserEndpoint;
import com.triumphinteractive.reload.core.ReloadDecision;
import com.triumphinteractive.reload.agent.EnhancedRuntimeRequirement;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.ReloadEngine;

/**
 * Attaches the Triumph reload engine to a live Spring context using launcher system properties.
 *
 * <p>This is the plugin-owned Spring path: {@code triumphReloadRun} defers engine start when
 * {@code triumph.reload.attach=auto}, then a {@code SpringApplicationRunListener} calls
 * this class after Spring Boot reports ready.</p>
 *
 * <p>A context rebuild then starts the application again through its own {@code main} method and
 * {@code SpringApplication}. A context that was attached directly, without a {@code SpringApplication},
 * is replaced by a plain context of the same kind that registers the application class.</p>
 */
public final class SpringReloadAttacher {
    private static final String ATTACH = "triumph.reload.attach";
    private static final String SOURCE_ROOTS = "triumph.reload.source-roots";
    private static final String OUTPUT_DIRECTORY = "triumph.reload.output-directory";
    private static final String RESOURCE_OUTPUT_DIRECTORY = "triumph.reload.resource-output-directory";
    private static final String APPLICATION_MAIN_CLASS = "triumph.reload.application-main-class";
    private static final String POLL_INTERVAL_MILLIS = "triumph.reload.poll-interval-ms";
    private static final String QUIET_PERIOD_MILLIS = "triumph.reload.quiet-period-ms";
    private static final String MEASURE_SNAPSHOT_CACHE = "triumph.reload.measure-snapshot-cache";
    /** Defers application beans during a rebuild. Off by default, because it hides broken beans until first use. */
    static final String LAZY_INITIALIZATION = "triumph.reload.spring.lazyInitialization";
    private static final String SERVLET_CONTEXT =
        "org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext";
    private static final String REACTIVE_CONTEXT =
        "org.springframework.boot.web.server.reactive.context.AnnotationConfigReactiveWebServerApplicationContext";
    private static final AtomicBoolean ATTACHED = new AtomicBoolean();

    private SpringReloadAttacher() {
    }

    /** Whether the Gradle launcher asked framework bootstrap to attach adapters. */
    public static boolean autoAttachEnabled() {
        return "auto".equalsIgnoreCase(System.getProperty(ATTACH, "launcher"));
    }

    /**
     * Starts a Spring-aware reload engine when auto-attach is configured.
     *
     * @param initialContext the started Spring application context
     * @return the started engine, or empty when auto-attach is off or already attached
     */
    public static Optional<ReloadEngine> attachIfConfigured(final ConfigurableApplicationContext initialContext) {
        return attachIfConfigured(initialContext, EnhancedRuntimeRequirement::requireForActiveReload);
    }

    static Optional<ReloadEngine> attachIfConfigured(
        final ConfigurableApplicationContext initialContext,
        final Runnable runtimeRequirement
    ) {
        return attachIfConfigured(initialContext, null, runtimeRequirement);
    }

    /**
     * Attaches to an application, and does nothing for the replacement that a rebuild starts later.
     *
     * @param arguments arguments given to {@code SpringApplication.run}, or null when the context was not
     *     started by a {@code SpringApplication}
     */
    static Optional<ReloadEngine> attachIfConfigured(
        final ConfigurableApplicationContext initialContext,
        final String[] arguments,
        final Runnable runtimeRequirement
    ) {
        if (!autoAttachEnabled() || initialContext == null || ATTACHED.get()) {
            return Optional.empty();
        }
        runtimeRequirement.run();
        if (!ATTACHED.compareAndSet(false, true)) {
            return Optional.empty();
        }
        try {
            return Optional.of(attach(initialContext, arguments));
        } catch (final RuntimeException failure) {
            ATTACHED.set(false);
            System.err.println("[triumph] Spring auto-attach failed: " + failure.getMessage());
            return Optional.empty();
        }
    }

    static String packagePrefix(final String mainClassName) {
        if (mainClassName == null || mainClassName.isBlank()) {
            return "";
        }
        final int lastDot = mainClassName.lastIndexOf('.');
        if (lastDot < 0) {
            return "";
        }
        return mainClassName.substring(0, lastDot + 1);
    }

    static void resetForTests() {
        ATTACHED.set(false);
        RestartState.resetForTests();
    }

    private static ReloadEngine attach(
        final ConfigurableApplicationContext initialContext,
        final String[] arguments
    ) {
        final List<Path> sourceRoots = sourceRoots();
        final Path outputDirectory = Path.of(requiredProperty(OUTPUT_DIRECTORY)).toAbsolutePath().normalize();
        final Path resourceOutputDirectory = Path.of(System.getProperty(
            RESOURCE_OUTPUT_DIRECTORY, outputDirectory.getParent().getParent().getParent()
                .resolve("resources").resolve("main").toString())).toAbsolutePath().normalize();
        final List<Path> resourceRoots = sourceRoots.stream()
            .filter(root -> root.getFileName() != null && "resources".equals(root.getFileName().toString()))
            .toList();
        final AtomicReference<ConfigurableApplicationContext> context = new AtomicReference<>(initialContext);
        final AtomicReference<ReloadClassLoader> reloadClassLoader = new AtomicReference<>();
        final ClassLoader baseClassLoader = initialContext.getClassLoader();
        final ProfileInputs profileInputs = arguments == null
            ? captureProfileInputs(initialContext.getEnvironment(), baseClassLoader) : null;
        final RestartLifecycle lifecycle = new RestartLifecycle();
        final boolean lazyInitialization = Boolean.getBoolean(LAZY_INITIALIZATION);
        final String applicationClassName = requiredProperty(APPLICATION_MAIN_CLASS);
        final Set<String> packagePrefixes = packagePrefixes(applicationClassName);
        final boolean measureSnapshotCache = Boolean.getBoolean(MEASURE_SNAPSHOT_CACHE);
        final SpringContextRebuildHandler springHandler = new SpringContextRebuildHandler(
            new ContextRebuilder(new BeanDefinitionCache(), measureSnapshotCache),
            changedSources -> {
                final ConfigurableApplicationContext previousContext = context.get();
                // The first context has no class loader of its own and would answer with the caller's.
                final ClassLoader previousClassLoader = reloadClassLoader.get() == null
                    ? baseClassLoader : reloadClassLoader.get();
                final Supplier<ConfigurableApplicationContext> replacementFactory;
                final Supplier<ConfigurableApplicationContext> recoveryFactory;
                if (arguments == null) {
                    final Class<?> previousApplicationClass = applicationClass(
                        applicationClassName, previousContext.getClassLoader());
                    replacementFactory = () -> replacementContext(
                        previousContext, outputDirectory, resourceOutputDirectory,
                        baseClassLoader, applicationClassName, packagePrefixes, profileInputs);
                    recoveryFactory = () -> recoveryContext(previousContext, previousApplicationClass);
                } else {
                    replacementFactory = new SpringApplicationRestart(applicationClassName, arguments,
                        () -> newReloadClassLoader(
                            outputDirectory, resourceOutputDirectory, baseClassLoader, packagePrefixes), lifecycle);
                    recoveryFactory = new SpringApplicationRestart(
                        applicationClassName, arguments, () -> previousClassLoader, lifecycle);
                }
                return new ContextRebuilder.RebuildRequest(
                    previousContext,
                    replacementFactory,
                    recoveryFactory,
                    List.of(outputDirectory),
                    List.of(resourceOutputDirectory),
                    measureSnapshotCache ? ComponentSetHasher.runtimeClasspathDependencies() : List.of(),
                    lazyInitialization,
                    replacement -> {
                        if (replacement.getClassLoader() instanceof ReloadClassLoader nextLoader) {
                            final ReloadClassLoader previousLoader = reloadClassLoader.getAndSet(nextLoader);
                            if (previousLoader != null && previousLoader != nextLoader) {
                                closeQuietly(previousLoader);
                            }
                        }
                        context.set(replacement);
                    },
                    previousClassLoader
                );
            },
            () -> lifecycle.shutdown("the reload engine was closed", false));
        final List<Path> evictionRoots = resourceRoots.isEmpty() ? sourceRoots : resourceRoots;
        final SpringResourceEvictionHandler springResourceHandler = new SpringResourceEvictionHandler(
            context::get, evictionRoots, resourceOutputDirectory);
        final ReloadEngine engine = new ReloadEngine(
            EngineConfig.of(
                    sourceRoots, outputDirectory, pollInterval(), quietPeriod(), () -> context.get().getClassLoader())
                .withEnhancedRedefinitionPolicy(com.triumphinteractive.reload.engine.JacksonEnhancedRedefinitionPolicy.guard(
                    context.get().getClassLoader(), context::get, EnhancedRedefinitionPolicy.anyOf(
                    new SpringPlainSingletonEnhancedRedefinitionPolicy(context::get),
                    new SpringPlainRestControllerEnhancedRedefinitionPolicy(context::get)))),
            BrowserEndpoint.listener(new ConsoleReloadListener()),
            springHandler,
            springResourceHandler,
            SpringMvcRefreshHandler.optional(context::get),
            new SpringTransactionalResourcePublisher(evictionRoots, resourceOutputDirectory));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // The application that is starting may have asked for this exit. It never continues, so the reload that
            // waits for it must end before the engine can close.
            lifecycle.shutdown("the JVM is exiting", true);
            engine.close();
            final ConfigurableApplicationContext activeContext = context.get();
            if (activeContext != null && activeContext.isActive()) {
                activeContext.close();
            }
            closeQuietly(reloadClassLoader.get());
        }, "triumph-spring-attach-shutdown"));
        engine.start();
        System.out.println("[triumph] attached Spring reload engine");
        System.out.println("[triumph] watching source roots with the Gradle development launcher");
        return engine;
    }

    private static Set<String> packagePrefixes(final String mainClassName) {
        final String prefix = packagePrefix(mainClassName);
        return prefix.isEmpty() ? Set.of() : Set.of(prefix);
    }

    /** Returns every configured root. The watcher picks up a root that does not exist yet once it is created. */
    private static List<Path> sourceRoots() {
        final List<Path> roots = Arrays.stream(requiredProperty(SOURCE_ROOTS).split(";"))
            .map(Path::of)
            .map(Path::toAbsolutePath)
            .map(Path::normalize)
            .toList();
        if (roots.stream().noneMatch(Files::isDirectory)) {
            throw new IllegalStateException("Triumph Reload source roots are missing or not directories");
        }
        return roots;
    }

    private static Duration pollInterval() {
        return Duration.ofMillis(Long.parseLong(System.getProperty(POLL_INTERVAL_MILLIS, "300")));
    }

    private static Duration quietPeriod() {
        return Duration.ofMillis(Long.parseLong(System.getProperty(QUIET_PERIOD_MILLIS, "75")));
    }

    static ConfigurableApplicationContext replacementContext(
        final ConfigurableApplicationContext currentContext,
        final Path outputDirectory,
        final Path resourceOutputDirectory,
        final ClassLoader baseClassLoader,
        final String applicationClassName,
        final Set<String> packagePrefixes,
        final ProfileInputs profileInputs
    ) {
        final ReloadClassLoader loader = newReloadClassLoader(
            outputDirectory, resourceOutputDirectory, baseClassLoader, packagePrefixes);
        final ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            final Class<?> applicationClass = Class.forName(applicationClassName, true, loader);
            final ConfigurableApplicationContext replacement = newReplacementContext(currentContext, loader);
            replacement.setClassLoader(loader);
            replacement.setEnvironment(reloadedEnvironment(currentContext.getEnvironment(), loader, profileInputs));
            registerApplicationClass(replacement, applicationClass);
            BrowserEndpoint.registerInitializer(replacement);
            return replacement;
        } catch (final ClassNotFoundException exception) {
            closeQuietly(loader);
            throw new IllegalStateException("Cannot load the rebuilt Spring application", exception);
        } catch (final RuntimeException | Error failure) {
            closeQuietly(loader);
            throw failure;
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    static ConfigurableApplicationContext recoveryContext(
        final ConfigurableApplicationContext previousContext,
        final Class<?> applicationClass
    ) {
        final ClassLoader loader = previousContext.getClassLoader();
        final ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            final ConfigurableApplicationContext recovery = newReplacementContext(previousContext, loader);
            recovery.setClassLoader(loader);
            recovery.setEnvironment(previousContext.getEnvironment());
            registerApplicationClass(recovery, applicationClass);
            BrowserEndpoint.registerInitializer(recovery);
            return recovery;
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    record ProfileInputs(List<String> active, List<String> defaults) { }

    static ProfileInputs captureProfileInputs(final ConfigurableEnvironment previous, final ClassLoader loader) {
        final StandardEnvironment derived = freshEnvironment(previous);
        ConfigDataEnvironmentPostProcessor.applyTo(derived, new DefaultResourceLoader(loader), null);
        // A name present in both programmatic inputs and ConfigData is indistinguishable
        // after startup, and is treated as file-derived. Reduce the remaining names to
        // roots so a programmatically activated group's old members are not pinned.
        final List<String> remaining = new ArrayList<>(Arrays.asList(previous.getActiveProfiles()));
        remaining.removeAll(Arrays.asList(derived.getActiveProfiles()));
        final List<String> active = new ArrayList<>();
        while (!remaining.isEmpty()) {
            active.add(remaining.getFirst());
            final StandardEnvironment expanded = freshEnvironment(previous);
            ConfigDataEnvironmentPostProcessor.applyTo(expanded, new DefaultResourceLoader(loader), null, active);
            remaining.removeAll(Arrays.asList(expanded.getActiveProfiles()));
        }
        final List<String> remainingDefaults = new ArrayList<>(Arrays.asList(previous.getDefaultProfiles()));
        remainingDefaults.removeAll(Arrays.asList(derived.getDefaultProfiles()));
        final List<String> defaults = new ArrayList<>();
        while (!remainingDefaults.isEmpty()) {
            defaults.add(remainingDefaults.getFirst());
            final StandardEnvironment expanded = freshEnvironment(previous);
            expanded.setDefaultProfiles(defaults.toArray(String[]::new));
            ConfigDataEnvironmentPostProcessor.applyTo(expanded, new DefaultResourceLoader(loader), null);
            remainingDefaults.removeAll(Arrays.asList(expanded.getDefaultProfiles()));
        }
        return new ProfileInputs(List.copyOf(active), List.copyOf(defaults));
    }

    private static ConfigurableEnvironment reloadedEnvironment(
        final ConfigurableEnvironment previous, final ClassLoader loader, final ProfileInputs profileInputs
    ) {
        final StandardEnvironment environment = freshEnvironment(previous);
        if (!profileInputs.defaults().isEmpty()) {
            environment.setDefaultProfiles(profileInputs.defaults().toArray(String[]::new));
        }
        ConfigDataEnvironmentPostProcessor.applyTo(environment, new DefaultResourceLoader(loader), null,
            profileInputs.active());
        appendLowerPrioritySources(previous, environment.getPropertySources());
        DefaultPropertiesPropertySource.moveToEnd(environment);
        return environment;
    }

    static StandardEnvironment freshEnvironment(final ConfigurableEnvironment previous) {
        final StandardEnvironment environment = new StandardEnvironment();
        if (previous.getConversionService() != null) {
            environment.setConversionService(previous.getConversionService());
        }
        final MutablePropertySources sources = environment.getPropertySources();
        for (final String name : List.of(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.remove(name);
        }
        boolean configDataSeen = false;
        for (final PropertySource<?> source : previous.getPropertySources()) {
            if (isConfigData(source)) {
                configDataSeen = true;
            } else if (DefaultPropertiesPropertySource.hasMatchingName(source)) {
                // Boot needs defaultProperties while resolving ConfigData locations, even
                // when it sat below ConfigData in the previous environment.
                sources.addLast(source);
            } else if (!configDataSeen && !"configurationProperties".equals(source.getName())) {
                sources.addLast(source);
            }
        }
        return environment;
    }

    private static void appendLowerPrioritySources(final ConfigurableEnvironment previous,
                                                    final MutablePropertySources sources) {
        boolean configDataSeen = false;
        for (final PropertySource<?> source : previous.getPropertySources()) {
            if (isConfigData(source)) {
                configDataSeen = true;
            } else if (configDataSeen && !"configurationProperties".equals(source.getName())
                && !DefaultPropertiesPropertySource.hasMatchingName(source)) {
                sources.addLast(source);
            }
        }
    }

    private static boolean isConfigData(final PropertySource<?> source) {
        return source instanceof ConfigTreePropertySource
            || source.getName().startsWith("Config resource '")
            || source.getName().startsWith("Config tree '");
    }

    private static ReloadClassLoader newReloadClassLoader(
        final Path outputDirectory,
        final Path resourceOutputDirectory,
        final ClassLoader baseClassLoader,
        final Set<String> packagePrefixes
    ) {
        return new ReloadClassLoader(
            List.of(toUrl(outputDirectory), toUrl(resourceOutputDirectory)), baseClassLoader, packagePrefixes);
    }

    private static ConfigurableApplicationContext newReplacementContext(
        final ConfigurableApplicationContext current,
        final ClassLoader loader
    ) {
        return switch (webApplicationType(current)) {
            case SERVLET -> newWebContext(SERVLET_CONTEXT, loader);
            case REACTIVE -> newWebContext(REACTIVE_CONTEXT, loader);
            case NONE -> new AnnotationConfigApplicationContext();
        };
    }

    /**
     * Returns which kind of web server a context runs. Only names are compared, because a reactive
     * application does not need the servlet API and the other way around.
     */
    static WebApplicationType webApplicationType(final ConfigurableApplicationContext context) {
        for (Class<?> type = context.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().endsWith(".ServletWebServerApplicationContext")) {
                return WebApplicationType.SERVLET;
            }
            if (type.getName().endsWith(".ReactiveWebServerApplicationContext")) {
                return WebApplicationType.REACTIVE;
            }
        }
        for (Class<?> type = context.getClass(); type != null; type = type.getSuperclass()) {
            for (final Class<?> implemented : type.getInterfaces()) {
                if (implemented.getName().endsWith("WebServerApplicationContext")) {
                    throw new IllegalStateException("Cannot rebuild the web server context "
                        + context.getClass().getName() + " in place; start it through SpringApplication or "
                        + "restart the JVM to apply this change");
                }
            }
        }
        return WebApplicationType.NONE;
    }

    private static ConfigurableApplicationContext newWebContext(final String typeName, final ClassLoader loader) {
        try {
            final Class<?> type = Class.forName(typeName, true, loader);
            return (ConfigurableApplicationContext) type.getDeclaredConstructor().newInstance();
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot create the web replacement context " + typeName
                + "; restart the JVM to apply this change", exception);
        }
    }

    private static void registerApplicationClass(
        final ConfigurableApplicationContext context,
        final Class<?> applicationClass
    ) {
        if (context instanceof AnnotationConfigApplicationContext annotationContext) {
            annotationContext.register(applicationClass);
            return;
        }
        try {
            context.getClass().getMethod("register", Class[].class).invoke(context, (Object) new Class<?>[] {applicationClass});
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot register the Spring application class on the replacement context",
                exception);
        }
    }

    private static Class<?> applicationClass(final String className, final ClassLoader loader) {
        try {
            return Class.forName(className, false, loader);
        } catch (final ClassNotFoundException exception) {
            throw new IllegalStateException("Cannot load the previous Spring application class", exception);
        }
    }

    private static URL toUrl(final Path outputDirectory) {
        try {
            return outputDirectory.toUri().toURL();
        } catch (final MalformedURLException exception) {
            throw new IllegalArgumentException("Invalid application output directory", exception);
        }
    }

    private static void closeQuietly(final ReloadClassLoader loader) {
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (final IOException exception) {
            System.err.println("Cannot close old reload class loader: " + exception.getMessage());
        }
    }

    private static String requiredProperty(final String propertyName) {
        final String value = System.getProperty(propertyName);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required Triumph Reload property: " + propertyName);
        }
        return value;
    }

    private static final class ConsoleReloadListener implements ReloadListener {
        private final AtomicLong startedAt = new AtomicLong();

        @Override
        public void onReloadCompleted(
            final ReloadTier tier,
            final boolean applied,
            final String detail,
            final Duration duration
        ) {
            System.out.printf(
                "[triumph] tier=%s applied=%s in %dms - %s%n",
                tier, applied, duration.toMillis(), detail);
        }

        @Override
        public void onReloadStarted(final ReloadTier tier) {
            startedAt.set(System.nanoTime());
        }

        @Override
        public void onReloadDecided(final ReloadDecision decision) {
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
            final long start = startedAt.get();
            final Duration duration = start == 0L ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - start);
            final String detail = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            System.out.printf("[triumph] tier=%s applied=false in %dms - %s%n", tier, duration.toMillis(), detail);
        }
    }
}

