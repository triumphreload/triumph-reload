package com.triumphinteractive.reload.grails;

import grails.boot.GrailsApp;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.RetiredClasses;

/**
 * Preflights a replacement through Grails' normal bootstrap lifecycle, then replaces the serving
 * context.
 *
 * <p>{@code GrailsApp.run} creates a new context and executes early plugin registration and
 * application artefact discovery. The binding is verified in Grails 8.0.0-M5 at
 * {@code grails-core/grails-core/src/main/groovy/grails/boot/GrailsApp.groovy:91-113} and
 * {@code GrailsApp.groovy:153-176}. {@code GrailsApp} extends Spring Boot's
 * {@code SpringApplication} at {@code GrailsApp.groovy:63}. Boot's servlet application context
 * creates and owns its web server during refresh, so two same-port contexts cannot overlap. The
 * default path therefore loads every changed top-level class and constructs the replacement
 * {@code GrailsApp} before closing the serving context, then accepts a brief development-only
 * unavailability window while the replacement binds the released port. If a
 * {@link GrailsLoopbackPortHolder} is supplied, non-domain batches default to starting the
 * replacement on a new loopback port while the serving context remains bound, then failing over
 * new connections before closing the previous context. Applications with an active Hibernate
 * datastore close the previous context first even for configuration or helper changes. Otherwise
 * its schema teardown can drop the replacement's tables. In addition, {@code GormEnhancer} is a
 * JVM-static registry keyed by entity class name. URL-mapping batches also close the previous
 * context first because Grails mapping discovery is not isolated across overlapping application
 * contexts. BootStrap batches close the previous context first so its destroy callback and schema
 * teardown finish before replacement startup runs init and recreates a create-drop schema. The
 * overlapping path is not servlet connector transfer, not in-flight preservation, and not
 * zero-downtime. The sample {@code Application.main}
 * path and auto-attach supply a holder when a positive public {@code --server.port} is rewritten
 * to an internal bind. If startup still fails, the default path attempts to restart the previous
 * application through its still-open classloader.</p>
 */
