package com.triumphinteractive.reload.samples.grails;

import grails.boot.GrailsApp;
import grails.boot.config.GrailsAutoConfiguration;
import grails.core.GrailsApplication;
import grails.plugins.GrailsPluginManager;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.grails.ArtefactClassifier;
import com.triumphinteractive.reload.grails.DefaultGrailsRuntime;
import com.triumphinteractive.reload.grails.GrailsArtefactType;
import com.triumphinteractive.reload.grails.GrailsContextRebuildHandler;
import com.triumphinteractive.reload.grails.GrailsContextRebuilder;
import com.triumphinteractive.reload.grails.GrailsLoopbackPortHandoff;
import com.triumphinteractive.reload.grails.GrailsLoopbackPortHolder;
import com.triumphinteractive.reload.grails.GrailsPostRedefinitionHandler;
import com.triumphinteractive.reload.grails.GrailsPlainJavaServiceEnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.grails.GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.grails.GrailsRefreshSequencer;
import com.triumphinteractive.reload.grails.GrailsResourceEvictionHandler;
import com.triumphinteractive.reload.grails.GrailsTransactionalResourcePublisher;
import com.triumphinteractive.reload.grails.ResourceOutputPublisher;

/** Boots the real Grails 8 application and attaches the Triumph reload engine. */
@SpringBootApplication(proxyBeanMethods = false)
public final class Application extends GrailsAutoConfiguration {
    private static final Path CONFIGURATION_DIRECTORY = samplePath("grails-app", "conf");
    private static final Path COMMAND_DIRECTORY = samplePath("grails-app", "commands");
    private static final Path TAGLIB_DIRECTORY = samplePath("grails-app", "taglib");
    private static final Path VIEW_DIRECTORY = samplePath("grails-app", "views");
    private static final Path I18N_DIRECTORY = samplePath("grails-app", "i18n");
    private static final Path RESOURCE_DIRECTORY = samplePath("src", "main", "resources");
    private static final List<Path> SOURCE_DIRECTORIES = List.of(
        samplePath("grails-app", "init"),
        samplePath("grails-app", "controllers"),
        samplePath("grails-app", "domain"),
        samplePath("grails-app", "services"),
        COMMAND_DIRECTORY,
        TAGLIB_DIRECTORY,
        CONFIGURATION_DIRECTORY,
        VIEW_DIRECTORY,
        I18N_DIRECTORY,
        RESOURCE_DIRECTORY);

    /** Creates the Grails application configuration source. */
    public Application() {
    }

