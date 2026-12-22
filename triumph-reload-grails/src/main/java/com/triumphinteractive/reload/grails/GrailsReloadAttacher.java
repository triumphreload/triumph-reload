package com.triumphinteractive.reload.grails;

import grails.core.GrailsApplication;
import grails.plugins.GrailsPluginManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.core.ReloadDecision;
import com.triumphinteractive.reload.agent.EnhancedRuntimeRequirement;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.ReloadEngine;

/**
 * Attaches the Triumph reload engine to a live Grails context using launcher system properties.
 *
 * <p>This is the plugin-owned Grails path: {@code triumphReloadRun} defers engine start when
 * {@code triumph.reload.attach=auto}, then a {@code SpringApplicationRunListener} calls
 * {@link #attachIfConfigured(ConfigurableApplicationContext, String[])} after Spring Boot
 * reports ready. TagLib enhanced-allow and same-process connector transfer stay out. When a
 * public loopback port is available, the listener binds a holder after the internal web server is
 * ready. This is not connector transfer, not in-flight preservation, and not zero-downtime. If
 * the public port was rewritten to an internal bind, holder or attach failure closes created
 * resources and fails startup rather than leaving an unreachable application.</p>
 */
public final class GrailsReloadAttacher {
    private static final String ATTACH = "triumph.reload.attach";
    private static final String SOURCE_ROOTS = "triumph.reload.source-roots";
    private static final String OUTPUT_DIRECTORY = "triumph.reload.output-directory";
    private static final String RESOURCE_OUTPUT_DIRECTORY = "triumph.reload.resource-output-directory";
    private static final String APPLICATION_MAIN_CLASS = "triumph.reload.application-main-class";
    private static final String POLL_INTERVAL_MILLIS = "triumph.reload.poll-interval-ms";
    private static final String QUIET_PERIOD_MILLIS = "triumph.reload.quiet-period-ms";
    private static final AtomicBoolean ATTACHED = new AtomicBoolean();
    private static final AtomicBoolean REWRITTEN_BIND_RESERVED = new AtomicBoolean();
    private static final Object BOOTSTRAP_LOCK = new Object();

    private GrailsReloadAttacher() {
    }

    /** Whether the Gradle launcher asked framework bootstrap to attach adapters. */
    public static boolean autoAttachEnabled() {
        return "auto".equalsIgnoreCase(System.getProperty(ATTACH, "launcher"));
    }

    /** Whether auto-attach already claimed this JVM. */
    public static boolean isAttached() {
        return ATTACHED.get();
    }

    /**
     * Starts a Grails-aware reload engine when auto-attach is configured.
     *
     * @param initialContext the started Grails application context
     * @param arguments original application arguments used for same-port replacement
     * @return the started engine, or empty when auto-attach is off or already attached
     */
    public static Optional<ReloadEngine> attachIfConfigured(
        final ConfigurableApplicationContext initialContext,
        final String[] arguments
    ) {
        return attachIfConfigured(initialContext, arguments, false, EnhancedRuntimeRequirement::requireForActiveReload);
    }

    static Optional<ReloadEngine> attachIfConfigured(
        final ConfigurableApplicationContext initialContext,
        final String[] arguments,
        final boolean ownsRewrittenBind
    ) {
        return attachIfConfigured(initialContext, arguments, ownsRewrittenBind,
            EnhancedRuntimeRequirement::requireForActiveReload);
    }