public final class GrailsContextRebuilder implements GrailsContextReplacement, AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(GrailsContextRebuilder.class.getName());
    private final AtomicReference<ConfigurableApplicationContext> context;
    private final AtomicReference<GrailsReloadClassLoader> reloadClassLoader = new AtomicReference<>();
    private final CountDownLatch lifecycle = new CountDownLatch(1);
    private final AtomicBoolean lifecycleThreadStarted = new AtomicBoolean();
    private final String applicationClassName;
    private final List<Path> outputDirectories;
    private final ClassLoader baseClassLoader;
    private final ClassLoader initialClassLoader;
    private final Set<String> applicationPackagePrefixes;
    private final String[] arguments;
    private final ApplicationPreparer applicationPreparer;
    private final GrailsLoopbackPortHolder portHolder;
    private PendingRecovery pendingRecovery;

    /**
     * Creates a stateful rebuilder for one running Grails application.
     *
     * @param context serving context reference updated after successful startup
     * @param applicationClassName binary name of the Grails application class
     * @param outputDirectories application class output directories
     * @param baseClassLoader warm loader containing framework dependencies
     * @param applicationPackagePrefixes packages resolved from fresh output first
     * @param arguments original application arguments
     */
    public GrailsContextRebuilder(
        final AtomicReference<ConfigurableApplicationContext> context,
        final String applicationClassName,
        final List<Path> outputDirectories,
        final ClassLoader baseClassLoader,
        final Set<String> applicationPackagePrefixes,
        final String[] arguments
    ) {
        this(context, applicationClassName, outputDirectories, baseClassLoader,
            applicationPackagePrefixes, arguments, GrailsContextRebuilder::prepareApplication, null);
    }

    /**
     * Creates a rebuilder whose holder routes new connections to replacement contexts.
     *
     * <p>This is not servlet connector transfer, does not preserve in-flight requests, and is not
     * zero-downtime.</p>
     */
    public GrailsContextRebuilder(
        final AtomicReference<ConfigurableApplicationContext> context,
        final String applicationClassName,
        final List<Path> outputDirectories,
        final ClassLoader baseClassLoader,
        final Set<String> applicationPackagePrefixes,
        final String[] arguments,
        final GrailsLoopbackPortHolder portHolder
    ) {
        this(context, applicationClassName, outputDirectories, baseClassLoader,
            applicationPackagePrefixes, arguments, GrailsContextRebuilder::prepareApplication, portHolder);
    }

    GrailsContextRebuilder(
        final AtomicReference<ConfigurableApplicationContext> context,
        final String applicationClassName,
        final List<Path> outputDirectories,
        final ClassLoader baseClassLoader,
        final Set<String> applicationPackagePrefixes,
        final String[] arguments,
        final ApplicationPreparer applicationPreparer
    ) {
        this(context, applicationClassName, outputDirectories, baseClassLoader,
            applicationPackagePrefixes, arguments, applicationPreparer, null);
    }

    GrailsContextRebuilder(
        final AtomicReference<ConfigurableApplicationContext> context,
        final String applicationClassName,
        final List<Path> outputDirectories,
        final ClassLoader baseClassLoader,
        final Set<String> applicationPackagePrefixes,
        final String[] arguments,
        final ApplicationPreparer applicationPreparer,
        final GrailsLoopbackPortHolder portHolder
    ) {
        this.context = Objects.requireNonNull(context, "context");
        this.initialClassLoader = Objects.requireNonNull(context.get(), "active context").getClassLoader();
        this.applicationClassName = Objects.requireNonNull(applicationClassName, "applicationClassName");
        this.outputDirectories = List.copyOf(Objects.requireNonNull(outputDirectories, "outputDirectories"));

        this.baseClassLoader = Objects.requireNonNull(baseClassLoader, "baseClassLoader");
        this.applicationPackagePrefixes = Set.copyOf(
            Objects.requireNonNull(applicationPackagePrefixes, "applicationPackagePrefixes"));
        this.arguments = Objects.requireNonNull(arguments, "arguments").clone();
        this.applicationPreparer = Objects.requireNonNull(applicationPreparer, "applicationPreparer");
        this.portHolder = portHolder;
    }

    /**
     * Preflights changed classes before replacing the serving context.
     *
     * @param changedSources immutable changed source paths
     * @return a truthful outcome that identifies whether the replacement was applied
     */
    @Override
    public synchronized RebuildOutcome replace(final List<Path> changedSources) {
        final long startedAt = System.nanoTime();
        final ContextReplacementOutcome replacement = replacePhase(changedSources);
        if (!replacement.recoveryRequired()) {
            return replacement.outcome();
        }
        final RebuildOutcome recovery = replacement.recover(() -> recover(changedSources));
        final String recoveryDetail = recovery.success()
            ? "; previous context recovered: "
            : "; context recovery failed: ";
        return RebuildOutcome.failure(elapsed(startedAt),
            replacement.outcome().detail() + recoveryDetail + recovery.detail());
    }

    @Override
    public synchronized ContextReplacementOutcome replacePhase(final List<Path> changedSources) {
        return replacePhase(changedSources, () -> { });
    }

    @Override
    public synchronized ContextReplacementOutcome replacePhase(final List<Path> changedSources, final Runnable afterReplacement) {
        return replaceOutput(changedSources, null, afterReplacement);
    }

    @Override
    public synchronized ContextReplacementOutcome replacePhase(
        final List<Path> changedSources,
        final Map<Path, RetiredClasses> retiredClasses,
        final Runnable afterReplacement
    ) {
        return replaceOutput(changedSources, Map.copyOf(Objects.requireNonNull(retiredClasses, "retiredClasses")),
            afterReplacement);
    }

    private ContextReplacementOutcome replaceOutput(
        final List<Path> changedSources,
        final Map<Path, RetiredClasses> retiredClasses,
        final Runnable afterReplacement
    ) {
        Objects.requireNonNull(afterReplacement, "afterReplacement");
        final List<Path> sources = List.copyOf(Objects.requireNonNull(changedSources, "changedSources"));
        final long startedAt = System.nanoTime();
        GrailsReloadClassLoader replacementLoader = null;
        ConfigurableApplicationContext replacementContext = null;
        ConfigurableApplicationContext current = null;
        GrailsReloadClassLoader previousLoader = null;
        boolean servingContextClosed = false;
        boolean startingApplication = false;
        Integer servingPort = null;
        final RetiredJavaClasses retiredJavaClasses = new RetiredJavaClasses();
        try {
            retiredJavaClasses.retire(sources, retiredClasses, outputDirectories);
            startLifecycleThread();
            current = Objects.requireNonNull(context.get(), "active context");
            previousLoader = reloadClassLoader.get();
            if (portHolder != null) {
                servingPort = portHolder.backendPort();
            }
            // An output can appear after the start, for example when the first resource is added.
            final List<Path> existingOutputs = existingOutputs();
            replacementLoader = GrailsReloadClassLoader.forReplacement(
                existingOutputs.stream().map(GrailsContextRebuilder::toUrl).toList(),
                baseClassLoader, applicationPackagePrefixes, outputDirectories);
            final GrailsReloadClassLoader activeLoader = replacementLoader;
            startingApplication = true;
            final PreparedApplication prepared = applicationPreparer.prepare(
                applicationClassName, activeLoader, existingOutputs, sources);
            startingApplication = false;
            final boolean exclusiveUrlMappingsHandoff = requiresExclusiveUrlMappingsHandoff(sources);
            final boolean exclusiveBootstrapHandoff = requiresExclusiveBootstrapHandoff(sources);
            // A context rebuild replaces the SessionFactory even when the changed source
            // is unrelated to persistence. Check registration without instantiating lazy beans.
            final boolean exclusiveGormHandoff = requiresExclusiveGormHandoff(sources)
                || (portHolder != null && !exclusiveUrlMappingsHandoff && !exclusiveBootstrapHandoff
                    && (current.containsBean("sessionFactory") || current.containsBean("hibernateDatastore")));
            final boolean overlapping = portHolder != null
                && !exclusiveGormHandoff && !exclusiveUrlMappingsHandoff && !exclusiveBootstrapHandoff;
            final long preparedAt = System.nanoTime();
            final long startAt;
            final long activeAt;
            final long closeAt;
            final long closedAt;
            if (!overlapping) {
                closeAt = System.nanoTime();
                try {
                    closeForPortHandoff(current);
                } finally {
                    servingContextClosed = !current.isActive();
                }
                closedAt = System.nanoTime();
                startAt = closedAt;
                startingApplication = true;
                replacementContext = start(prepared, activeLoader,
                    portHolder == null ? arguments.clone() : withInternalBind(arguments, 0));
                startingApplication = false;
                activeAt = System.nanoTime();
                retiredJavaClasses.requireAbsent();
                if (portHolder != null) {
                    if (!replacementContext.isActive()) {
                        throw new IllegalStateException("Replacement Grails context did not remain active");
                    }
                    portHolder.failOverTo(
                        GrailsLoopbackPortHandoff.LOOPBACK_HOST,
                        GrailsLoopbackPortHandoff.localServerPort(replacementContext));
                }
            } else {
                startAt = preparedAt;
                startingApplication = true;
                replacementContext = start(prepared, activeLoader, withInternalBind(arguments, 0));
                startingApplication = false;
                activeAt = System.nanoTime();
                // The previous context still serves here, so a conflict found now causes no outage.
                retiredJavaClasses.requireAbsent();
                if (!replacementContext.isActive()) {
                    throw new IllegalStateException("Replacement Grails context did not remain active");
                }
                portHolder.failOverTo(
                    GrailsLoopbackPortHandoff.LOOPBACK_HOST,
                    GrailsLoopbackPortHandoff.localServerPort(replacementContext));
                closeAt = System.nanoTime();
                try {
                    closeForPortHandoff(current);
                } finally {
                    servingContextClosed = !current.isActive();
                }
                closedAt = System.nanoTime();
            }
            if (!replacementContext.isActive()) {
                throw new IllegalStateException("Replacement Grails context did not remain active");
            }
            context.set(replacementContext);
            afterReplacement.run();
            // Discarding the backups below would make a class that came back permanent.
            retiredJavaClasses.requireAbsent();
            reloadClassLoader.set(replacementLoader);
            closeLoader(previousLoader);
            pendingRecovery = null;
            retiredJavaClasses.discard();
            return ContextReplacementOutcome.completed(RebuildOutcome.success(elapsed(startedAt),
                handoffDetail(replacementContext.getBeanDefinitionCount(),
                    exclusiveGormHandoff, exclusiveUrlMappingsHandoff, exclusiveBootstrapHandoff)
                    + " preflight=" + Duration.ofNanos(preparedAt - startedAt).toMillis() + "ms"
                    + " contextClose=" + Duration.ofNanos(closedAt - closeAt).toMillis() + "ms"
                    + " contextStart=" + Duration.ofNanos(activeAt - startAt).toMillis() + "ms"));
        } catch (final Throwable failure) {
            // No cleanup failure may prevent the next step or hide the original one, unless it is fatal.
            Throwable cleanupFailure = null;
            if (portHolder != null && servingPort != null && current != null && current.isActive()) {
                final int port = servingPort;
                cleanupFailure = cleanUp(cleanupFailure,
                    () -> portHolder.failOverTo(GrailsLoopbackPortHandoff.LOOPBACK_HOST, port));
            }
            if (replacementContext != null) {
                cleanupFailure = cleanUp(cleanupFailure, replacementContext::close);
            }
            final GrailsReloadClassLoader failedLoader = replacementLoader;
            cleanupFailure = cleanUp(cleanupFailure, () -> closeLoader(failedLoader));
            final List<String> unrestored = new ArrayList<>();
            cleanupFailure = cleanUp(cleanupFailure, () -> unrestored.addAll(retiredJavaClasses.restore()));
            final Throwable primary = FatalErrors.combine(FatalErrors.unwrap(failure), cleanupFailure);
            // Endless recursion in a new bean is a mistake in the edit, not a failing JVM.
            final boolean recoverableOverflow = startingApplication && cleanupFailure == null
                && unrestored.isEmpty() && FatalErrors.isOnlyStackOverflow(failure);
            if (FatalErrors.isFatal(primary) && !recoverableOverflow) {
                pendingRecovery = null;
                if (!unrestored.isEmpty()) {
                    primary.addSuppressed(new IOException(
                        "class output restoration is incomplete: " + String.join("; ", unrestored)));
                }
                throw (Error) primary;
            }
            if (!unrestored.isEmpty()) {
                // Neither the previous nor the new application matches the output, so no context may start from it.
                pendingRecovery = null;
                return ContextReplacementOutcome.terminal(RebuildOutcome.failure(elapsed(startedAt),
                    "Grails context rebuild failed: " + describe(failure) + "; class output restoration is incomplete: "
                        + String.join("; ", unrestored) + ". Run a Gradle build and restart the JVM."));
            }
            if (servingContextClosed) {
                pendingRecovery = new PendingRecovery(previousLoader, describe(failure), servingPort);
                return ContextReplacementOutcome.recoveryRequired(RebuildOutcome.failure(elapsed(startedAt),
                    "Grails context rebuild failed after port release: " + describe(failure)
                        + "; output rollback and context recovery required."),
                    primary instanceof StackOverflowError overflow ? overflow : null);
            }
            pendingRecovery = null;
            return ContextReplacementOutcome.completed(RebuildOutcome.failure(elapsed(startedAt),
                "Grails context preflight failed before the serving context was closed: " + describe(failure)));
        }
    }

    @Override
    public synchronized RebuildOutcome recover(final List<Path> changedSources) {
        Objects.requireNonNull(changedSources, "changedSources");
        final long startedAt = System.nanoTime();
        final PendingRecovery pending = pendingRecovery;
        pendingRecovery = null;
        if (pending == null) {
            return RebuildOutcome.failure(elapsed(startedAt), "No Grails context recovery is pending.");
        }
        return restorePreviousContext(
            pending.previousLoader(), pending.replacementFailure(), pending.recoverPort(), startedAt);
    }

    /** Returns the loader currently owning application classes for dynamic engine target resolution. */
    public synchronized ClassLoader activeClassLoader() {
        final GrailsReloadClassLoader active = reloadClassLoader.get();
        return active == null ? initialClassLoader : active;
    }

    /** Closes the current disposable application classloader, if any. */
    @Override
    public synchronized void close() {
        lifecycle.countDown();
        closeLoader(reloadClassLoader.getAndSet(null));
    }

    private void startLifecycleThread() {
        if (lifecycleThreadStarted.compareAndSet(false, true)) {
            Thread.ofPlatform()
                .name("triumph-grails-context-lifetime")
                .daemon(false)
                .start(() -> {
                    try {
                        lifecycle.await();
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
        }
    }

    private RebuildOutcome restorePreviousContext(
        final GrailsReloadClassLoader previousLoader,
        final String replacementFailure,
        final Integer recoverPort,
        final long startedAt
    ) {
        final ClassLoader previousApplicationLoader = previousLoader == null ? baseClassLoader : previousLoader;
        ConfigurableApplicationContext restored = null;
        try {
            final PreparedApplication rollback = applicationPreparer.prepare(
                applicationClassName, previousApplicationLoader, existingOutputs(), List.of());
            final String[] restoreArguments = portHolder != null && recoverPort != null
                ? withInternalBind(arguments, 0) : arguments.clone();
            restored = start(rollback, previousApplicationLoader, restoreArguments);
            if (!restored.isActive()) {
                restored.close();
                throw new IllegalStateException("Restored Grails context did not remain active");
            }
            if (portHolder != null && recoverPort != null) {
                portHolder.failOverTo(
                    GrailsLoopbackPortHandoff.LOOPBACK_HOST,
                    GrailsLoopbackPortHandoff.localServerPort(restored));
            }
            context.set(restored);
            return RebuildOutcome.success(elapsed(startedAt),
                "Grails context rebuild failed after port release: " + replacementFailure
                    + "; rollback context recovered after a brief unavailability window.");
        } catch (final Throwable rollbackFailure) {
            final Throwable unwrapped = FatalErrors.unwrap(rollbackFailure);
            FatalErrors.rethrow(restored == null ? unwrapped : cleanUp(unwrapped, restored::close));
            return RebuildOutcome.failure(elapsed(startedAt),
                "Grails context rebuild failed after port release: " + replacementFailure
                    + "; rollback failed: " + describe(rollbackFailure) + "; JVM restart required.");
        }
    }

    /** Runs one cleanup step and returns the primary failure. Only a fatal step replaces an ordinary one. */
    private static Throwable cleanUp(final Throwable primary, final Runnable step) {
        try {
            step.run();
            return primary;
        } catch (final RuntimeException | Error failure) {
            return FatalErrors.combine(primary, FatalErrors.unwrap(failure));
        }
    }

    private ConfigurableApplicationContext start(
        final PreparedApplication prepared,
        final ClassLoader applicationLoader,
        final String[] startArguments
    ) throws ExecutionException {
        final String[] bootstrapArguments = startArguments.clone();
        final FutureTask<ConfigurableApplicationContext> bootstrap = new FutureTask<>(() -> {
            Thread.currentThread().setContextClassLoader(applicationLoader);
            return prepared.start(bootstrapArguments);
        });
        final Thread bootstrapThread = Thread.ofPlatform()
            .name("triumph-grails-context-bootstrap")
            .daemon(false)
            .unstarted(bootstrap);
        bootstrapThread.setContextClassLoader(applicationLoader);
        bootstrapThread.start();
        // bootstrap.get() throws InterruptedException on the caller only. The bootstrap thread
        // keeps running, and the replacement catch path would then close its loader and start
        // recovery against that live candidate. Wait for a definitive result, then restore the
        // interrupt flag so the caller still observes the interruption.
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return bootstrap.get();
                } catch (final InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static PreparedApplication prepareApplication(
        final String applicationClassName,
        final ClassLoader applicationLoader,
        final List<Path> outputDirectories,
        final List<Path> changedSources
    ) throws IOException, ClassNotFoundException {
        loadChangedClasses(applicationLoader, outputDirectories, changedSources);
        final Thread thread = Thread.currentThread();
        final ClassLoader originalLoader = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(applicationLoader);
            final Class<?> applicationClass = Class.forName(applicationClassName, true, applicationLoader);
            final GrailsApp application = createApplication(applicationClass);
            return arguments -> {
                final Thread bootstrap = Thread.currentThread();
                final ClassLoader previous = bootstrap.getContextClassLoader();
                bootstrap.setContextClassLoader(applicationLoader);
                try {
                    return application.run(arguments);
                } finally {
                    bootstrap.setContextClassLoader(previous);
                }
            };
        } finally {
            thread.setContextClassLoader(originalLoader);
        }
    }

    static GrailsApp createApplication(final Class<?> applicationClass) {
        final GrailsApp application = new GrailsApp(Objects.requireNonNull(applicationClass, "applicationClass"));
        application.addInitializers(com.triumphinteractive.reload.browser.BrowserEndpoint::registerInitializer);
        application.setRegisterShutdownHook(false);
        return application;
    }

    static void loadChangedClasses(
        final ClassLoader applicationLoader,
        final List<Path> outputDirectories,
        final List<Path> changedSources
    ) throws IOException, ClassNotFoundException {
        for (final Path source : changedSources) {
            final String sourceName = source.getFileName().toString();
            final boolean groovySource = sourceName.endsWith(".groovy") && !hasDirectory(source, "conf");
            if (!sourceName.endsWith(".java") && !groovySource) {
                continue;
            }
            if (!Files.exists(source)) {
                // The source was deleted, so the engine already removed its compiled class. There is
                // nothing left to preflight, and demanding a class here would reject a valid deletion.
                continue;
            }
            final int extension = sourceName.lastIndexOf('.');
            if (extension < 1) {
                throw new ClassNotFoundException("Changed source has no class name: " + source);
            }
            final String classFileName = sourceName.substring(0, extension) + ".class";
            boolean loaded = false;
            for (final Path outputDirectory : outputDirectories) {
                if (!Files.isDirectory(outputDirectory)) {
                    continue;
                }
                // The package can only be a suffix of the source directory. Probe those
                // candidates directly instead of walking every class and resource for each edit.
                final Path parent = source.toAbsolutePath().normalize().getParent();
                final int depth = parent == null ? 0 : parent.getNameCount();
                for (int start = depth; start >= 0; start--) {
                    final Path directory = start == depth ? outputDirectory
                        : outputDirectory.resolve(parent.subpath(start, depth));
                    final Path classFile = directory.resolve(classFileName);
                    if (!Files.isRegularFile(classFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || linkedPackage(outputDirectory, directory)) {
                        continue;
                    }
                    final String relative = outputDirectory.relativize(classFile).toString();
                    final String binaryName = relative.substring(0, relative.length() - ".class".length())
                        .replace('/', '.').replace('\\', '.');
                    final Class<?> changedClass = Class.forName(binaryName, false, applicationLoader);
                    if (ArtefactClassifier.classify(source) == GrailsArtefactType.DOMAIN) {
                        logReplacementBootstrapIdentity(changedClass, classFile);
                    }
                    loaded = true;
                }
            }
            if (!loaded) {
                if (groovySource) {
                    throw new UnsupportedOperationException(
                        "Groovy incremental compilation is unavailable; change was not applied: " + source);
                }
                throw new ClassNotFoundException("No compiled top-level class found for changed source: " + source);
            }
        }
    }

    private static void logReplacementBootstrapIdentity(final Class<?> changedClass, final Path classFile)
        throws IOException {
        final ClassLoader loader = changedClass.getClassLoader();
        final String loaderIdentity = loader == null ? "bootstrap" : loader.getClass().getName()
            + "@" + Integer.toHexString(System.identityHashCode(loader));
        final var protectionDomain = changedClass.getProtectionDomain();
        final URL codeSource = protectionDomain == null || protectionDomain.getCodeSource() == null
            ? null : protectionDomain.getCodeSource().getLocation();
        final String fields = Arrays.stream(changedClass.getDeclaredFields())
            .map(field -> field.getName())
            .sorted()
            .reduce((left, right) -> left + "," + right)
            .orElse("");
        final String bytesSha256 = sha256(Files.readAllBytes(classFile));
        LOGGER.log(System.Logger.Level.INFO,
            "[triumph] replacement-bootstrap-domain binary=" + changedClass.getName()
                + "|classIdentity=" + System.identityHashCode(changedClass)
                + "|classLoader=" + loaderIdentity
                + "|codeSource=" + (codeSource == null ? "none" : codeSource)
                + "|declaredFields=" + fields
                + "|classBytesSha256=" + bytesSha256);
    }

    private static String sha256(final byte[] classBytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(classBytes));
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static boolean linkedPackage(final Path output, final Path directory) {
        for (Path current = directory; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                return true;
            }
            if (current.equals(output)) {
                break;
            }
        }
        return false;
    }

    private static boolean hasDirectory(final Path path, final String directory) {
        for (final Path part : path) {
            if (part.toString().equalsIgnoreCase(directory)) {
                return true;
            }
        }
        return false;
    }

    private List<Path> existingOutputs() {
        return outputDirectories.stream().filter(Files::isDirectory).toList();
    }

    private static URL toUrl(final Path path) {
        try {
            return Objects.requireNonNull(path, "output directory").toUri().toURL();
        } catch (final MalformedURLException exception) {
            throw new IllegalArgumentException("Invalid application output directory: " + path, exception);
        }
    }

    private static void closeLoader(final GrailsReloadClassLoader loader) {
        if (loader != null) {
            try {
                loader.close();
            } catch (final IOException exception) {
                System.getLogger(GrailsContextRebuilder.class.getName()).log(
                    System.Logger.Level.WARNING, "Unable to close the previous Grails reload classloader.", exception);
            }
        }
    }

    private String overlappingDetail(final int beanDefinitionCount) {
        if (portHolder == null) {
            return "Rebuilt Grails context with " + beanDefinitionCount
                + " bean definition(s) in a fresh application classloader after a brief same-port handoff window.";
        }
        return "Rebuilt Grails context with " + beanDefinitionCount
            + " bean definition(s) in a fresh application classloader. The public loopback port stayed bound "
            + "and new connections failed over after the replacement started; in-flight requests to the previous "
            + "backend are not preserved. This is not connector transfer and not zero-downtime.";
    }

    private static boolean requiresExclusiveGormHandoff(final List<Path> sources) {
        // A new GORM finder is not a domain file, but it still replaces the SessionFactory. Overlapping
        // that with the live factory leaves the replacement on an empty in-memory database.
        return sources.stream().anyMatch(source -> {
            final GrailsArtefactType type = ArtefactClassifier.classify(source);
            // Any of these boots a new Hibernate SessionFactory. Overlapping that with the live
            // factory leaves the replacement on an empty in-memory database, so /probe fails.
            return type == GrailsArtefactType.DOMAIN
                || type == GrailsArtefactType.SERVICE
                || type == GrailsArtefactType.CONTROLLER
                || type == GrailsArtefactType.TAGLIB
                || type == GrailsArtefactType.INTERCEPTOR
                || type == GrailsArtefactType.COMMAND;
        });
    }

    private static boolean requiresExclusiveUrlMappingsHandoff(final List<Path> sources) {
        return sources.stream()
            .anyMatch(source -> ArtefactClassifier.classify(source) == GrailsArtefactType.URL_MAPPINGS);
    }

    private static boolean requiresExclusiveBootstrapHandoff(final List<Path> sources) {
        return sources.stream()
            .anyMatch(source -> ArtefactClassifier.classify(source) == GrailsArtefactType.BOOTSTRAP);
    }

    private String handoffDetail(
        final int beanDefinitionCount,
        final boolean exclusiveGormHandoff,
        final boolean exclusiveUrlMappingsHandoff,
        final boolean exclusiveBootstrapHandoff
    ) {
        if ((!exclusiveGormHandoff && !exclusiveUrlMappingsHandoff && !exclusiveBootstrapHandoff)
            || portHolder == null) {
            return overlappingDetail(beanDefinitionCount);
        }
        if (exclusiveBootstrapHandoff && !exclusiveGormHandoff && !exclusiveUrlMappingsHandoff) {
            return "Rebuilt Grails context with " + beanDefinitionCount
                + " bean definition(s) in a fresh application classloader. The public loopback port stayed bound, "
                + "but the previous Grails context was closed before replacement startup so BootStrap.destroy runs "
                + "once on the old context and BootStrap.init runs once on the replacement, with create-drop schema "
                + "recreation matching a restart; this incurred a brief unavailability window. This is not "
                + "overlapping failover, not connector transfer, and not zero-downtime.";
        }
        if (exclusiveUrlMappingsHandoff && !exclusiveGormHandoff) {
            return "Rebuilt Grails context with " + beanDefinitionCount
                + " bean definition(s) in a fresh application classloader. The public loopback port stayed bound, "
                + "but the previous Grails context was closed before replacement URL mapping discovery because "
                + "mapping discovery is not isolated across overlapping application contexts; this incurred a "
                + "brief unavailability window. This is not overlapping failover, not connector transfer, and "
                + "not zero-downtime.";
        }
        return "Rebuilt Grails context with " + beanDefinitionCount
            + " bean definition(s) in a fresh application classloader. The public loopback port stayed bound, "
            + "but previous Hibernate/GORM was closed before replacement GORM registered because GormEnhancer "
            + "is a JVM-static registry keyed by entity class name; this incurred a brief unavailability window. "
            + "This is not overlapping failover, not connector transfer, and not zero-downtime.";
    }

    static String[] withInternalBind(final String[] arguments, final int port) {
        return withServerAddress(withServerPort(arguments, port), GrailsLoopbackPortHandoff.LOOPBACK_HOST);
    }

    static String[] withServerPort(final String[] arguments, final int port) {
        Objects.requireNonNull(arguments, "arguments");
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        return withFlag(arguments, "server.port", Integer.toString(port));
    }

    static String[] withServerAddress(final String[] arguments, final String address) {
        Objects.requireNonNull(address, "address");
        return withFlag(arguments, "server.address", address);
    }

    private static String[] withFlag(final String[] arguments, final String name, final String value) {
        Objects.requireNonNull(arguments, "arguments");
        final String flag = "--" + name + "=" + value;
        final String separate = "--" + name;
        boolean replaced = false;
        final String[] rewritten = arguments.clone();
        for (int index = 0; index < rewritten.length; index++) {
            final String argument = rewritten[index];
            if (argument != null && argument.startsWith("--" + name + "=")) {
                rewritten[index] = flag;
                replaced = true;
            } else if (separate.equals(argument) && index + 1 < rewritten.length) {
                rewritten[index + 1] = value;
                replaced = true;
            }
        }
        if (replaced) {
            return rewritten;
        }
        final String[] appended = Arrays.copyOf(rewritten, rewritten.length + 1);
        appended[rewritten.length] = flag;
        return appended;
    }

    static Integer parseServerPort(final String[] arguments) {
        final String value = parseFlag(arguments, "server.port");
        return value == null ? null : Integer.valueOf(value);
    }

    static String parseServerAddress(final String[] arguments) {
        return parseFlag(arguments, "server.address");
    }

    private static String parseFlag(final String[] arguments, final String name) {
        Objects.requireNonNull(arguments, "arguments");
        final String prefix = "--" + name + "=";
        final String separate = "--" + name;
        for (int index = 0; index < arguments.length; index++) {
            final String argument = arguments[index];
            if (argument != null && argument.startsWith(prefix)) {
                return argument.substring(prefix.length());
            }
            if (separate.equals(argument) && index + 1 < arguments.length) {
                return arguments[index + 1];
            }
        }
        return null;
    }

    private static void closeForPortHandoff(final ConfigurableApplicationContext context) {
        context.close();
        if (context.isActive()) {
            throw new IllegalStateException("Serving Grails context remained active after close");
        }
    }

    private static Duration elapsed(final long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    private static String describe(final Throwable failure) {
        final Throwable described = failure instanceof ExecutionException execution && execution.getCause() != null
            ? execution.getCause() : failure;
        final String message = described.getMessage();
        return described.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    @FunctionalInterface
    interface ApplicationPreparer {
        PreparedApplication prepare(
            String applicationClassName,
            ClassLoader applicationLoader,
            List<Path> outputDirectories,
            List<Path> changedSources
        ) throws Exception;
    }

    @FunctionalInterface
    interface PreparedApplication {
        ConfigurableApplicationContext start(String[] arguments) throws Exception;
    }

    private record PendingRecovery(
        GrailsReloadClassLoader previousLoader,
        String replacementFailure,
        Integer recoverPort
    ) {
        private PendingRecovery {
            Objects.requireNonNull(replacementFailure, "replacementFailure");
        }
    }
}