    /** Includes the sample artefacts explicitly because this embedded multi-project app limits scanning. */
    @Override
    @SuppressWarnings("rawtypes")
    public Collection<Class> classes() {
        final ClassLoader loader = artefactClassLoader();
        final Map<String, Class> unique = new LinkedHashMap<>();
        for (final Class candidate : super.classes()) {
            unique.put(candidate.getName(), candidate);
        }
        for (final String className : List.of(
            "com.triumphinteractive.reload.samples.grails.ReloadProbe",
            "com.triumphinteractive.reload.samples.grails.EvidenceCommand",
            "com.triumphinteractive.reload.samples.grails.GroovyProbeService",
            "com.triumphinteractive.reload.samples.grails.ProbeTagLib",
            "com.triumphinteractive.reload.samples.grails.EvidenceInterceptor",
            "com.triumphinteractive.reload.samples.grails.UrlMappings"
        )) {
            try {
                unique.put(className, Class.forName(className, false, loader));
            } catch (final ClassNotFoundException exception) {
                throw new IllegalStateException("The sample artefact was not compiled: " + className, exception);
            }
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * Replacement Grails bootstrap sets the thread context class loader to the application loader
     * that can see newly published domain bytecode. {@link Class#forName(String, boolean, ClassLoader)}
     * against {@code Application}'s defining loader would keep the parent-defined {@code ReloadProbe}.
     */
    static ClassLoader artefactClassLoader() {
        final ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        return contextLoader == null ? Application.class.getClassLoader() : contextLoader;
    }

    /**
     * Creates the named Grails message source used by the tier 0 verification endpoint.
     *
     * @return a non-null message source that caches until explicitly cleared
     */
    @Bean(name = "messageSource")
    public ReloadableResourceBundleMessageSource messageSource() {
        final ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
        source.setBasename("classpath:messages");
        source.setDefaultEncoding("UTF-8");
        source.setCacheMillis(-1);
        return source;
    }

    @Bean
    public EvidenceCommand evidenceCommand() {
        return new EvidenceCommand();
    }

    /**
     * Starts Grails and watches application source, configuration, view, and localisation directories.
     *
     * @param args Grails and Spring Boot command-line arguments
     */
    public static void main(final String[] args) {
        final String[] originalArgs = args.clone();
        final GrailsApp application = new GrailsApp(Application.class);
        application.addInitializers(com.triumphinteractive.reload.browser.BrowserEndpoint::registerInitializer);
        application.setRegisterShutdownHook(false);
        ConfigurableApplicationContext initialContext = null;
        try {
            if (pluginOwnedAttach()) {
                initialContext = application.run(args);
            } else {
                final GrailsLoopbackPortHandoff.SampleRewriteScope sampleRewrite =
                    GrailsLoopbackPortHandoff.enableSampleRewrite();
                try {
                    initialContext = application.run(args);
                } finally {
                    sampleRewrite.close();
                }
                startReloadEngine(initialContext, args, originalArgs);
            }
            System.out.println("Triumph Reload Grails sample is running at http://localhost:8088/");
        } catch (final RuntimeException failure) {
            if (initialContext != null && initialContext.isActive()) {
                initialContext.close();
            }
            throw failure;
        }
    }

    static boolean pluginOwnedAttach() {
        return "auto".equalsIgnoreCase(System.getProperty("triumph.reload.attach", "launcher"));
    }

    private static void startReloadEngine(
        final ConfigurableApplicationContext initialContext,
        final String[] args,
        final String[] originalArgs
    ) {
        final AtomicReference<ConfigurableApplicationContext> context = new AtomicReference<>(initialContext);
        final DefaultGrailsRuntime runtime = new DefaultGrailsRuntime(
            () -> context.get().getBean(GrailsApplication.class),
            () -> context.get().getBean(GrailsPluginManager.class));
        final Path outputDirectory = Path.of(
            "samples", "grails-sample", "build", "classes", "groovy", "main").toAbsolutePath().normalize();
        final Path initOutputDirectory = Path.of(
            "samples", "grails-sample", "build", "classes", "java", "main").toAbsolutePath().normalize();
        final Path resourceOutputDirectory = Path.of(
            "samples", "grails-sample", "build", "resources", "main").toAbsolutePath().normalize();
        final ResourceOutputPublisher resourcePublisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(CONFIGURATION_DIRECTORY, resourceOutputDirectory),
            new ResourceOutputPublisher.Mapping(
                VIEW_DIRECTORY, resourceOutputDirectory.resolve("grails-app/views")),
            new ResourceOutputPublisher.Mapping(I18N_DIRECTORY, resourceOutputDirectory),
            new ResourceOutputPublisher.Mapping(RESOURCE_DIRECTORY, resourceOutputDirectory)));
        GrailsLoopbackPortHolder portHolder = null;
        try {
            portHolder = GrailsLoopbackPortHandoff.bindPublicPort(initialContext, originalArgs);
            final String[] servingArgs = portHolder == null ? args
                : GrailsLoopbackPortHandoff.servingArguments(originalArgs, initialContext);
            final GrailsContextRebuilder rebuilder = new GrailsContextRebuilder(
                context,
                Application.class.getName(),
                List.of(outputDirectory, initOutputDirectory, resourceOutputDirectory),
                Application.class.getClassLoader(),
                Set.of(Application.class.getPackageName()),
                servingArgs,
                portHolder);
            final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
                new GrailsRefreshSequencer(), runtime, sources -> resolveArtefacts(sources, context), rebuilder);
            final GrailsResourceEvictionHandler resourceEvictionHandler = new GrailsResourceEvictionHandler(
                runtime, resourcePublisher);
            final GrailsPostRedefinitionHandler postRedefinitionHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(), runtime, sources -> resolveReloadedArtefacts(sources, context));
            final ReloadEngine engine = new ReloadEngine(
                engineConfig(SOURCE_DIRECTORIES, outputDirectory, rebuilder::activeClassLoader)
                    .withEnhancedRedefinitionPolicy(EnhancedRedefinitionPolicy.anyOf(
                        new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(context::get),
                        new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(context::get))),
                com.triumphinteractive.reload.browser.BrowserEndpoint.listener(new ConsoleReloadListener(System.out)),
                handler,
                resourceEvictionHandler,
                postRedefinitionHandler,
                new GrailsTransactionalResourcePublisher(resourcePublisher));
            final AtomicBoolean shutdown = new AtomicBoolean();
            final GrailsLoopbackPortHolder boundHolder = portHolder;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (shutdown.compareAndSet(false, true)) {
                    engine.close();
                    final ConfigurableApplicationContext activeContext = context.get();
                    if (activeContext.isActive()) {
                        activeContext.close();
                    }
                    rebuilder.close();
                    closeQuietly(boundHolder);
                }
            }, "triumph-grails-sample-shutdown"));
            engine.start();
        } catch (final RuntimeException failure) {
            closeQuietly(portHolder);
            throw failure;
        }
    }

    private static void closeQuietly(final GrailsLoopbackPortHolder portHolder) {
        if (portHolder == null) {
            return;
        }
        try {
            portHolder.close();
        } catch (final IOException exception) {
            System.getLogger(Application.class.getName()).log(
                System.Logger.Level.WARNING, "Unable to close Grails loopback port holder.", exception);
        }
    }

    private static Path samplePath(final String... segments) {
        Path path = Path.of("samples", "grails-sample");
        for (final String segment : segments) {
            path = path.resolve(segment);
        }
        return path.toAbsolutePath().normalize();
    }

    static EngineConfig engineConfig(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Supplier<ClassLoader> activeClassLoader
    ) {
        return EngineConfig.of(sourceRoots, outputDirectory)
            .withTargetClassLoaderSupplier(activeClassLoader);
    }

    static List<Path> sourceDirectories() {
        return SOURCE_DIRECTORIES;
    }

    private static List<GrailsRefreshSequencer.ChangedArtefact> resolveArtefacts(
        final List<Path> changedSources,
        final AtomicReference<ConfigurableApplicationContext> context
    ) {
        return changedSources.stream().map(source -> {
            final GrailsArtefactType type = ArtefactClassifier.classify(source);
            final Class<?> loadedClass = loadApplicationClass(source, context.get().getClassLoader());
            return new GrailsRefreshSequencer.ChangedArtefact(source, type, loadedClass, true, loadedClass == null);
        }).toList();
    }

    private static List<GrailsRefreshSequencer.ChangedArtefact> resolveReloadedArtefacts(
        final List<Path> changedSources,
        final AtomicReference<ConfigurableApplicationContext> context
    ) {
        return changedSources.stream().map(source -> new GrailsRefreshSequencer.ChangedArtefact(
            source,
            ArtefactClassifier.classify(source),
            loadApplicationClass(source, context.get().getClassLoader()),
            false,
            false)).toList();
    }

    private static Class<?> loadApplicationClass(final Path source, final ClassLoader classLoader) {
        final String sourceName = source.getFileName().toString();
        final int extensionLength;
        if (sourceName.endsWith(".java")) {
            extensionLength = ".java".length();
        } else if (sourceName.endsWith(".groovy")) {
            extensionLength = ".groovy".length();
        } else {
            return null;
        }
        for (final Path root : SOURCE_DIRECTORIES) {
            if (source.toAbsolutePath().normalize().startsWith(root)) {
                final String relative = root.relativize(source.toAbsolutePath().normalize()).toString();
                final String binaryName = relative.substring(0, relative.length() - extensionLength)
                    .replace('/', '.').replace('\\', '.');
                try {
                    return Class.forName(binaryName, false, classLoader);
                } catch (final ClassNotFoundException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    static final class ConsoleReloadListener implements ReloadListener {
        private final PrintStream output;
        private final AtomicLong startedAt = new AtomicLong();

        ConsoleReloadListener(final PrintStream output) {
            this.output = output;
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
            startedAt.set(0L);
        }

        @Override
        public void onReloadFailed(final ReloadTier tier, final Throwable error) {
            final long started = startedAt.get();
            final Duration duration = started == 0L
                ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - started);
            final String detail = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            print(tier, false, duration, detail);
            startedAt.set(0L);
        }

        private void print(
            final ReloadTier tier,
            final boolean applied,
            final Duration duration,
            final String detail
        ) {
            output.printf("[triumph] tier=%s applied=%s in %dms - %s%n",
                tier, applied, duration.toMillis(), detail);
        }
    }
}