    static Optional<ReloadEngine> attachIfConfigured(
        final ConfigurableApplicationContext initialContext,
        final String[] arguments,
        final boolean ownsRewrittenBind,
        final Runnable runtimeRequirement
    ) {
        if (!autoAttachEnabled() || initialContext == null) {
            return Optional.empty();
        }
        runtimeRequirement.run();
        synchronized (BOOTSTRAP_LOCK) {
            if (rewrittenBindReserved() && !ownsRewrittenBind) {
                return Optional.empty();
            }
            if (!ATTACHED.compareAndSet(false, true)) {
                return Optional.empty();
            }
        }
        final String[] attachArguments = arguments == null ? new String[0] : arguments.clone();
        try {
            return Optional.of(attach(initialContext, attachArguments));
        } catch (final RuntimeException failure) {
            synchronized (BOOTSTRAP_LOCK) {
                ATTACHED.set(false);
            }
            if (holderRequired(initialContext, attachArguments)) {
                throw failure;
            }
            System.err.println("[triumph] Grails auto-attach failed: " + failure.getMessage());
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

    static Object bootstrapLock() {
        return BOOTSTRAP_LOCK;
    }

    static void reserveRewrittenBind() {
        REWRITTEN_BIND_RESERVED.set(true);
    }

    static boolean rewrittenBindReserved() {
        return REWRITTEN_BIND_RESERVED.get();
    }

    static void resetForTests() {
        synchronized (BOOTSTRAP_LOCK) {
            ATTACHED.set(false);
            REWRITTEN_BIND_RESERVED.set(false);
            DefaultGrailsRuntime.resetLiveMessageRereadForTests();
        }
    }

    static void markAttachedForTests() {
        synchronized (BOOTSTRAP_LOCK) {
            ATTACHED.set(true);
        }
    }

    static boolean holderRequired(
        final ConfigurableApplicationContext context,
        final String[] arguments
    ) {
        try {
            final Integer port = GrailsLoopbackPortHandoff.requestedPublicPort(context, arguments);
            if (port == null) {
                return false;
            }
            return GrailsLoopbackPortHandoff.localServerPort(context) != port;
        } catch (final RuntimeException ignored) {
            return GrailsLoopbackPortHandoff.initialRewriteCompleted();
        }
    }

    private static ReloadEngine attach(
        final ConfigurableApplicationContext initialContext,
        final String[] arguments
    ) {
        final List<Path> sourceRoots = sourceRoots();
        final Path outputDirectory = Path.of(requiredProperty(OUTPUT_DIRECTORY)).toAbsolutePath().normalize();
        final Path resourceOutputDirectory = Path.of(System.getProperty(
            RESOURCE_OUTPUT_DIRECTORY, defaultResourceOutput(outputDirectory).toString()))
            .toAbsolutePath().normalize();
        final List<Path> outputDirectories = outputDirectories(outputDirectory, resourceOutputDirectory);
        final AtomicReference<ConfigurableApplicationContext> context = new AtomicReference<>(initialContext);
        final String applicationClassName = requiredProperty(APPLICATION_MAIN_CLASS);
        final Set<String> packagePrefixes = packagePrefixes(applicationClassName);
        final DefaultGrailsRuntime runtime = new DefaultGrailsRuntime(
            () -> context.get().getBean(GrailsApplication.class),
            () -> context.get().getBean(GrailsPluginManager.class),
            Set.of(resourceOutputDirectory));
        final ResourceOutputPublisher resourcePublisher = new ResourceOutputPublisher(
            resourceMappings(sourceRoots, resourceOutputDirectory));
        GrailsLoopbackPortHolder portHolder = null;
        GrailsContextRebuilder rebuilder = null;
        ReloadEngine engine = null;
        try {
            portHolder = GrailsLoopbackPortHandoff.bindPublicPort(initialContext, arguments);
            final String[] servingArguments = portHolder == null ? arguments
                : GrailsLoopbackPortHandoff.servingArguments(arguments, initialContext);
            rebuilder = new GrailsContextRebuilder(
                context,
                applicationClassName,
                outputDirectories,
                initialContext.getClassLoader(),
                packagePrefixes,
                servingArguments,
                portHolder);
            final GrailsPluginChangeBridge pluginChanges = new GrailsPluginChangeBridge(
                () -> context.get().getBean(GrailsPluginManager.class),
                () -> context.get().getBean(GrailsApplication.class));
            final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
                new GrailsRefreshSequencer(),
                runtime,
                sources -> resolveArtefacts(sources, sourceRoots, context, true),
                rebuilder,
                pluginChanges);
            final GrailsResourceEvictionHandler resourceEvictionHandler = new GrailsResourceEvictionHandler(
                runtime, resourcePublisher, pluginChanges);
            final GrailsPostRedefinitionHandler postRedefinitionHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                runtime,
                sources -> resolveArtefacts(sources, sourceRoots, context, false),
                pluginChanges);
            final var dataServicePolicy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(context::get);
            final EnhancedRedefinitionPolicy memberPolicies = EnhancedRedefinitionPolicy.anyOf(
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(context::get),
                new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(context::get));
            engine = new ReloadEngine(
                EngineConfig.of(
                        sourceRoots, outputDirectory, pollInterval(), quietPeriod(), rebuilder::activeClassLoader)
                    .withEnhancedRedefinitionPolicy(com.triumphinteractive.reload.engine.JacksonEnhancedRedefinitionPolicy.guard(
                        context.get().getClassLoader(), context::get,
                        request -> dataServicePolicy.allows(request) || memberPolicies.allows(request))),
                com.triumphinteractive.reload.browser.BrowserEndpoint.listener(new ConsoleReloadListener()),
                handler,
                resourceEvictionHandler,
                new GormDataServiceRefreshingHandler(dataServicePolicy, postRedefinitionHandler),
                new GrailsTransactionalResourcePublisher(resourcePublisher));
            engine.start();
            final GrailsOperationResult liveMessages = runtime.enableLiveMessageReread();
            if (!liveMessages.successful()) {
                System.out.println("[triumph] live message re-read was not enabled: "
                    + String.join("; ", liveMessages.failures()));
            }
        } catch (final RuntimeException failure) {
            if (engine != null) {
                engine.close();
            }
            if (rebuilder != null) {
                rebuilder.close();
            }
            closeQuietly(portHolder);
            throw failure;
        }
        final GrailsLoopbackPortHolder boundHolder = portHolder;
        final GrailsContextRebuilder boundRebuilder = rebuilder;
        final ReloadEngine startedEngine = engine;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            startedEngine.close();
            final ConfigurableApplicationContext activeContext = context.get();
            if (activeContext != null && activeContext.isActive()) {
                activeContext.close();
            }
            boundRebuilder.close();
            closeQuietly(boundHolder);
        }, "triumph-grails-attach-shutdown"));
        System.out.println("[triumph] attached Grails reload engine");
        System.out.println("[triumph] watching source roots with the Gradle development launcher");
        return engine;
    }

    private static void closeQuietly(final GrailsLoopbackPortHolder portHolder) {
        if (portHolder == null) {
            return;
        }
        try {
            portHolder.close();
        } catch (final IOException exception) {
            System.getLogger(GrailsReloadAttacher.class.getName()).log(
                System.Logger.Level.WARNING, "Unable to close Grails loopback port holder.", exception);
        }
    }

    private static List<GrailsRefreshSequencer.ChangedArtefact> resolveArtefacts(
        final List<Path> changedSources,
        final List<Path> sourceRoots,
        final AtomicReference<ConfigurableApplicationContext> context,
        final boolean structural
    ) {
        return changedSources.stream().map(source -> {
            final Class<?> loadedClass = loadApplicationClass(
                source, sourceRoots, context.get().getClassLoader());
            return new GrailsRefreshSequencer.ChangedArtefact(
                source,
                ArtefactClassifier.classify(source),
                loadedClass,
                structural,
                structural && loadedClass == null);
        }).toList();
    }

    static Class<?> applicationClassIfLoaded(
        final Path source,
        final List<Path> sourceRoots,
        final ClassLoader classLoader
    ) {
        return loadApplicationClass(source, sourceRoots, classLoader);
    }

    private static Class<?> loadApplicationClass(
        final Path source,
        final List<Path> sourceRoots,
        final ClassLoader classLoader
    ) {
        final String sourceName = source.getFileName().toString();
        final int extensionLength;
        if (sourceName.endsWith(".java")) {
            extensionLength = ".java".length();
        } else if (sourceName.endsWith(".groovy")) {
            extensionLength = ".groovy".length();
        } else {
            return null;
        }
        final Path normalized = source.toAbsolutePath().normalize();
        for (final Path root : sourceRoots) {
            if (!normalized.startsWith(root)) {
                continue;
            }
            final String relative = root.relativize(normalized).toString();
            final String binaryName = relative.substring(0, relative.length() - extensionLength)
                .replace('/', '.').replace('\\', '.');
            return new RedefinitionService().findLoadedClass(binaryName, classLoader).orElse(null);
        }
        return null;
    }

    private static List<ResourceOutputPublisher.Mapping> resourceMappings(
        final List<Path> sourceRoots,
        final Path resourceOutputDirectory
    ) {
        final List<ResourceOutputPublisher.Mapping> mappings = new ArrayList<>();
        for (final Path root : sourceRoots) {
            if (root.getFileName() == null) {
                continue;
            }
            final String name = root.getFileName().toString();
            if ("views".equals(name)) {
                mappings.add(new ResourceOutputPublisher.Mapping(
                    root, resourceOutputDirectory.resolve("grails-app/views")));
            } else if ("conf".equals(name) || "i18n".equals(name) || "resources".equals(name)) {
                mappings.add(new ResourceOutputPublisher.Mapping(root, resourceOutputDirectory));
            }
        }
        return mappings;
    }

    /** Returns every output of the application, including one that no build has created yet. */
    private static List<Path> outputDirectories(final Path groovyOutput, final Path resourceOutput) {
        final List<Path> directories = new ArrayList<>();
        directories.add(groovyOutput);
        final Path classes = groovyOutput.getParent() == null ? null : groovyOutput.getParent().getParent();
        if (classes != null) {
            final Path javaOutput = classes.resolve("java").resolve("main");
            if (!javaOutput.equals(groovyOutput)) {
                directories.add(javaOutput);
            }
        }
        if (!directories.contains(resourceOutput)) {
            directories.add(resourceOutput);
        }
        return List.copyOf(directories);
    }

    private static Path defaultResourceOutput(final Path groovyOutput) {
        if (groovyOutput.getParent() != null && groovyOutput.getParent().getParent() != null
            && groovyOutput.getParent().getParent().getParent() != null) {
            return groovyOutput.getParent().getParent().getParent().resolve("resources").resolve("main");
        }
        return groovyOutput;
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
