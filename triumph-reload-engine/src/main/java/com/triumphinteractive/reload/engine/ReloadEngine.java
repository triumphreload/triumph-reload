package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import com.triumphinteractive.reload.agent.CapabilityDetector;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.core.ChangeClassifier;
import com.triumphinteractive.reload.core.ChangeKind;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.core.FileChange;
import com.triumphinteractive.reload.core.FileLockRetry;
import com.triumphinteractive.reload.core.InitializerComparator;
import com.triumphinteractive.reload.core.ReloadDecision;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.core.ShapeDelta;
import com.triumphinteractive.reload.watch.SourceWatcher;
import com.triumphinteractive.reload.watch.WatchBatch;
import com.triumphinteractive.reload.watch.WatcherConfig;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.signature.SignatureWriter;

/**
 * Compiles changed Java and available Groovy sources, classifies changed files, and applies the
 * safest reload tier.
 */
public final class ReloadEngine implements AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(ReloadEngine.class.getName());

    private final EngineConfig config;
    private final ReloadListener listener;
    private final Optional<ContextRebuildHandler> contextRebuildHandler;
    private final Optional<ResourceEvictionHandler> resourceEvictionHandler;
    private final Optional<PostRedefinitionHandler> postRedefinitionHandler;
    private final WatcherConfig watcherConfig;
    private final Optional<TransactionalResourcePublisher> transactionalResourcePublisher;
    private final java.util.concurrent.locks.ReentrantLock reloadLock = new java.util.concurrent.locks.ReentrantLock();
    private final StagedGroovyWorker worker = new StagedGroovyWorker(
        StagedGroovyWorker.resolveConfiguredMode());
    private final IncrementalCompiler compiler = new IncrementalCompiler();
    /** Stages snapshots beside reload work; target-loader AST compilation uses the shared compiler lock. */
    private final IncrementalCompiler snapshotCompiler = new IncrementalCompiler(compiler);
    /** Startup baselines share the reload compilation lock to protect loader-scoped transforms. */
    private final IncrementalCompiler baselineCompiler = new IncrementalCompiler(compiler);
    private final IsolatedBaselines isolatedBaselines = new IsolatedBaselines();
    private final ReloadPhases phases = new ReloadPhases();
    private PendingSnapshot pendingSnapshot;
    private volatile Thread baselineThread;
    private volatile Thread grailsBaselineThread;
    /** Runs once after the next compilation reads sources, before that snapshot is accepted. */
    private volatile Runnable afterCompilationRead;
    private static final Pattern STATIC_IMPORT = Pattern.compile("\\bimport\\s+static\\s+");
    private static final Pattern STATIC_IMPORT_TARGET = Pattern.compile(
        "([\\p{javaJavaIdentifierPart}]+(?:\\s*\\.\\s*[\\p{javaJavaIdentifierPart}]+)*)\\s*\\.\\s*(\\*|[\\p{javaJavaIdentifierPart}]+)");
    private final ChangeClassifier classifier = new ChangeClassifier();
    private final BooleanSupplier enhancedRedefinitionSupported;
    private final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner;
    private final LoadedClassLookup loadedClassLookup;
    private final LiveClassBytes liveClassBytes = new LiveClassBytes();
    private final FileOperations fileOperations;
    private final SourceWatcher sourceWatcher;
    private final FutureTask<PublishedReferenceIndex> referenceScan;
    private volatile PublishedReferenceIndex referenceIndex;
    private final Map<Path, Set<String>> committedSourceOwnership = new LinkedHashMap<>();
    private final Map<Path, byte[]> committedSourceContent = new LinkedHashMap<>();
    /**
     * SHA-256 of every watched resource as the running application last received it. A resource that
     * differs from its digest still needs a reload. An empty digest means the content is not known.
     */
    private final Map<Path, String> committedResourceDigests = new LinkedHashMap<>();
    /** What the publishers of the current reload reported. */
    private PublishedContent publishedContent = PublishedContent.unknown();
    /** Directories whose files still have to be compared with the committed state. Used under the reload lock. */
    private final Set<Path> pendingReconciliation = new LinkedHashSet<>();
    private final Map<String, byte[]> committedCompilerBytes = new LinkedHashMap<>();
    private final Map<String, byte[]> committedPublishedBytes = new LinkedHashMap<>();
    private final Set<String> trustedCompilerBaselineOutputs = new LinkedHashSet<>();
    /** Isolated-source compiler bytes, never adopted from published or whole-application output. */
    private final Set<String> engineCompiledBaselineOutputs = new LinkedHashSet<>();
    private final Set<Path> initiallyExistingSourceRoots = new LinkedHashSet<>();
    private boolean compilerBaselineAvailable;
    private final Set<Path> baselineSources = new LinkedHashSet<>();
    private final Set<Path> unpublishedFailedSources = new LinkedHashSet<>();
    /** Deleted sources whose classes are still live because their batch failed. They cannot be compiled. */
    private final Set<Path> pendingDeletedSources = new LinkedHashSet<>();
    private boolean pendingFailedBatch;
    private boolean baselineDiscoveryAvailable;
    private final GormCompileScope.SourceCache gormSourceCache = new GormCompileScope.SourceCache();
    private final StaticImportCache staticImportCache = new StaticImportCache();
    private FinderBaseline finderBaseline;
    private final Object speculativeLock = new Object();
    private SpeculativeContext speculativeContext;
    private SpeculativeSlot speculativeSlot;
    private final Set<SpeculativeSlot> activeSpeculativeSlots =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ExecutorService speculativeExecutor = createSpeculativeExecutor();
    private volatile Thread gormWarmup;
    private volatile boolean closing;
    private volatile boolean closed;
    private volatile boolean unrecoverable;
    private ReloadTier decisionClassifiedTier = ReloadTier.CONTEXT_REBUILD;
    private boolean decisionEnhancedCandidate;
    private boolean decisionEnhancedSupported;
    private boolean decisionPolicyAllowed;
    private String decisionDenyReason = ReloadDecision.DENY_NONE;
    private boolean lastMutationAttempted;
    /** Verified classes of the sources that the current transaction deletes. */
    private Map<Path, RetiredClasses> retiredClasses = Map.of();

    /**
     * Creates a reload engine.
     *
     * @param config source, output, timing, and target-loader configuration
     * @param listener lifecycle observer whose failures are isolated from reload work
     */
    public ReloadEngine(final EngineConfig config, final ReloadListener listener) {
        this(config, listener, Optional.empty(), Optional.empty());
    }

    /**
     * Creates a reload engine that delegates structural changes to a framework adapter.
     *
     * @param config source, output, timing, and target-loader configuration
     * @param listener lifecycle observer whose failures are isolated from reload work
     * @param contextRebuildHandler handler that applies context rebuilds
     */
    public ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final ContextRebuildHandler contextRebuildHandler
    ) {
        this(
            config,
            listener,
            Optional.of(Objects.requireNonNull(contextRebuildHandler, "contextRebuildHandler")),
            Optional.empty());
    }

    /**
     * Creates a reload engine with structural, resource, and post-redefinition framework handlers.
     *
     * @param config source, output, timing, and target-loader configuration
     * @param listener lifecycle observer whose failures are isolated from reload work
     * @param contextRebuildHandler handler that applies context rebuilds
     * @param resourceEvictionHandler handler that publishes resources and evicts their caches
     * @param postRedefinitionHandler result-bearing framework refresh after class redefinition
     */
    public ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final ContextRebuildHandler contextRebuildHandler,
        final ResourceEvictionHandler resourceEvictionHandler,
        final PostRedefinitionHandler postRedefinitionHandler
    ) {
        this(
            config,
            listener,
            Optional.of(Objects.requireNonNull(contextRebuildHandler, "contextRebuildHandler")),
            Optional.of(Objects.requireNonNull(resourceEvictionHandler, "resourceEvictionHandler")),
            Optional.of(Objects.requireNonNull(postRedefinitionHandler, "postRedefinitionHandler")),
            Optional.empty());
    }

    /**
     * Creates an engine whose context rebuild transaction also publishes resource output.
     *
     * @param config source, output, timing, and target-loader configuration
     * @param listener lifecycle observer whose failures are isolated from reload work
     * @param contextRebuildHandler handler that applies context rebuilds
     * @param resourceEvictionHandler handler for ordinary resource-tier cache eviction
     * @param postRedefinitionHandler result-bearing framework refresh after class redefinition
     * @param transactionalResourcePublisher publisher used only by context rebuild transactions
     */
    public ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final ContextRebuildHandler contextRebuildHandler,
        final ResourceEvictionHandler resourceEvictionHandler,
        final PostRedefinitionHandler postRedefinitionHandler,
        final TransactionalResourcePublisher transactionalResourcePublisher
    ) {
        this(
            config,
            listener,
            Optional.of(Objects.requireNonNull(contextRebuildHandler, "contextRebuildHandler")),
            Optional.of(Objects.requireNonNull(resourceEvictionHandler, "resourceEvictionHandler")),
            Optional.of(Objects.requireNonNull(postRedefinitionHandler, "postRedefinitionHandler")),
            Optional.of(Objects.requireNonNull(transactionalResourcePublisher, "transactionalResourcePublisher")));
    }

    /**
     * Creates a reload engine that delegates structural changes and resource-cache eviction to framework adapters.
     *
     * @param config source, output, timing, and target-loader configuration
     * @param listener lifecycle observer whose failures are isolated from reload work
     * @param contextRebuildHandler handler that applies context rebuilds
     * @param resourceEvictionHandler handler that evicts resource caches
     */
    public ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final ContextRebuildHandler contextRebuildHandler,
        final ResourceEvictionHandler resourceEvictionHandler
    ) {
        this(
            config,
            listener,
            Optional.of(Objects.requireNonNull(contextRebuildHandler, "contextRebuildHandler")),
            Optional.of(Objects.requireNonNull(resourceEvictionHandler, "resourceEvictionHandler")));
    }

    private ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final Optional<ContextRebuildHandler> contextRebuildHandler,
        final Optional<ResourceEvictionHandler> resourceEvictionHandler
    ) {
        this(config, listener, contextRebuildHandler, resourceEvictionHandler, Optional.empty(), Optional.empty());
    }

    private ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final Optional<ContextRebuildHandler> contextRebuildHandler,
        final Optional<ResourceEvictionHandler> resourceEvictionHandler,
        final Optional<PostRedefinitionHandler> postRedefinitionHandler,
        final Optional<TransactionalResourcePublisher> transactionalResourcePublisher
    ) {
        this(
            config,
            listener,
            contextRebuildHandler,
            resourceEvictionHandler,
            postRedefinitionHandler,
            transactionalResourcePublisher,
            () -> CapabilityDetector.detect().enhancedRedefinitionSupported(),
            new RedefinitionService()::redefine,
            LoadedClassLookup.batch(new RedefinitionService()::findLoadedClasses),
            defaultFileOperations());
    }

    ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final Optional<ContextRebuildHandler> contextRebuildHandler,
        final Optional<ResourceEvictionHandler> resourceEvictionHandler,
        final Optional<PostRedefinitionHandler> postRedefinitionHandler,
        final BooleanSupplier enhancedRedefinitionSupported,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner,
        final BiFunction<String, ClassLoader, Optional<Class<?>>> loadedClassFinder
    ) {
        this(
            config,
            listener,
            contextRebuildHandler,
            resourceEvictionHandler,
            postRedefinitionHandler,
            Optional.empty(),
            enhancedRedefinitionSupported,
            redefiner,
            loadedClassFinder,
            defaultFileOperations());
    }

    ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final Optional<ContextRebuildHandler> contextRebuildHandler,
        final Optional<ResourceEvictionHandler> resourceEvictionHandler,
        final Optional<PostRedefinitionHandler> postRedefinitionHandler,
        final BooleanSupplier enhancedRedefinitionSupported,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner,
        final BiFunction<String, ClassLoader, Optional<Class<?>>> loadedClassFinder,
        final FileOperations fileOperations
    ) {
        this(
            config,
            listener,
            contextRebuildHandler,
            resourceEvictionHandler,
            postRedefinitionHandler,
            Optional.empty(),
            enhancedRedefinitionSupported,
            redefiner,
            loadedClassFinder,
            fileOperations);
    }

    ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final Optional<ContextRebuildHandler> contextRebuildHandler,
        final Optional<ResourceEvictionHandler> resourceEvictionHandler,
        final Optional<PostRedefinitionHandler> postRedefinitionHandler,
        final Optional<TransactionalResourcePublisher> transactionalResourcePublisher,
        final BooleanSupplier enhancedRedefinitionSupported,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner,
        final BiFunction<String, ClassLoader, Optional<Class<?>>> loadedClassFinder,
        final FileOperations fileOperations
    ) {
        this(
            config,
            listener,
            contextRebuildHandler,
            resourceEvictionHandler,
            postRedefinitionHandler,
            transactionalResourcePublisher,
            enhancedRedefinitionSupported,
            redefiner,
            LoadedClassLookup.perName(loadedClassFinder),
            fileOperations);
    }

    ReloadEngine(
        final EngineConfig config,
        final ReloadListener listener,
        final Optional<ContextRebuildHandler> contextRebuildHandler,
        final Optional<ResourceEvictionHandler> resourceEvictionHandler,
        final Optional<PostRedefinitionHandler> postRedefinitionHandler,
        final Optional<TransactionalResourcePublisher> transactionalResourcePublisher,
        final BooleanSupplier enhancedRedefinitionSupported,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner,
        final LoadedClassLookup loadedClassLookup,
        final FileOperations fileOperations
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.watcherConfig = watcherConfig(config);
        this.listener = Objects.requireNonNull(listener, "listener");
        this.contextRebuildHandler = Objects.requireNonNull(contextRebuildHandler, "contextRebuildHandler");
        this.resourceEvictionHandler = Objects.requireNonNull(resourceEvictionHandler, "resourceEvictionHandler");
        this.postRedefinitionHandler = Objects.requireNonNull(postRedefinitionHandler, "postRedefinitionHandler");
        this.transactionalResourcePublisher = Objects.requireNonNull(
            transactionalResourcePublisher, "transactionalResourcePublisher");
        this.enhancedRedefinitionSupported = Objects.requireNonNull(
            enhancedRedefinitionSupported, "enhancedRedefinitionSupported");
        this.redefiner = Objects.requireNonNull(redefiner, "redefiner");
        this.loadedClassLookup = Objects.requireNonNull(loadedClassLookup, "loadedClassLookup");
        this.fileOperations = Objects.requireNonNull(fileOperations, "fileOperations");
        config.sourceRoots().stream().map(path -> path.toAbsolutePath().normalize())
            .filter(SourceTree::isPlainDirectory).forEach(initiallyExistingSourceRoots::add);
        seedBaselineOwnership();
        seedResourceDigests();
        // Detecting the published build's compiler flags scans every published class; do it off the
        // first reload's path (a no-op when the startup baseline compile above already computed it).
        compiler.prewarm(config.outputDirectory());
        referenceScan = new FutureTask<>(() -> PublishedReferenceIndex.scan(config.outputDirectory()));
        final Thread referenceThread = new Thread(referenceScan, "triumph-published-references");
        referenceThread.setDaemon(true);
        referenceThread.start();
        this.sourceWatcher = new SourceWatcher(
            new LinkedHashSet<>(config.sourceRoots()), watcherConfig, this::handleWatchBatch,
            config.quietPeriod().equals(WatcherConfig.defaults().quietPeriod())
                && !"false".equalsIgnoreCase(System.getProperty("triumph.reload.fastResources"))
                ? ReloadEngine::isolatedGrailsResource : ignored -> false,
            this::onSpeculativeHint);
        publishSpeculativeContext();
    }

    static boolean isolatedGrailsResource(final Path path) {
        final String normalized = path.toString().replace('\\', '/');
        return normalized.contains("/grails-app/views/") && normalized.endsWith(".gsp")
            || normalized.contains("/grails-app/i18n/") && path.getFileName().toString().startsWith("messages")
                && normalized.endsWith(".properties");
    }

    private void seedBaselineOwnership() {
        final List<Path> sources = new ArrayList<>();
        try {
            for (final Path sourceRoot : config.sourceRoots()) {
                if (SourceTree.isPlainDirectory(normalized(sourceRoot))) {
                    sources.addAll(compilableSourcesBelow(normalized(sourceRoot)));
                }
            }
            baselineSources.addAll(sources);
            for (final Path source : sources) {
                committedSourceContent.put(source, readSource(source, config.sourceRoots()));
            }
            baselineDiscoveryAvailable = true;
        } catch (final IOException | RuntimeException failure) {
            baselineDiscoveryAvailable = false;
            return;
        }
        if (sources.isEmpty()) {
            return;
        }
        if (acceptMatchingPublishedProvenance()) {
            return;
        }

        final Path stagingDirectory;
        try {
            stagingDirectory = fileOperations.createTempDirectory("triumph-reload-baseline-");
        } catch (final IOException | RuntimeException failure) {
            LOGGER.log(System.Logger.Level.WARNING,
                "Startup class ownership baseline was not established because a staging directory could not be created.");
            return;
        }
        boolean trustworthy = false;
        Map<Path, Set<String>> ownership = Map.of();
        Map<String, byte[]> compilerBaseline = Map.of();
        String compileDetail = "";
        try {
            final CompilationResult compilation = compiler.compile(
                sources,
                stagingDirectory,
                config.outputDirectory(),
                config.resolveTargetClassLoader());
            final CompilationResult steadyCompilation = compilation.success()
                ? compiler.compile(sources, stagingDirectory, config.outputDirectory(), config.resolveTargetClassLoader())
                : compilation;
            trustworthy = steadyCompilation.success();
            ownership = steadyCompilation.sourceOwnership();
            compilerBaseline = steadyCompilation.classBytes();
            if (!trustworthy) {
                compileDetail = String.join("; ", steadyCompilation.diagnostics());
            }
        } catch (final RuntimeException failure) {
            trustworthy = false;
            compileDetail = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        } finally {
            try {
                fileOperations.deleteRecursively(stagingDirectory);
            } catch (final IOException | RuntimeException cleanupFailure) {
                trustworthy = false;
                compileDetail = compileDetail.isBlank()
                    ? "Staging cleanup failed."
                    : compileDetail + " Staging cleanup failed.";
            }
        }
        final boolean publishedProvenanceMatches = CompilationProvenance.matches(
            config.sourceRoots(), config.outputDirectory());
        if (trustworthy && ownership.keySet().containsAll(baselineSources)) {
            acceptStartupOwnership(ownership, compilerBaseline, publishedProvenanceMatches, true);
            return;
        }
        if (publishedProvenanceMatches) {
            try {
                final Map<String, byte[]> published = readClassBytes(config.outputDirectory());
                final Map<Path, Set<String>> synthesized = synthesizePublishedOwnership(published.keySet());
                if (synthesized.keySet().containsAll(baselineSources)
                    && publishedNamesAreAttributed(published.keySet(), synthesized)) {
                    LOGGER.log(System.Logger.Level.WARNING,
                        "Startup compiler ownership was incomplete; using published compilation provenance for "
                            + baselineSources.size() + " sources.");
                    acceptStartupOwnership(synthesized, published, true, false);
                    return;
                }
                compileDetail = "Published provenance matched, but synthesized ownership missed "
                    + missingSourceCount(synthesized) + " source(s).";
            } catch (final IOException failure) {
                compileDetail = "Could not read published classes: " + failure.getMessage();
            }
        }
        LOGGER.log(System.Logger.Level.WARNING,
            "Startup class ownership baseline was not established for " + sources.size()
                + " sources. "
                + (compileDetail.isBlank()
                    ? "Compiler ownership was incomplete and published provenance did not match."
                    : compileDetail));
    }

    private void acceptStartupOwnership(
        final Map<Path, Set<String>> ownership,
        final Map<String, byte[]> compilerBaseline,
        final boolean publishedProvenanceMatches,
        final boolean engineCompiled
    ) {
        ownership.forEach((source, names) -> committedSourceOwnership.put(
            source.toAbsolutePath().normalize(), Set.copyOf(names)));
        committedCompilerBytes.putAll(compilerBaseline);
        if (engineCompiled && baselineSources.size() == 1) {
            engineCompiledBaselineOutputs.addAll(compilerBaseline.keySet());
        }
        ownership.forEach((source, names) -> {
            if (isTrustedStartupBaseline(source, names, compilerBaseline, publishedProvenanceMatches)) {
                trustedCompilerBaselineOutputs.addAll(names);
            }
        });
        try {
            final Map<String, byte[]> published = readClassBytes(config.outputDirectory());
            if (publishedProvenanceMatches || compilerBaseline.entrySet().stream().allMatch(entry ->
                sameCompilerSemantics(withoutGroovyCacheFields(entry.getValue()),
                    published.containsKey(entry.getKey()) ? withoutGroovyCacheFields(published.get(entry.getKey())) : null))) {
                committedPublishedBytes.putAll(published);
            }
        } catch (final IOException failure) {
            LOGGER.log(System.Logger.Level.WARNING,
                "Startup published output baseline could not be read; unloaded outputs require complete compilation.");
        }
        compilerBaselineAvailable = true;
    }

    private boolean acceptMatchingPublishedProvenance() {
        if (!CompilationProvenance.matches(config.sourceRoots(), config.outputDirectory())) {
            return false;
        }
        try {
            final Map<String, byte[]> published = readClassBytes(config.outputDirectory());
            final Map<Path, Set<String>> synthesized = synthesizePublishedOwnership(published.keySet());
            if (synthesized.keySet().containsAll(baselineSources)
                && publishedNamesAreAttributed(published.keySet(), synthesized)) {
                LOGGER.log(System.Logger.Level.INFO,
                    "Using published compilation provenance for " + baselineSources.size()
                        + " sources instead of compiling every source at engine startup.");
                acceptStartupOwnership(synthesized, published, true, false);
                return true;
            }
        } catch (final IOException failure) {
            LOGGER.log(System.Logger.Level.WARNING,
                "Published compilation provenance could not be read; compiling a startup ownership baseline.",
                failure);
        }
        return false;
    }

    private Map<Path, Set<String>> synthesizePublishedOwnership(final Set<String> publishedNames) {
        final Map<Path, Set<String>> ownership = new LinkedHashMap<>();
        final Map<String, Set<Path>> ownersByName = new LinkedHashMap<>();
        for (final Path source : baselineSources) {
            final Set<String> owned = new LinkedHashSet<>();
            final String topLevel = topLevelBinaryName(source);
            if (topLevel != null) {
                final String gormImplementation = gormDataServiceImplementationName(topLevel);
                for (final String name : publishedNames) {
                    if (name.equals(topLevel)
                        || name.startsWith(topLevel + "$")
                        || (gormImplementation != null
                            && (name.equals(gormImplementation) || name.startsWith(gormImplementation + "$")))) {
                        owned.add(name);
                    }
                }
            }
            ownership.put(source, owned);
            for (final String name : owned) {
                ownersByName.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(source);
            }
        }
        ownersByName.forEach((name, owners) -> {
            if (owners.size() < 2) {
                return;
            }
            owners.forEach(source -> ownership.get(source).remove(name));
        });
        final Map<Path, Set<String>> snapshot = new LinkedHashMap<>();
        ownership.forEach((source, names) -> snapshot.put(source, Set.copyOf(names)));
        return snapshot;
    }

    private static boolean publishedNamesAreAttributed(
        final Set<String> publishedNames,
        final Map<Path, Set<String>> ownership
    ) {
        final Set<String> attributed = new LinkedHashSet<>();
        ownership.values().forEach(attributed::addAll);
        return publishedNames.stream().allMatch(attributed::contains);
    }

    private static String gormDataServiceImplementationName(final String topLevelName) {
        final int lastDot = topLevelName.lastIndexOf('.');
        final String simpleName = lastDot < 0 ? topLevelName : topLevelName.substring(lastDot + 1);
        if (!simpleName.endsWith("Service")) {
            return null;
        }
        final String packagePrefix = lastDot < 0 ? "" : topLevelName.substring(0, lastDot + 1);
        return packagePrefix + "$" + simpleName + "Implementation";
    }

    private int missingSourceCount(final Map<Path, Set<String>> ownership) {
        int missing = 0;
        for (final Path source : baselineSources) {
            if (!ownership.containsKey(source)) {
                missing++;
            }
        }
        return missing;
    }

    /**
     * Compiles and processes changed source or resource files immediately.
     *
     * @param changedSources source or resource files to process as one atomic reload decision
     * @return a non-null reload outcome
     */
    public ReloadOutcome reloadNow(final List<Path> changedSources) {
        // One reload transaction at a time. Compilation, resource publication, redefinition, and
        // rollback all mutate shared state (the output directory and the runtime resource output),
        // so interleaving a watcher-triggered reload with a manual one can let a rolled-back reload
        // revert bytes a concurrent reload already committed and reported as applied.
        reloadLock.lock();
        try {
            if (closing || closed) {
                throw new IllegalStateException("Reload engine is closed.");
            }
            if (unrecoverable) {
                beginDecision();
                final UnrecoverableOutputException failure = new UnrecoverableOutputException(
                    "Reload engine is unrecoverable because live output may be inconsistent.");
                notifyFailure(ReloadTier.CONTEXT_REBUILD, failure);
                throw failure;
            }
            return reloadExclusively(changedSources);
        } finally {
            reloadLock.unlock();
        }
    }

    private ReloadOutcome reloadExclusively(final List<Path> changedSources) {
        phases.reset();
        final SpeculativeSlot speculative = detachSpeculativeSlot();
        Throwable primary = null;
        try {
            beginDecision();
            publishedContent = PublishedContent.unknown();
            final ReloadOutcome outcome = reloadTransaction(changedSources, System.nanoTime(), true, speculative);
            if (outcome.applied()) {
                commitResourceDigests(changedSources);
            }
            return outcome;
        } catch (final RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            try {
                drainSpeculative(speculative);
                cancelPendingSnapshot();
                finderBaseline = null;
                isolatedBaselines.invalidate();
                publishSpeculativeContext();
            } catch (final RuntimeException | Error cleanupFailure) {
                if (primary == null) {
                    throw cleanupFailure;
                }
                suppress(primary, cleanupFailure);
            }
        }
    }

    private ReloadOutcome reloadTransaction(
        final List<Path> changedSources, final long startedAt, final boolean tryPair
    ) {
        return reloadTransaction(changedSources, startedAt, tryPair, null);
    }

    private ReloadOutcome reloadTransaction(
        final List<Path> changedSources, final long startedAt, final boolean tryPair,
        final SpeculativeSlot speculative
    ) {
        ReloadTier selectedTier = ReloadTier.CONTEXT_REBUILD;
        retiredClasses = Map.of();
        try {
            // A dynamic supplier runs application code, so its failure must be reported and retried too.
            final ClassLoader targetClassLoader = config.resolveTargetClassLoader();
            final List<Path> requestedPaths = copySources(changedSources);
            final List<Path> changedPaths = withoutLinkedSources(requestedPaths);
            if (changedPaths.isEmpty() && !requestedPaths.isEmpty()) {
                final String detail = "Not reloaded, because sources behind a symbolic link or a directory junction "
                    + "are never read: " + requestedPaths;
                notifyFailure(ReloadTier.CONTEXT_REBUILD, new IOException(detail));
                return outcome(ReloadTier.CONTEXT_REBUILD, false, detail, startedAt);
            }
            final List<Path> sources = withPendingDeletions(
                changedPaths.stream().filter(ReloadEngine::isCompilableSource).toList());
            final List<Path> resources = changedPaths.stream().filter(path -> !isCompilableSource(path)).toList();
            if (sources.isEmpty()) {
                drainAllSpeculativeBeforeMutation(speculative);
                final ChangeSet resourceSet = new ChangeSet(resourceChanges(resources));
                selectedTier = classifyResources(resourceSet, resources);
                if (selectedTier != ReloadTier.RESOURCE) {
                    resourceEvictionHandler.ifPresent(ResourceEvictionHandler::discardClassification);
                }
                final ReloadTier classifiedTier = selectedTier;
                rememberClassification(classifiedTier);
                notifySafely(() -> listener.onClassified(resourceSet, classifiedTier));
                notifySafely(() -> listener.onReloadStarted(classifiedTier));
                final ReloadOutcome outcome = switch (selectedTier) {
                    case RESOURCE -> evictResources(resources, startedAt);
                    case CONTEXT_REBUILD -> rebuildResourceContextTransaction(resources, startedAt);
                    case JVM_RESTART -> outcome(
                        ReloadTier.JVM_RESTART,
                        false,
                        "Build or runtime input changed; restart the JVM.",
                        startedAt);
                    case IN_PLACE, IN_PLACE_ENHANCED ->
                        throw new IllegalStateException("Non-code changes cannot use in-place redefinition.");
                };
                notifyResult(selectedTier, outcome);
                return outcome;
            }

            // A deleted source cannot be compiled, but its stale bytecode must not survive: passing it to
            // the compiler fails the whole batch and leaves the removed class registered in the runtime.
            final List<Path> compilableSources = includePendingUnpublished(
                sources.stream().filter(this::sourceExists).toList());
            final GormFinderRedefinition.Pair pair = tryPair && changedPaths.size() == 1
                && decisionEnhancedSupported && contextRebuildHandler.isPresent() && postRedefinitionHandler.isPresent()
                && !pendingFailedBatch && unpublishedFailedSources.isEmpty() && pendingDeletedSources.isEmpty()
                && compilableSources.size() == 1
                ? tryFinderPair(compilableSources, targetClassLoader, speculative) : null;
            if (pair == null) {
                pendingSnapshot = beginSnapshotCompile(compilableSources, targetClassLoader);
            }
            // Name inventory + output stamp scanned fresh after any pair compilation; bytes are read
            // lazily or preloaded in parallel right before full-output ownership verification.
            final PublishedClassBytes previousBytes = PublishedClassBytes.scan(
                config.outputDirectory(), fileOperations::readAllBytes);
            final CapturedCompilation captured = pair == null
                ? consumeOrCompile(compilableSources, targetClassLoader, previousBytes, speculative)
                : pair.preview();
            // Require confirmed completion of every active speculative task before mutation can proceed.
            drainAllSpeculativeBeforeMutation(speculative);
            phases.previewNanos = pair == null ? captured.result().duration().toNanos() : 0;
            CompilationResult compilation = captured.result();
            Map<Path, byte[]> sourceContentSnapshot = captured.sourceSnapshot();
            Duration compileTime = compilation.duration();
            int compiledCount = compilableSources.size();
            int applicationSourceCount = baselineSources.size();
            if (!compilation.success()) {
                final String detail = "Compilation failed; fix the source diagnostics before reloading: "
                    + String.join(System.lineSeparator(), compilation.diagnostics())
                    + compileDetail(compiledCount, applicationSourceCount, compileTime);
                final ReloadOutcome outcome = outcome(ReloadTier.CONTEXT_REBUILD, false, detail, startedAt);
                recordFailure(ReloadTier.CONTEXT_REBUILD, new IllegalStateException(detail), compilableSources);
                return outcome;
            }
            final Set<String> compilationDiagnostics = new LinkedHashSet<>(compilation.diagnostics());
            Map<String, byte[]> currentBytes = compilation.classBytes();
            Map<String, byte[]> compilerBytes = currentBytes;
            Map<Path, Set<String>> currentOwnership = compilation.sourceOwnership();
            List<Path> compilationSourceUniverse = compilableSources;
            List<Path> ownershipSources = Stream.concat(sources.stream(), compilableSources.stream())
                .map(source -> source.toAbsolutePath().normalize())
                .distinct()
                .toList();
            boolean compilerNormalizationComplete = true;
            // Compare this compiler against itself so Gradle/Grails synthetic members in published
            // bytecode are not false structural changes. JVM redefinition still receives currentBytes.
            final Map<String, byte[]> provenCompilerPrevious = new LinkedHashMap<>();
            final Map<String, byte[]> compilerPrevious;
            if (pair == null) {
                compilerPrevious = sameCompilerPreviousBytes(
                    compilableSources, previousBytes, targetClassLoader, provenCompilerPrevious);
            } else {
                provenCompilerPrevious.putAll(publishedBytesFor(
                    compilableSources, committedSourceOwnership, pair.control()));
                compilerPrevious = previousBytes.withOverlay(provenCompilerPrevious);
            }
            final Set<String> compilerHierarchyChanges = new LinkedHashSet<>();
            for (final Map.Entry<String, byte[]> entry : provenCompilerPrevious.entrySet()) {
                final byte[] current = compilerBytes.get(entry.getKey());
                if (current != null && PublishedReferenceIndex.changedHierarchy(entry.getValue(), current)) {
                    compilerHierarchyChanges.add(entry.getKey());
                }
            }
            final long classifyStartedAt = System.nanoTime();
            phases.beforeClassificationNanos = classifyStartedAt - startedAt;
            final boolean retirementAmbiguous = !resolveRetiredClasses(sources);
            OwnershipResolution ownershipResolution = affectedClassNames(
                ownershipSources, compilerPrevious, currentBytes).orAmbiguous(retirementAmbiguous);
            boolean ownershipConflict = hasOwnershipConflict(
                ownershipSources, currentOwnership, previousBytes.keySet());
            Set<String> affectedNames = ownershipResolution.affectedNames();
            final LoadedClassLookup.Snapshot loadedClasses = preparationSnapshot(
                affectedNames, currentBytes, targetClassLoader);
            currentBytes = normalizeGroovyLiveDeclarations(currentBytes, loadedClasses, provenCompilerPrevious);
            final Set<String> missingLiveEvidence = new LinkedHashSet<>();
            final Map<String, byte[]> classificationPrevious = livePreviousBytes(
                affectedNames, compilerPrevious, previousBytes, currentBytes, loadedClasses, missingLiveEvidence);
            List<FileChange> changes = new ArrayList<>(buildChanges(affectedNames, classificationPrevious, currentBytes));
            changes.addAll(resourceChanges(resources));
            ChangeSet changeSet = new ChangeSet(changes);
            Predicate<FileChange> initializersUnchanged = initializersUnchanged(
                provenCompilerPrevious, compilerBytes, previousBytes, targetClassLoader);
            selectedTier = ownershipResolution.ambiguous() || ownershipConflict
                ? ReloadTier.JVM_RESTART
                : atLeastRebuild(!retiredClasses.isEmpty(), classifier.classify(
                        changeSet, initializersUnchanged, classLookup(currentBytes, previousBytes, targetClassLoader)));
            final boolean handlerWillRebuild = contextRebuildHandler
                .map(handler -> handler.requiresRebuild(sources))
                .orElse(false);
            GormCompileScope.Selection gormScope = null;
            if (selectedTier != ReloadTier.JVM_RESTART && !compilerHierarchyChanges.isEmpty()) {
                selectedTier = ReloadTier.CONTEXT_REBUILD;
            }
            final boolean structuralEdit = selectedTier == ReloadTier.CONTEXT_REBUILD
                && (containsModifiedStructuralClass(changeSet) || !compilerHierarchyChanges.isEmpty());
            if (pair != null && !structuralEdit) {
                phases.reset();
                return reloadTransaction(changedSources, startedAt, false);
            }
            if (structuralEdit || !missingLiveEvidence.isEmpty()) {
                final List<Path> allSources = discoverCompilableSources();
                applicationSourceCount = allSources.size();
                final Set<String> structuralNames = new LinkedHashSet<>(structuralNames(changeSet));
                structuralNames.addAll(compilerHierarchyChanges);
                structuralNames.addAll(missingLiveEvidence);
                final PublishedReferenceIndex index = readyReferenceIndex();
                final boolean missingPublishedOutput =
                    !allPublishedOutputsPresent(committedSourceOwnership, previousBytes);
                String gormProfileBlock = null;
                if (selectedTier == ReloadTier.CONTEXT_REBUILD
                    && contextRebuildHandler.isPresent()
                    && missingLiveEvidence.isEmpty()
                    && !ownershipConflict
                    && !missingPublishedOutput
                    && !pendingFailedBatch
                    && sources.stream().allMatch(this::sourceExists)
                    && compilableSources.size() == 1
                    && GormCompileScope.isGormCandidatePath(compilableSources.get(0))) {
                    final long selectStart = System.nanoTime();
                    final GormTransformCertificate.Verifier pass2Verifier = pair != null
                        && pair.loader() == targetClassLoader && pair.certificate() != null
                        ? loaderArg -> loaderArg == targetClassLoader
                            ? pair.certificate() : GormTransformCertificate.capture(loaderArg)
                        : GormTransformCertificate::capture;
                    final Function<Map<Path, byte[]>, Function<Set<String>, Set<Path>>> pass2Imports = snap ->
                        pair != null && pair.index() == index && pair.staticImports() != null
                            && pair.matchesSnapshot(snap)
                            ? pair.staticImports()
                            : indexStaticImportsCached(snap, index);
                    final GormCompileScope.Selection candidate = GormCompileScope.select(
                        new GormCompileScope.Inputs(
                            allSources,
                            compilableSources,
                            committedSourceContent,
                            committedSourceOwnership,
                            currentOwnership,
                            provenCompilerPrevious,
                            publishedBytesFor(compilableSources, committedSourceOwnership, previousBytes),
                            index,
                            targetClassLoader,
                            null,
                            config.sourceRoots()),
                        pass2Verifier, gormSourceCache, pass2Imports);
                    phases.gormSelectNanos += System.nanoTime() - selectStart;
                    if (candidate.certified()) {
                        gormScope = candidate;
                    } else {
                        gormProfileBlock = candidate.block();
                    }
                }
                if (pair != null && !pair.confirmedBy(gormScope)) {
                    // The speculative group was never published. Retry the ordinary isolated path.
                    phases.reset();
                    return reloadTransaction(changedSources, startedAt, false);
                }
                final boolean classRemoved = changeSet.changes().stream()
                    .anyMatch(change -> change.kind() == ChangeKind.DELETED);
                // Only generated-family candidates need the complete-output ownership proof. Ordinary
                // Groovy controller additions retain the proven rebuild-only dependency closure.
                final boolean groovyRebuildOnly = compilableSources.stream().allMatch(ReloadEngine::isGroovySource)
                    && (!decisionEnhancedSupported || !hasEnhancedGeneratedFamily(changeSet, currentOwnership, currentBytes));
                final Map<String, byte[]> shapePrevious = new java.util.HashMap<>();
                for (final String name : structuralNames) {
                    final byte[] sameCompiler = classificationPrevious.get(name);
                    if (sameCompiler != null) {
                        shapePrevious.put(name, sameCompiler);
                    }
                }
                final Map<Path, byte[]> contentAtCompile = sourceContentSnapshot;
                final List<Path> contentChanged = compilableSources.stream()
                    .filter(source -> contentDiffers(source, contentAtCompile))
                    .toList();
                final String fullReason = classRemoved ? "class-removed:" + changeSet.changes().stream()
                    .filter(change -> change.kind() == ChangeKind.DELETED && change.previousBytes() != null)
                    .map(change -> new ClassReader(change.previousBytes()).getClassName()).toList()
                    : !missingLiveEvidence.isEmpty() ? "missing-live-evidence:" + missingLiveEvidence
                    : missingPublishedOutput ? "missing-published-output" : null;
                phases.scopeReason = fullReason == null ? "subset" : fullReason;
                if (gormProfileBlock != null) {
                    phases.scopeReason += ":" + gormProfileBlock;
                }
                final String certificationBlock = gormProfileBlock;
                final List<Path> selectedSources = gormScope != null ? gormScope.sources()
                    : fullReason != null ? allSources : withUnpublishedFailures(
                    selectStructuralSources(
                        allSources, contentChanged.isEmpty() ? compilableSources : contentChanged,
                        structuralNames, currentBytes, shapePrevious, provenCompilerPrevious,
                        currentOwnership, committedSourceOwnership, index, handlerWillRebuild || groovyRebuildOnly,
                        groovyRebuildOnly && contextRebuildHandler.isPresent() ? committedSourceContent : Map.of(),
                        reason -> phases.scopeReason = reason
                            + (certificationBlock == null ? "" : ":" + certificationBlock),
                        config.sourceRoots()),
                    allSources);
                if (gormScope != null) {
                    phases.scopeReason = "certified-gorm-rebuild:" + gormScope.editKind().code() + ":"
                        + selectedSources.stream().map(path -> path.getFileName().toString()).toList();
                }
                final long structuralStart = System.nanoTime();
                final StructuralCompilation structural = gormScope != null
                    ? compileWithFallback(selectedSources, allSources, paths ->
                        pair != null && pair.predicted().sources().equals(paths)
                            ? pair.edited() : compileCaptured(paths, targetClassLoader))
                    : compileStructuralSources(
                    selectedSources, compilableSources, allSources, targetClassLoader, index, structuralNames,
                    shapePrevious, provenCompilerPrevious, previousBytes, currentOwnership, committedSourceOwnership, compilation,
                    contentAtCompile, loadedClasses, missingLiveEvidence);
                if (gormScope != null) {
                    phases.gormCompileNanos = pair == null ? System.nanoTime() - structuralStart
                        : pair.edited().result().duration().toNanos();
                }
                compilation = structural.result();
                final List<Path> compilationSources = structural.sources();
                if (gormScope != null && !sameSources(compilationSources, gormScope.sources())) {
                    gormScope = null;
                    phases.scopeReason = "full-after-gorm-subset-failure";
                }
                // Report the authoritative compilation, not its discarded shape-preview compile.
                compileTime = compilation.duration();
                compiledCount = compilationSources.size();
                sourceContentSnapshot = structural.sourceSnapshot();
                if (!compilation.success()) {
                    final String detail = "Complete application compilation failed; no structural change was applied: "
                        + String.join(System.lineSeparator(), compilation.diagnostics())
                        + compileDetail(compiledCount, applicationSourceCount, compileTime);
                    final ReloadOutcome outcome = outcome(ReloadTier.CONTEXT_REBUILD, false, detail, startedAt);
                    recordFailure(ReloadTier.CONTEXT_REBUILD, new IllegalStateException(detail), compilationSources);
                    return outcome;
                } else {
                    compilationDiagnostics.addAll(compilation.diagnostics());
                    compilerBytes = compilation.classBytes();
                    currentOwnership = compilation.sourceOwnership();
                    if (gormScope != null) {
                        final long validateStart = System.nanoTime();
                        GormCompileScope.validate(
                            gormScope,
                            currentOwnership,
                            compilerBytes,
                            committedSourceOwnership,
                            provenCompilerPrevious,
                            publishedBytesFor(gormScope.sources(), committedSourceOwnership, previousBytes),
                            targetClassLoader);
                        phases.gormValidateNanos = System.nanoTime() - validateStart;
                    }
                    compilationSourceUniverse = compilationSources;
                    final List<Path> publicationRequested = contentChanged.isEmpty()
                        ? compilableSources
                        : contentChanged;
                    final Set<Path> changedCompilationSources = changedCompilationSources(
                        compilationSources, publicationRequested, sourceContentSnapshot);
                    ownershipSources = Stream.concat(
                        Stream.concat(
                            sources.stream().filter(source -> !sourceExists(source)),
                            publicationRequested.stream()),
                        compilationSources.stream())
                        .map(source -> source.toAbsolutePath().normalize())
                        .distinct()
                        .toList();
                    final Map<String, byte[]> callerControl = gormScope != null && decisionEnhancedSupported
                        && gormScope.editKind() == GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD
                        && changedCompilationSources.equals(Set.of(gormScope.changed()))
                        ? (pair == null ? finderCallerControl(gormScope, targetClassLoader) : pair.control()) : Map.of();
                    final CompilerNormalization normalization = normalizeUnchangedSourceOutputs(
                        compilerBytes, currentOwnership, previousBytes, changedCompilationSources, callerControl);
                    currentBytes = normalizeGroovyLiveDeclarations(
                        normalization.classBytes(), loadedClasses, provenCompilerPrevious);
                    compilerNormalizationComplete = normalization.complete();
                    ownershipResolution = affectedClassNames(ownershipSources, previousBytes, currentBytes)
                        .orAmbiguous(retirementAmbiguous);
                    ownershipConflict = hasOwnershipConflict(
                        ownershipSources, currentOwnership, previousBytes.keySet());
                    affectedNames = ownershipResolution.affectedNames();
                    changes = new ArrayList<>(buildChanges(affectedNames,
                        livePreviousBytes(affectedNames, previousBytes, previousBytes, currentBytes, loadedClasses,
                            missingLiveEvidence), currentBytes));
                    changes.addAll(resourceChanges(resources));
                    changeSet = new ChangeSet(changes);
                    initializersUnchanged = initializersUnchanged(
                provenCompilerPrevious, compilerBytes, previousBytes, targetClassLoader);
                    selectedTier = ownershipResolution.ambiguous() || ownershipConflict
                        ? ReloadTier.JVM_RESTART
                        : atLeastRebuild(!retiredClasses.isEmpty(), classifier.classify(
                        changeSet, initializersUnchanged, classLookup(currentBytes, previousBytes, targetClassLoader)));
                }
            }
            final List<Path> lifecycleSources = affectedSources(ownershipSources, affectedNames, currentOwnership);
            // Recompiling a referencer does not by itself make it a framework edit. It does when
            // the source text changed or its normalized class output changed, for example because
            // an unchanged domain rebound to a new overload.
            final Map<Path, byte[]> frameworkSnapshot = sourceContentSnapshot;
            final Map<Path, Set<String>> frameworkOwnership = currentOwnership;
            final Map<String, byte[]> frameworkBytes = currentBytes;
            final Map<String, byte[]> frameworkPrevious = livePreviousBytes(
                affectedNames, previousBytes, previousBytes, currentBytes, loadedClasses, missingLiveEvidence);
            missingLiveEvidence.forEach(frameworkPrevious::remove);
            final List<Path> presentedSources = lifecycleSources.stream()
                .filter(source -> presentedToFramework(
                    source, frameworkSnapshot, frameworkOwnership, frameworkBytes, frameworkPrevious))
                .toList();
            final List<Path> notificationSources = notificationSources(
                lifecycleSources, frameworkSnapshot, frameworkOwnership, frameworkBytes, frameworkPrevious);
            final List<Path> lifecycleChangedPaths = Stream.concat(presentedSources.stream(), resources.stream())
                .distinct()
                .toList();
            final boolean handlerRequiresRebuild = selectedTier != ReloadTier.JVM_RESTART
                && contextRebuildHandler.map(handler -> handler.requiresRebuild(presentedSources)).orElse(false);
            if ((handlerRequiresRebuild || !missingLiveEvidence.isEmpty() || !compilerHierarchyChanges.isEmpty()
                    || gormScope != null)
                && selectedTier != ReloadTier.JVM_RESTART) {
                selectedTier = ReloadTier.CONTEXT_REBUILD;
            }
            if (gormScope != null) {
                final long verifyStart = System.nanoTime();
                verifyGormPrePublication(gormScope, sourceContentSnapshot, config.sourceRoots(),
                    targetClassLoader, GormTransformCertificate::capture);
                phases.gormVerifyNanos = System.nanoTime() - verifyStart;
            }
            final ReloadTier classifiedTier = selectedTier;
            final ChangeSet classifiedChangeSet = changeSet;
            final List<Path> classifiedCompilationSources = compilationSourceUniverse;
            final List<Path> classifiedLifecycleSources = lifecycleSources;
            final Map<String, byte[]> classifiedCompilerBytes = compilerBytes;
            final Map<Path, byte[]> classifiedSourceContent = Map.copyOf(sourceContentSnapshot);
            final boolean classifiedCompilerNormalizationComplete = compilerNormalizationComplete;
            phases.classifyNanos = System.nanoTime() - classifyStartedAt;
            rememberClassification(classifiedTier);
            notifySafely(() -> listener.onClassified(classifiedChangeSet, classifiedTier));
            notifySafely(() -> listener.onReloadStarted(classifiedTier));

            // Publication replaces these files, so their rollback bytes must be read before any mutation.
            final long preloadStarted = System.nanoTime();
            previousBytes.preload(affectedNames);
            phases.preloadNanos = System.nanoTime() - preloadStarted;
            final long companionsStarted = System.nanoTime();
            final Set<String> retainedCompanions = selectedTier == ReloadTier.IN_PLACE
                && postRedefinitionHandler.isPresent() && classifiedCompilationSources.size() == 1
                && isGroovySource(classifiedCompilationSources.getFirst())
                && resources.isEmpty() && !ownershipConflict && !ownershipResolution.ambiguous()
                && compilerNormalizationComplete && missingLiveEvidence.isEmpty()
                ? verifiedCompanions(provenCompilerPrevious, compilerBytes, currentBytes, affectedNames,
                    previousBytes, loadedClasses) : Set.of();
            if (!retainedCompanions.isEmpty()) {
                currentBytes = new LinkedHashMap<>(currentBytes);
                for (final String name : retainedCompanions) {
                    currentBytes.put(name, committedPublishedBytes.get(name));
                }
            }
            phases.companionsNanos = System.nanoTime() - companionsStarted;
            ReloadOutcome outcome;
            // A bounded finder compilation can prove *all* published names from the frozen
            // application and the replacement family. Other GORM edits remain rebuild-only.
            // Re-verify the output stamp and preload all class files fresh right before authorization
            // so any external write, add, or delete during compilation or selection fails closed.
            final long ownershipStarted = System.nanoTime();
            final boolean finderCandidate = gormScope != null
                && decisionEnhancedSupported && selectedTier == ReloadTier.CONTEXT_REBUILD
                && resources.isEmpty() && postRedefinitionHandler.isPresent()
                && missingLiveEvidence.isEmpty() && classifiedCompilerNormalizationComplete
                && !handlerRequiresRebuild && !ownershipConflict && !ownershipResolution.ambiguous();
            final Optional<Map<Path, Set<String>>> finderOwnership;
            if (finderCandidate) {
                final PublishedClassBytes freshDisk = PublishedClassBytes.scan(
                    config.outputDirectory(), fileOperations::readAllBytes);
                if (freshDisk.outputStamp().equals(previousBytes.outputStamp())) {
                    freshDisk.preloadAll();
                    finderOwnership = GormFinderRedefinition.verifiedOwnership(gormScope, presentedSources,
                        committedSourceOwnership, currentOwnership, committedPublishedBytes, freshDisk,
                        trustedCompilerBaselineOutputs);
                } else {
                    finderOwnership = Optional.empty();
                }
            } else {
                finderOwnership = Optional.empty();
            }
            final boolean finder = finderOwnership.isPresent() && gormScope.statelessService();
            final Optional<List<EnhancedRedefinitionRequest.ClassChange>> enhancedChanges =
                (gormScope == null || finder) && selectedTier == ReloadTier.CONTEXT_REBUILD && missingLiveEvidence.isEmpty()
                        && compilerHierarchyChanges.isEmpty()
                    ? enhancedRedefinitionChanges(
                        classifiedChangeSet, classifiedCompilationSources, finderOwnership.orElse(currentOwnership),
                        previousBytes.keySet(), initializersUnchanged,
                        classLookup(currentBytes, previousBytes, targetClassLoader))
                        .filter(ignored -> classifiedCompilerNormalizationComplete)
                    : Optional.empty();
            final Optional<EnhancedRedefinitionRequest> enhancedRequest = enhancedChanges
                .map(classChanges -> withLoadedClasses(classChanges, loadedClasses))
                .filter(changesWithLoadedClasses -> changesWithLoadedClasses.stream()
                    .filter(change -> change.delta().structural())
                    .allMatch(change -> change.loadedClass().isPresent()))
                .map(changesWithLoadedClasses -> new EnhancedRedefinitionRequest(
                    classifiedTier,
                    classifiedLifecycleSources,
                    changesWithLoadedClasses,
                    enhancedGeneratedOutputChanges(classifiedChangeSet, frameworkOwnership), finder));
            // Policy approval can retain the active class family until its refresh callback.
            // Complete all finder preconditions before asking for that approval.
            final boolean closuresReady = !finder || enhancedRequest.isEmpty()
                || GormFinderRedefinition.prepareClosures(enhancedRequest.orElseThrow(), targetClassLoader,
                    previousBytes, liveClassBytes::rollbackBytes);
            if (gormScope != null) {
                phases.gormOwnershipNanos = System.nanoTime() - ownershipStarted;
            }
            rememberEnhancedGate(classifiedTier, closuresReady ? enhancedRequest : Optional.empty());
            final boolean enhancedAllowed = decisionPolicyAllowed && !handlerRequiresRebuild
                && missingLiveEvidence.isEmpty() && (gormScope == null || finder && closuresReady);
            // For a proven finder, unchanged caller classes whose normalized bytes match disk
            // can bypass temp/backup/move churn while ClassPublication.prepare still re-verifies
            // their live files byte-for-byte on disk.
            final Set<String> publicationRetained;
            if (enhancedAllowed && finder && classifiedCompilerNormalizationComplete) {
                final Set<String> changedOwnerNames = currentOwnership.getOrDefault(gormScope.changed(), Set.of());
                final Set<String> unchangedCallers = new LinkedHashSet<>();
                for (final String name : affectedNames) {
                    if (changedOwnerNames.contains(name)) {
                        continue;
                    }
                    final byte[] candidateBytes = currentBytes.get(name);
                    final byte[] committedBytes = committedPublishedBytes.get(name);
                    if (candidateBytes != null && committedBytes != null
                        && Arrays.equals(candidateBytes, committedBytes)
                        && Arrays.equals(candidateBytes, previousBytes.get(name))
                        && Files.isRegularFile(classFile(name), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        unchangedCallers.add(name);
                    }
                }
                publicationRetained = Set.copyOf(unchangedCallers);
            } else {
                publicationRetained = retainedCompanions;
            }
            final Set<String> publishedNames = publishedNames(affectedNames, ownershipSources, currentBytes);
            final ClassPublication publication = new ClassPublication(currentBytes, publishedNames, publicationRetained);
            if (gormScope != null && gormScope.editKind() == GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD) {
                phases.scopeReason += !finder ? ":finder-unproven:presented="
                    + presentedSources.stream().map(Path::getFileName).toList() : !closuresReady
                    ? ":finder-closures" : !decisionPolicyAllowed ? ":finder-" + decisionDenyReason : ":finder-approved";
            }
            final Set<String> requestedClassNames = sources.stream().map(this::topLevelBinaryName)
                .filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
            if (enhancedAllowed) {
                selectedTier = ReloadTier.IN_PLACE_ENHANCED;
                outcome = applyInPlaceTransaction(
                    publication,
                    currentBytes, Map.of(), Map.of(),
                    affectedNames,
                    presentedSources,
                    resources,
                    currentOwnership,
                    currentBytes.keySet(),
                    ReloadTier.IN_PLACE_ENHANCED,
                    startedAt,
                    targetClassLoader,
                    loadedClasses,
                    requestedClassNames, Set.of(),
                    enhancedRequest);
            } else if (selectedTier == ReloadTier.CONTEXT_REBUILD) {
                if (contextRebuildHandler.isEmpty()) {
                    outcome = missingLiveEvidence.isEmpty()
                        ? containsOnlyInitializerChanges(changeSet, initializersUnchanged,
                            classLookup(currentBytes, previousBytes, targetClassLoader))
                            ? outcome(ReloadTier.CONTEXT_REBUILD, false,
                                "Class initializer or constructor change detected; rebuild the application context.",
                                startedAt)
                            : rebuildContext(lifecycleChangedPaths, startedAt)
                        : outcome(ReloadTier.CONTEXT_REBUILD, false,
                            "Affected class lacks proven prior bytes; rebuild the application context: "
                                + String.join(", ", missingLiveEvidence), startedAt);
                } else {
                    outcome = rebuildContextTransaction(lifecycleChangedPaths, resources, publication, startedAt);
                }
            } else {
                // Java has no Groovy compiler snapshot. For one Java source compare the complete
                // output family against JVM-observed bytes and verified unloaded companions.
                final Map<String, byte[]> frameworkBaseline = classifiedCompilationSources.size() == 1
                    && isJavaSource(classifiedCompilationSources.getFirst()) && missingLiveEvidence.isEmpty()
                    ? frameworkPrevious : provenCompilerPrevious;
                outcome = switch (selectedTier) {
                    case RESOURCE -> evictResources(resources, startedAt);
                    case IN_PLACE -> applyInPlaceTransaction(
                        publication,
                        currentBytes, frameworkBaseline, compilerBytes,
                        affectedNames,
                        notificationSources,
                        resources,
                        currentOwnership,
                        currentBytes.keySet(),
                        ReloadTier.IN_PLACE,
                        startedAt,
                        targetClassLoader,
                        loadedClasses,
                        requestedClassNames, retainedCompanions,
                        Optional.empty());
                    case JVM_RESTART -> outcome(
                        ReloadTier.JVM_RESTART,
                        false,
                        ownershipResolution.ambiguous() || ownershipConflict
                            ? "Class ownership is ambiguous; restart the JVM without deleting live class output."
                            : "Build or runtime input changed; restart the JVM.",
                        startedAt);
                    case CONTEXT_REBUILD, IN_PLACE_ENHANCED ->
                        throw new IllegalStateException("Unexpected reload tier: " + selectedTier);
                };
            }
            if (outcome.applied()) {
                if (!publication.completed()) {
                    if (!publication.published()) {
                        publication.publish();
                    }
                    publication.commit();
                }
                commitCompilerBaseline(classifiedLifecycleSources, currentOwnership, classifiedCompilerBytes,
                    classifiedCompilationSources.size() == 1);
                publishedNames.forEach(committedPublishedBytes::remove);
                committedPublishedBytes.putAll(currentBytes);
                commitOwnership(
                    classifiedLifecycleSources, currentOwnership, currentBytes.keySet(), classifiedSourceContent);
                commitSourceContent(classifiedLifecycleSources, classifiedSourceContent);
                commitRecoveredFailures(classifiedSourceContent);
                sources.stream().map(source -> source.toAbsolutePath().normalize())
                    .filter(source -> !classifiedSourceContent.containsKey(source))
                    .forEach(pendingDeletedSources::remove);
            } else if (publication.published()) {
                publication.rollback();
                rememberUnpublishedFailures(sources);
            } else {
                rememberUnpublishedFailures(sources);
            }
            final int total = applicationSourceCount > 0 ? applicationSourceCount : baselineSources.size();
            outcome = new ReloadOutcome(outcome.tier(), outcome.applied(),
                outcome.detail() + startupEvidenceDetail(missingLiveEvidence) + phases.detail()
                    + compileDetail(compiledCount, total, compileTime),
                outcome.duration());
            if (!compilationDiagnostics.isEmpty()) {
                outcome = new ReloadOutcome(outcome.tier(), outcome.applied(),
                    outcome.detail() + " Compilation diagnostics: " + String.join("; ", compilationDiagnostics),
                    outcome.duration());
            }
            notifyResult(selectedTier, outcome);
            // After the result is reported, so a body reload is not charged for refreshing the index.
            if (outcome.applied() && publication.published()) {
                refreshReferenceIndex(affectedNames);
            }
            return outcome;
        } catch (final UnrecoverableOutputException exception) {
            final ReloadTier failedTier = selectedTier;
            runFailureSteps(exception, List.of(() -> notifyFailure(failedTier, exception)));
            throw exception;
        } catch (final IOException | RuntimeException exception) {
            final String message = exception.getMessage() == null
                ? exception.getClass().getSimpleName()
                : exception.getMessage();
            final ReloadOutcome outcome = outcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "Reload pipeline failed and escalated to CONTEXT_REBUILD: " + message,
                startedAt);
            recordFailure(selectedTier, exception, changedSources);
            return outcome;
        } catch (final Error error) {
            // Application code and framework adapters run inside the transaction. Without this, a
            // LinkageError would leave no failure event, and the edit would be lost until saved again.
            if (isFatalError(error)) {
                recordFailure(selectedTier, error, changedSources);
                throw error;
            }
            final ReloadOutcome outcome = outcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "Reload pipeline failed and escalated to CONTEXT_REBUILD: " + describe(error),
                startedAt);
            recordFailure(selectedTier, error, changedSources);
            return outcome;
        }
    }

    /**
     * Explains a reload that could not be done in place because the agent has no evidence for a class.
     *
     * <p>When the agent distrusts the whole startup, no class ever has evidence, and every edit of one
     * rebuilds the context. The agent says why only once, on the error stream at startup, where it is
     * easily missed. So each such result repeats it.</p>
     *
     * @param missingLiveEvidence classes of this reload without evidence
     * @return a sentence for the detail of the result, or an empty string
     */
    static String startupEvidenceDetail(final Set<String> missingLiveEvidence) {
        if (missingLiveEvidence.isEmpty()) {
            return "";
        }
        return com.triumphinteractive.reload.agent.TriumphAgent.startupEvidenceBlocker()
            .map(reason -> " In-place reloading is off for this JVM, so " + String.join(", ", missingLiveEvidence)
                + " could not be reloaded in place: " + reason + ".")
            .orElse("");
    }

    /**
     * Whether the JVM itself is failing, so no handler may turn this into an ordinary reload result.
     */
    static boolean isFatalError(final Throwable failure) {
        return FatalErrors.isFatal(failure);
    }

    private static void rethrowFatal(final Throwable failure) {
        FatalErrors.rethrow(failure);
    }

    /** Throws a failure that only declares {@link IOException} or is unchecked. */
    private static void throwPrimary(final Throwable failure) throws IOException {
        if (failure instanceof IOException exception) {
            throw exception;
        }
        if (failure instanceof RuntimeException exception) {
            throw exception;
        }
        throw (Error) failure;
    }

    private static void suppress(final Throwable primary, final Throwable secondary) {
        if (secondary != primary) {
            primary.addSuppressed(secondary);
        }
    }

    /**
     * Remembers the failed sources, then tells listeners. Neither step may prevent the other, and the
     * failure that stopped the reload stays the primary one.
     */
    private void recordFailure(final ReloadTier tier, final Throwable failure, final List<Path> sources) {
        runFailureSteps(failure, List.of(
            () -> rememberUnpublishedFailures(sources), () -> notifyFailure(tier, failure)));
    }

    /** Runs every step. A fatal error in a step replaces an ordinary failure, but is never swallowed. */
    private static void runFailureSteps(final Throwable failure, final List<Runnable> steps) {
        Error fatal = isFatalError(failure) ? (Error) failure : null;
        for (final Runnable step : steps) {
            try {
                step.run();
            } catch (final RuntimeException | Error secondary) {
                if (fatal == null && isFatalError(secondary)) {
                    fatal = (Error) secondary;
                    suppress(fatal, failure);
                } else {
                    suppress(fatal == null ? failure : fatal, secondary);
                }
            }
        }
        if (fatal != null && fatal != failure) {
            throw fatal;
        }
    }

    // Gradle and the incremental Groovy compiler can emit different member order and debug data.
    // Keep the original published representation of identical companion outputs. This also avoids
    // forcing an unchanged enclosing class into a closure redefinition. Subclasses still participate
    // in JVM redefinition because enhanced VMs may retransform them while changing the superclass.
    private Set<String> verifiedCompanions(
        final Map<String, byte[]> before, final Map<String, byte[]> after, final Map<String, byte[]> normalized,
        final Set<String> affected, final Map<String, byte[]> disk, final LoadedClassLookup.Snapshot loaded
    ) {
        if (after.size() < 2 || !before.keySet().equals(affected) || !after.keySet().equals(affected)
            || !normalized.keySet().equals(affected)) {
            return Set.of();
        }
        final Set<String> retained = new LinkedHashSet<>();
        String changed = null;
        for (final String name : affected) {
            if (!Arrays.equals(before.get(name), after.get(name))) {
                if (changed != null || loaded.find(name).isEmpty()) {
                    return Set.of();
                }
                changed = name;
                continue;
            }
            final byte[] published = committedPublishedBytes.get(name);
            final Optional<Class<?>> type = loaded.find(name);
            if (published == null || !Arrays.equals(published, disk.get(name))
                || type.isPresent() && !Arrays.equals(published, liveClassBytes.rollbackBytes(type.orElseThrow()))) {
                return Set.of();
            }
            retained.add(name);
        }
        return changed == null ? Set.of() : retained;
    }

    private static PostRedefinitionHandler.RedefinitionScope openFrameworkScope(
        final PostRedefinitionHandler handler, final List<Path> sources, final RedefinitionPlan plan,
        final Map<String, byte[]> before, final Map<String, byte[]> after,
        final Optional<EnhancedRedefinitionRequest> enhancedRequest
    ) {
        if (enhancedRequest.isPresent() && enhancedRequest.orElseThrow().statelessGormFinder()) {
            return handler.beforeFinderRedefinition(sources, enhancedRequest.orElseThrow());
        }
        final Map<Class<?>, byte[]> forward = plan.forwardReplacements();
        if (sources.size() == 1 && (forward.size() == 1 || forward.size() == 2)
            && !before.isEmpty() && before.keySet().equals(after.keySet())) {
            final List<String> changes = after.keySet().stream()
                .filter(name -> !Arrays.equals(before.get(name), after.get(name))).limit(2).toList();
            if (changes.size() == 1) {
                final String name = changes.getFirst();
                for (final Class<?> owner : forward.keySet()) {
                    if (name.equals(owner.getName())) {
                        if (forward.size() == 2) {
                            final Class<?> companion = forward.keySet().stream().filter(type -> type != owner)
                                .findFirst().orElseThrow();
                            if (companion.getSuperclass() != owner || !before.containsKey(companion.getName())
                                || !Arrays.equals(forward.get(companion), plan.previousReplacements().get(companion))) {
                                break;
                            }
                            return handler.beforeBodyRedefinition(sources, owner, before.get(name).clone(),
                                after.get(name).clone(), companion);
                        }
                        return handler.beforeBodyRedefinition(sources, owner,
                            before.get(name).clone(), after.get(name).clone());
                    }
                }
            }
        }
        return handler.beforeRedefinition(sources);
    }

    private ReloadOutcome applyInPlaceTransaction(
        final ClassPublication publication,
        final Map<String, byte[]> currentBytes,
        final Map<String, byte[]> compilerBefore,
        final Map<String, byte[]> compilerAfter,
        final Set<String> affectedNames,
        final List<Path> sources,
        final List<Path> resources,
        final Map<Path, Set<String>> currentOwnership,
        final Set<String> currentNames,
        final ReloadTier successTier,
        final long startedAt,
        final ClassLoader targetClassLoader,
        final LoadedClassLookup.Snapshot loadedClasses,
        final Set<String> requestedClassNames, final Set<String> retainedCompanions,
        final Optional<EnhancedRedefinitionRequest> enhancedRequest
    ) throws IOException {
        final long preparing = System.nanoTime();
        final RedefinitionPreparation preparation = prepareRedefinition(
            currentBytes, affectedNames, startedAt, loadedClasses, requestedClassNames, retainedCompanions);
        if (preparation.failure() != null) {
            return preparation.failure();
        }
        final long publishing = System.nanoTime();
        phases.prepareNanos = publishing - preparing;
        publication.publish();
        phases.publicationNanos = System.nanoTime() - publishing;
        RedefinitionPlan plan = Objects.requireNonNull(preparation.plan(), "initial redefinition plan");
        boolean jvmPossiblyMutated = false;
        boolean enhancedMutated = false;
        boolean frameworkRefreshAttempted = false;
        final boolean[] contextRebuildRequested = {false};
        final Map<Path, Set<String>> ownershipBefore = copyOwnership(committedSourceOwnership);
        PostRedefinitionHandler.RedefinitionScope frameworkScope = null;
        String postMutationVeto = null;
        frameworkTransaction: try {
            final long opening = System.nanoTime();
            frameworkScope = postRedefinitionHandler
                .map(handler -> Objects.requireNonNull(openFrameworkScope(handler, sources,
                    preparation.plan(), compilerBefore, compilerAfter, enhancedRequest), "framework redefinition scope"))
                .orElseGet(() -> () -> { });
            final long checking = System.nanoTime();
            phases.frameworkScopeNanos = checking - opening;
            final RedefinitionPreparation rechecked = recheckRedefinition(
                preparation, currentBytes, startedAt, targetClassLoader);
            if (rechecked.failure() != null) {
                publication.rollback();
                return rechecked.failure();
            }
            plan = Objects.requireNonNull(rechecked.plan(), "redefinition plan");
            final boolean redefinitionAttempted = !plan.forwardReplacements().isEmpty();
            lastMutationAttempted = redefinitionAttempted;
            jvmPossiblyMutated = redefinitionAttempted;
            final long redefineStartedAt = System.nanoTime();
            phases.recheckNanos = redefineStartedAt - checking;
            phases.beforeRedefinitionNanos = redefineStartedAt - startedAt;
            ReloadOutcome outcome = redefinitionAttempted
                ? redefine(plan.forwardReplacements(), plan.invalidationEpochs(), successTier, startedAt)
                : outcome(
                    successTier,
                    true,
                    "Published changed class bytes; no affected classes are currently loaded.",
                    startedAt);
            phases.redefineNanos += System.nanoTime() - redefineStartedAt;
            final boolean runtimeChanged = redefinitionAttempted && outcome.applied();
            enhancedMutated = runtimeChanged && successTier == ReloadTier.IN_PLACE_ENHANCED;
            if (!com.triumphinteractive.reload.agent.DefinedClassBytes.epochsMatch(plan.invalidationEpochs())) {
                break frameworkTransaction;
            }
            if (outcome.applied()) {
                frameworkRefreshAttempted = postRedefinitionHandler.isPresent();
                outcome = applyPostRedefinition(sources, runtimeChanged, outcome, startedAt,
                    enhancedRequest, List.copyOf(plan.forwardReplacements().keySet()), contextRebuildRequested);
                if (contextRebuildRequested[0]) {
                    break frameworkTransaction;
                }
                if (!com.triumphinteractive.reload.agent.DefinedClassBytes.epochsMatch(plan.invalidationEpochs())) {
                    break frameworkTransaction;
                }
                if (runtimeChanged && successTier == ReloadTier.IN_PLACE_ENHANCED && !outcome.applied()) {
                    markUnrecoverable(
                        "Enhanced redefinition succeeded but framework refresh failed. Added or changed field state "
                            + "cannot be restored by redefining old class bytes; restart the JVM.",
                        new IllegalStateException(outcome.detail()));
                }
            }
            if (outcome.applied()) {
                outcome = applyResourcesAfterRedefinition(resources, outcome, startedAt);
                if (runtimeChanged && successTier == ReloadTier.IN_PLACE_ENHANCED && !outcome.applied()) {
                    markUnrecoverable(
                        "Enhanced redefinition succeeded but resource application failed. Added or changed field "
                            + "state cannot be restored by redefining old class bytes; restart the JVM.",
                        new IllegalStateException(outcome.detail()));
                }
            }
            if (enhancedMutated && !postMutationPolicyAllows(enhancedRequest.orElseThrow())) {
                postMutationVeto = "Enhanced redefinition post-mutation policy vetoed cached framework state.";
                break frameworkTransaction;
            }
            if (com.triumphinteractive.reload.agent.DefinedClassBytes.commitBatch(
                outcome.applied() ? plan.forwardReplacements() : Map.of(), plan.invalidationEpochs())
                == com.triumphinteractive.reload.agent.DefinedClassBytes.CommitStatus.INVALIDATED) {
                break frameworkTransaction;
            }
            if (!outcome.applied()) {
                rollbackInPlace(publication, runtimeChanged, plan, successTier, startedAt);
                return reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted, outcome, startedAt);
            }
            publication.commit();
            return outcome;
        } catch (final UnrecoverableOutputException failure) {
            throw failure;
        } catch (final Throwable failure) {
            committedSourceOwnership.clear();
            committedSourceOwnership.putAll(ownershipBefore);
            if (isFatalError(failure)) {
                try {
                    abandonInPlace(publication, plan, sources, successTier, startedAt, failure,
                        jvmPossiblyMutated, enhancedMutated, frameworkRefreshAttempted);
                } catch (final Throwable cleanupFailure) {
                    suppress(failure, cleanupFailure);
                }
                try {
                    if (frameworkScope != null) {
                        frameworkScope.close();
                    }
                } catch (final Throwable cleanupFailure) {
                    suppress(failure, cleanupFailure);
                } finally {
                    frameworkScope = null;
                }
                throw (Error) failure;
            }
            if (jvmPossiblyMutated
                && !com.triumphinteractive.reload.agent.DefinedClassBytes.epochsMatch(plan.invalidationEpochs())) {
                break frameworkTransaction;
            }
            if (enhancedMutated) {
                markUnrecoverable(
                    "Enhanced redefinition succeeded but a later reload phase failed. Added or changed field state "
                        + "cannot be restored by redefining old class bytes; restart the JVM.",
                    failure);
            }
            rollbackThrownPostPublicationFailure(
                publication, jvmPossiblyMutated, plan, successTier, startedAt, failure);
            final ReloadOutcome reconciled = reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted,
                outcome(ReloadTier.CONTEXT_REBUILD, false, describe(failure), startedAt), startedAt);
            if (reconciled.tier() == ReloadTier.JVM_RESTART) {
                return reconciled;
            }
            throw new IllegalStateException("Post-publication reload phase failed: " + failure.getMessage(), failure);
        } finally {
            if (frameworkScope != null) {
                frameworkScope.close();
            }
        }
        if (contextRebuildRequested[0]) {
            return rebuildRequestedContext(publication, plan, sources, resources, startedAt, enhancedMutated,
                frameworkRefreshAttempted);
        }
        if (postMutationVeto != null) {
            return recoverMutationByContextReplacement(publication, plan, sources, resources, startedAt, postMutationVeto);
        }
        return recoverForeignInvalidation(publication, plan, sources, resources, startedAt);
    }

    /** Undoes an in-place reload that a fatal error stopped, or stops the engine where undo is impossible. */
    private void abandonInPlace(
        final ClassPublication publication,
        final RedefinitionPlan plan,
        final List<Path> sources,
        final ReloadTier successTier,
        final long startedAt,
        final Throwable failure,
        final boolean jvmPossiblyMutated,
        final boolean enhancedMutated,
        final boolean frameworkRefreshAttempted
    ) throws IOException {
        if (enhancedMutated || jvmPossiblyMutated
            && !com.triumphinteractive.reload.agent.DefinedClassBytes.epochsMatch(plan.invalidationEpochs())) {
            stopAfterTerminalFailure();
            publication.rollback();
            return;
        }
        rollbackThrownPostPublicationFailure(publication, jvmPossiblyMutated, plan, successTier, startedAt, failure);
        reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted,
            outcome(ReloadTier.CONTEXT_REBUILD, false, describe(failure), startedAt), startedAt);
    }

    private ReloadOutcome rebuildRequestedContext(
        final ClassPublication publication,
        final RedefinitionPlan plan,
        final List<Path> sources,
        final List<Path> resources,
        final long startedAt,
        final boolean enhancedMutated,
        final boolean frameworkRefreshAttempted
    ) throws IOException {
        if (contextRebuildHandler.isEmpty()) {
            if (enhancedMutated) {
                markUnrecoverable(
                    "Enhanced redefinition succeeded but context replacement is unavailable. Added or changed field "
                        + "state cannot be restored by redefining old class bytes; restart the JVM.",
                    new IllegalStateException("no context rebuild handler"));
            }
            rollbackInPlace(publication, !plan.previousReplacements().isEmpty(), plan, ReloadTier.IN_PLACE,
                startedAt);
            return reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted,
                outcome(ReloadTier.CONTEXT_REBUILD, false,
                    "Stale instance requires a context rebuild but no handler is configured.", startedAt),
                startedAt);
        }
        final ReloadOutcome rebuilt;
        try {
            rebuilt = rebuildContextTransaction(sources, resources, publication, startedAt, plan);
        } catch (final Throwable failure) {
            if (failure instanceof UnrecoverableOutputException unrecoverable) {
                throw unrecoverable;
            }
            if (isFatalError(failure)) {
                try {
                    if (enhancedMutated) {
                        stopAfterTerminalFailure();
                    } else {
                        restoreGenerationAndOutput(plan, publication, startedAt);
                    }
                    if (publication.published()) {
                        publication.rollback();
                    }
                    reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted,
                        outcome(ReloadTier.CONTEXT_REBUILD, false, describe(failure), startedAt), startedAt);
                } catch (final Throwable cleanupFailure) {
                    suppress(failure, cleanupFailure);
                }
                throw failure;
            }
            if (enhancedMutated) {
                markUnrecoverable(
                    "Enhanced redefinition succeeded but context replacement failed. Added or changed field state "
                        + "cannot be restored by redefining old class bytes; restart the JVM.",
                    failure);
            }
            restoreGenerationAndOutput(plan, publication, startedAt);
            return reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted,
                outcome(ReloadTier.CONTEXT_REBUILD, false,
                    "Context rebuild failed before the new generation could be kept; previous generation restored: "
                        + describe(failure),
                    startedAt),
                startedAt);
        }
        if (rebuilt.applied()) {
            return rebuilt;
        }
        if (enhancedMutated) {
            markUnrecoverable(
                "Enhanced redefinition succeeded but context replacement was rejected. Added or changed field state "
                    + "cannot be restored by redefining old class bytes; restart the JVM.",
                new IllegalStateException(rebuilt.detail()));
        }
        restoreRejectedGeneration(plan, startedAt);
        return reconcileFrameworkAfterRollback(sources, frameworkRefreshAttempted, rebuilt, startedAt);
    }

    /** Restores live classes and class files. A failure of the first step does not skip the second. */
    private void restoreGenerationAndOutput(
        final RedefinitionPlan plan,
        final ClassPublication publication,
        final long startedAt
    ) throws IOException {
        Throwable failure = null;
        try {
            restoreRejectedGeneration(plan, startedAt);
        } catch (final RuntimeException | Error restoreFailure) {
            failure = restoreFailure;
        }
        try {
            if (publication.published()) {
                publication.rollback();
            }
        } catch (final IOException | RuntimeException | Error rollbackFailure) {
            failure = FatalErrors.combine(failure, rollbackFailure);
        }
        if (failure != null) {
            throwPrimary(failure);
        }
    }

    private void restoreRejectedGeneration(final RedefinitionPlan plan, final long startedAt) {
        if (plan.previousReplacements().isEmpty()) {
            return;
        }
        try {
            final ReloadOutcome restored = redefine(
                plan.previousReplacements(), plan.invalidationEpochs(), ReloadTier.IN_PLACE, startedAt);
            if (!restored.applied()) {
                markUnrecoverable(
                    "Context rebuild rejected the new generation but live classes could not be restored; "
                        + "restart the JVM.",
                    new IllegalStateException(restored.detail()));
            }
        } catch (final UnrecoverableOutputException exception) {
            throw exception;
        } catch (final Throwable exception) {
            if (isFatalError(exception)) {
                stopAfterTerminalFailure();
                throw exception;
            }
            markUnrecoverable(
                "Context rebuild rejected the new generation but live classes could not be restored; restart the JVM.",
                exception);
        }
    }

    private ReloadOutcome recoverForeignInvalidation(
        final ClassPublication publication,
        final RedefinitionPlan plan,
        final List<Path> sources,
        final List<Path> resources,
        final long startedAt
    ) throws IOException {
        return recoverMutationByContextReplacement(publication, plan, sources, resources, startedAt,
            "Affected class was foreign-invalidated across JVM mutation or callbacks; runtime state is uncertain.");
    }

    private boolean postMutationPolicyAllows(final EnhancedRedefinitionRequest request) {
        try {
            return config.enhancedRedefinitionPolicy().allowsAfterRedefinition(request);
        } catch (final RuntimeException | LinkageError failure) {
            return false;
        }
    }

    private ReloadOutcome recoverMutationByContextReplacement(
        final ClassPublication publication,
        final RedefinitionPlan plan,
        final List<Path> sources,
        final List<Path> resources,
        final long startedAt,
        final String reason
    ) throws IOException {
        plan.forwardReplacements().keySet().forEach(
            com.triumphinteractive.reload.agent.DefinedClassBytes::invalidated);
        if (contextRebuildHandler.isPresent()) {
            final ReloadOutcome rebuilt = rebuildContextTransaction(sources, resources, publication, startedAt);
            if (rebuilt.applied()) {
                return rebuilt;
            }
        }
        publication.rollback();
        stopAfterTerminalFailure();
        return outcome(ReloadTier.JVM_RESTART, false,
            reason + " "
                + "Context rebuild unavailable or unsuccessful; JVM restart required.", startedAt);
    }

    private void rollbackInPlace(
        final ClassPublication publication,
        final boolean runtimeChanged,
        final RedefinitionPlan plan,
        final ReloadTier successTier,
        final long startedAt
    ) throws IOException {
        Throwable runtimeFailure = null;
        if (runtimeChanged) {
            try {
                final ReloadOutcome restored = redefine(
                    plan.previousReplacements(), plan.invalidationEpochs(), successTier, startedAt);
                if (!restored.applied()) {
                    runtimeFailure = new IllegalStateException(
                        "Runtime class restoration failed: " + restored.detail());
                }
            } catch (final Throwable exception) {
                runtimeFailure = exception;
            }
        }
        if (runtimeFailure != null) {
            plan.previousReplacements().keySet().forEach(
                com.triumphinteractive.reload.agent.DefinedClassBytes::invalidated);
        }
        try {
            publication.rollback();
        } catch (final UnrecoverableOutputException | Error filesystemFailure) {
            throwPrimary(isFatalError(runtimeFailure) ? FatalErrors.combine(runtimeFailure, filesystemFailure)
                : FatalErrors.combine(filesystemFailure, runtimeFailure));
        }
        if (runtimeFailure != null) {
            stopAfterTerminalFailure();
            rethrowFatal(runtimeFailure);
            markUnrecoverable(
                "Runtime class restoration failed; live runtime may be inconsistent and the reload engine is unrecoverable.",
                runtimeFailure);
        }
    }

    private void rollbackThrownPostPublicationFailure(
        final ClassPublication publication,
        final boolean runtimeStateUncertain,
        final RedefinitionPlan plan,
        final ReloadTier successTier,
        final long startedAt,
        final Throwable originalFailure
    ) throws IOException {
        Throwable runtimeFailure = null;
        if (runtimeStateUncertain) {
            try {
                final ReloadOutcome restored = redefine(
                    plan.previousReplacements(), plan.invalidationEpochs(), successTier, startedAt);
                if (!restored.applied()) {
                    runtimeFailure = new IllegalStateException(
                        "Runtime class restoration failed: " + restored.detail());
                }
            } catch (final Throwable exception) {
                runtimeFailure = exception;
            }
        }
        if (runtimeFailure != null) {
            plan.previousReplacements().keySet().forEach(
                com.triumphinteractive.reload.agent.DefinedClassBytes::invalidated);
        }
        try {
            publication.rollback();
        } catch (final UnrecoverableOutputException | Error filesystemFailure) {
            throwPrimary(isFatalError(runtimeFailure)
                ? FatalErrors.combine(FatalErrors.combine(runtimeFailure, filesystemFailure), originalFailure)
                : FatalErrors.combine(FatalErrors.combine(filesystemFailure, originalFailure), runtimeFailure));
        }
        if (runtimeFailure != null) {
            suppress(runtimeFailure, originalFailure);
            stopAfterTerminalFailure();
            rethrowFatal(runtimeFailure);
            markUnrecoverable(
                "Runtime class restoration failed; live runtime may be inconsistent and the reload engine is "
                    + "unrecoverable.",
                runtimeFailure);
        }
    }

    private static Map<Path, Set<String>> copyOwnership(final Map<Path, Set<String>> ownership) {
        final Map<Path, Set<String>> copied = new LinkedHashMap<>();
        ownership.forEach((source, names) -> copied.put(source, Set.copyOf(names)));
        return copied;
    }

    private RedefinitionPreparation prepareRedefinition(
        final Map<String, byte[]> currentBytes,
        final Set<String> affectedNames,
        final long startedAt,
        final LoadedClassLookup.Snapshot loadedClasses,
        final Set<String> requestedClassNames, final Set<String> retainedCompanions
    ) {
        final Map<Class<?>, byte[]> forwardReplacements = new LinkedHashMap<>();
        final Map<Class<?>, byte[]> previousReplacements = new LinkedHashMap<>();
        final Map<Class<?>, byte[]> unchangedReplacements = new LinkedHashMap<>();
        final Map<Class<?>, byte[]> unchangedPrevious = new LinkedHashMap<>();
        final Map<Class<?>, Long> invalidationEpochs = new LinkedHashMap<>();
        final Set<String> unloadedNames = new LinkedHashSet<>();
        for (final String name : affectedNames) {
            final byte[] current = currentBytes.get(name);
            if (current == null) {
                continue;
            }
            final Optional<Class<?>> loadedType = loadedClasses.find(name);
            if (loadedType.isEmpty()) {
                unloadedNames.add(name);
                continue;
            }
            final Class<?> type = loadedType.orElseThrow();
            invalidationEpochs.put(type,
                com.triumphinteractive.reload.agent.DefinedClassBytes.invalidationEpoch(type));
            final byte[] previous = liveClassBytes.rollbackBytes(type);
            // Requested classes always participate unless a retained companion matches
            // exactly. Only implicit dependents need the more expensive semantic comparison.
            final boolean requested = requestedClassNames.contains(name);
            final boolean unchanged = previous != null && (Arrays.equals(previous, current)
                ? !requested || retainedCompanions.contains(name)
                : !requested && !ShapeComparator.compare(ClassShapeReader.read(previous),
                    ClassShapeReader.read(current)).structural()
                    && Arrays.equals(canonicalClassBytes(previous), canonicalClassBytes(current)));
            if (unchanged) {
                unchangedReplacements.put(type, current);
                unchangedPrevious.put(type, previous);
                continue;
            }
            if (previous == null) {
                return RedefinitionPreparation.failure(outcome(
                    ReloadTier.CONTEXT_REBUILD,
                    false,
                    "Affected loaded class lacks JVM-observed live bytes; no in-place mutation was attempted. "
                        + "Rebuild the application context: " + name,
                    startedAt));
            }
            forwardReplacements.put(type, current);
            previousReplacements.put(type, previous);
        }
        unchangedReplacements.forEach((type, bytes) -> {
            if (forwardReplacements.keySet().stream().anyMatch(parent -> parent.isAssignableFrom(type))) {
                forwardReplacements.put(type, bytes);
                previousReplacements.put(type, unchangedPrevious.get(type));
            }
        });
        return RedefinitionPreparation.success(
            new RedefinitionPlan(forwardReplacements, previousReplacements, invalidationEpochs), unloadedNames);
    }

    private RedefinitionPreparation recheckRedefinition(
        final RedefinitionPreparation preparation,
        final Map<String, byte[]> currentBytes,
        final long startedAt,
        final ClassLoader targetClassLoader
    ) {
        final RedefinitionPlan initialPlan = Objects.requireNonNull(preparation.plan(), "initial redefinition plan");
        if (!com.triumphinteractive.reload.agent.DefinedClassBytes.epochsMatch(initialPlan.invalidationEpochs())) {
            return RedefinitionPreparation.failure(outcome(ReloadTier.CONTEXT_REBUILD, false,
                "Affected class was foreign-invalidated during publication; rebuild the application context.", startedAt));
        }
        final Map<Class<?>, byte[]> forwardReplacements = new LinkedHashMap<>(initialPlan.forwardReplacements());
        final Map<Class<?>, byte[]> previousReplacements = new LinkedHashMap<>(initialPlan.previousReplacements());
        final Map<Class<?>, Long> invalidationEpochs = new LinkedHashMap<>(initialPlan.invalidationEpochs());
        // Deliberately a fresh snapshot: classes loaded while bytes were being published must be found.
        final Map<String, Class<?>> lateLoaded = loadedClassLookup.resolve(
            preparation.unloadedNames(), targetClassLoader);
        for (final String name : preparation.unloadedNames()) {
            final Optional<Class<?>> loadedType = Optional.ofNullable(lateLoaded.get(name));
            if (loadedType.isEmpty()) {
                continue;
            }
            final byte[] current = currentBytes.get(name);
            final Class<?> type = loadedType.orElseThrow();
            invalidationEpochs.put(type,
                com.triumphinteractive.reload.agent.DefinedClassBytes.invalidationEpoch(type));
            final byte[] previous = liveClassBytes.rollbackBytes(type);
            if (previous == null) {
                return RedefinitionPreparation.failure(outcome(
                    ReloadTier.CONTEXT_REBUILD,
                    false,
                    "Affected class loaded during publication lacks JVM-observed live bytes; rebuild the application context: "
                        + name,
                    startedAt));
            }
            if (ShapeComparator.compare(ClassShapeReader.read(previous), ClassShapeReader.read(current)).structural()) {
                return RedefinitionPreparation.failure(outcome(ReloadTier.CONTEXT_REBUILD, false,
                    "Class loaded during publication has an unapproved structural live-byte delta: " + name,
                    startedAt));
            }
            forwardReplacements.put(type, Objects.requireNonNull(current, "current class bytes"));
            previousReplacements.put(type, previous);
        }
        return RedefinitionPreparation.success(
            new RedefinitionPlan(forwardReplacements, previousReplacements, invalidationEpochs), Set.of());
    }

    private ReloadOutcome rebuildContext(final List<Path> changedSources, final long startedAt) {
        if (contextRebuildHandler.isEmpty()) {
            return outcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "Structural class change detected; rebuild the application context.",
                startedAt);
        }
        final long rebuildStartedAt = System.nanoTime();
        try {
            final RebuildOutcome rebuild = Objects.requireNonNull(
                contextRebuildHandler.orElseThrow().rebuild(changedSources),
                "Context rebuild handler returned null");
            return new ReloadOutcome(
                ReloadTier.CONTEXT_REBUILD, rebuild.success(), rebuild.detail(), rebuild.duration());
        } catch (final Throwable exception) {
            rethrowFatal(exception);
            final String message = exception.getMessage() == null
                ? exception.getClass().getSimpleName()
                : exception.getMessage();
            return new ReloadOutcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "Context rebuild handler failed: " + message,
                Duration.ofNanos(System.nanoTime() - rebuildStartedAt));
        }
    }

    private ReloadOutcome rebuildContextTransaction(
        final List<Path> changedSources,
        final List<Path> changedResources,
        final ClassPublication publication,
        final long startedAt
    ) throws IOException {
        return rebuildContextTransaction(changedSources, changedResources, publication, startedAt, null);
    }

    private ReloadOutcome rebuildContextTransaction(
        final List<Path> changedSources,
        final List<Path> changedResources,
        final ClassPublication publication,
        final long startedAt,
        final RedefinitionPlan rejectedPlan
    ) throws IOException {
        final TransactionalResourcePublisher.Publication resourcePublication = prepareResources(changedResources);
        boolean resourcesPublished = false;
        try {
            resourcePublication.publish();
            resourcesPublished = true;
            if (!publication.published()) {
                publication.publish();
            }
        } catch (final TransactionalResourcePublisher.PublicationException failure) {
            if (failure.rollbackFailed()) {
                stopAfterTerminalFailure();
            }
            final Error fatal = fatalPublicationFailure(failure);
            if (fatal != null) {
                rollbackClassesAfterFatal(publication, fatal);
                throw fatal;
            }
            if (failure.rollbackFailed()) {
                return outcome(
                    ReloadTier.JVM_RESTART,
                    false,
                    "Resource publication and rollback failed; live resources may be inconsistent and JVM restart "
                        + "is required: " + describe(failure),
                    startedAt);
            }
            throw failure;
        } catch (final Throwable failure) {
            if (resourcesPublished) {
                try {
                    rollbackResourcePublication(resourcePublication, failure);
                } catch (final IOException | RuntimeException | Error rollbackFailure) {
                    if (!isFatalError(failure)) {
                        throw rollbackFailure;
                    }
                    suppress(failure, rollbackFailure);
                }
            } else if (isFatalError(failure)) {
                // Only a PublicationException says whether the publisher restored its files.
                stopAfterTerminalFailure();
                rollbackClassesAfterFatal(publication, failure);
            }
            throw failure;
        }
        final ContextRebuildHandler handler = contextRebuildHandler.orElseThrow();
        if (!(handler instanceof TransactionalContextRebuildHandler transactional)) {
            final ReloadOutcome outcome;
            try {
                outcome = rebuildContext(changedSources, startedAt);
            } catch (final Error fatal) {
                rollbackAfterFatal(resourcePublication, publication, fatal);
                throw fatal;
            }
            if (outcome.applied()) {
                commitContextPublications(resourcePublication, publication);
            } else {
                rollbackContextPublications(resourcePublication, publication, null);
            }
            return outcome;
        }
        final ContextReplacementOutcome replacement;
        try {
            replacement = Objects.requireNonNull(
                transactional.replace(changedSources, retiredClasses),
                "Transactional context replacement returned null");
        } catch (final Throwable failure) {
            if (isFatalError(failure)) {
                stopAfterTerminalFailure();
                rollbackAfterFatal(resourcePublication, publication, failure);
                throw failure;
            }
            rollbackContextPublications(resourcePublication, publication, failure);
            stopAfterTerminalFailure();
            return outcome(
                ReloadTier.JVM_RESTART,
                false,
                "Context replacement escaped with framework state in an unknown state; JVM restart required: "
                    + describe(failure),
                startedAt);
        }
        if (replacement.terminal()) {
            rollbackContextPublications(resourcePublication, publication, null);
            stopAfterTerminalFailure();
            return outcome(ReloadTier.JVM_RESTART, false,
                "Context replacement left application output inconsistent; JVM restart required: "
                    + replacement.outcome().detail(), startedAt);
        }
        if (!replacement.recoveryRequired()) {
            final ReloadOutcome outcome = toReloadOutcome(replacement.outcome());
            if (outcome.applied()) {
                commitContextPublications(resourcePublication, publication);
            } else {
                rollbackContextPublications(resourcePublication, publication, null);
            }
            return outcome;
        }
        try {
            rollbackContextPublications(resourcePublication, publication, null);
            if (rejectedPlan != null) {
                restoreRejectedGeneration(rejectedPlan, startedAt);
            }
        } catch (final IOException | RuntimeException | Error rollbackFailure) {
            stopAfterTerminalFailure();
            FatalErrors.rethrowAfterFailedRecovery(replacement.recoverableOverflow(), rollbackFailure);
            throw rollbackFailure;
        }
        final RebuildOutcome recovery;
        try {
            recovery = replacement.recover(() -> transactional.recover(changedSources));
        } catch (final Throwable failure) {
            stopAfterTerminalFailure();
            rethrowFatal(failure);
            return outcome(ReloadTier.JVM_RESTART, false,
                "Context replacement failed and recovery failed; JVM restart required: " + describe(failure),
                startedAt);
        }
        if (!recovery.success()) {
            stopAfterTerminalFailure();
            return outcome(ReloadTier.JVM_RESTART, false,
                "Context replacement failed and recovery failed; JVM restart required: " + recovery.detail(),
                startedAt);
        }
        return outcome(ReloadTier.CONTEXT_REBUILD, false,
            replacement.outcome().detail() + "; previous context recovered: " + recovery.detail(), startedAt);
    }

    /** Returns the fatal error that stopped a resource publication or its rollback, or null. */
    private static Error fatalPublicationFailure(final TransactionalResourcePublisher.PublicationException failure) {
        final List<Throwable> causes = new ArrayList<>(List.of(failure.getCause()));
        causes.addAll(List.of(failure.getSuppressed()));
        if (causes.stream().allMatch(cause -> FatalErrors.find(cause) == null)) {
            return null;
        }
        Throwable primary = null;
        for (final Throwable cause : causes) {
            primary = FatalErrors.combine(primary, FatalErrors.unwrap(cause));
        }
        return (Error) primary;
    }

    private static void rollbackClassesAfterFatal(final ClassPublication classes, final Throwable fatal) {
        try {
            classes.rollback();
        } catch (final IOException | RuntimeException | Error rollbackFailure) {
            suppress(fatal, rollbackFailure);
        }
    }

    private ReloadOutcome rebuildResourceContextTransaction(
        final List<Path> changedResources,
        final long startedAt
    ) throws IOException {
        if (contextRebuildHandler.isEmpty()) {
            return rebuildContext(changedResources, startedAt);
        }
        return rebuildContextTransaction(
            changedResources, changedResources, new ClassPublication(Map.of(), Set.of(), Set.of()), startedAt);
    }

    private TransactionalResourcePublisher.Publication prepareResources(final List<Path> changedResources)
        throws IOException {
        if (changedResources.isEmpty()) {
            return NoResourcePublication.INSTANCE;
        }
        if (transactionalResourcePublisher.isEmpty()) {
            throw new IOException("No transactional resource output mapping is registered for context rebuild: "
                + changedResources);
        }
        return Objects.requireNonNull(
            transactionalResourcePublisher.orElseThrow().prepare(changedResources),
            "Transactional resource publisher returned null");
    }

    private void commitContextPublications(
        final TransactionalResourcePublisher.Publication resources,
        final ClassPublication classes
    ) throws IOException {
        classes.commit();
        try {
            resources.commit();
        } catch (final IOException | RuntimeException | Error failure) {
            markUnrecoverable("Resource publication commit failed; live output is committed but transaction state "
                + "may be inconsistent.", failure);
        }
        final PublishedContent content = resources.published();
        publishedContent = publishedContent.then(content == null ? PublishedContent.unknown() : content);
    }

    private void rollbackResourcePublication(
        final TransactionalResourcePublisher.Publication resources,
        final Throwable originalFailure
    ) throws IOException {
        try {
            resources.rollback();
        } catch (final IOException | RuntimeException | Error rollbackFailure) {
            suppress(rollbackFailure, originalFailure);
            markUnrecoverable("Resource-output rollback failed; live resources may be inconsistent and the reload "
                + "engine is unrecoverable.", rollbackFailure);
        }
    }

    private void rollbackContextPublications(
        final TransactionalResourcePublisher.Publication resources,
        final ClassPublication classes,
        final Throwable originalFailure
    ) throws IOException {
        Throwable resourceFailure = null;
        try {
            resources.rollback();
        } catch (final IOException | RuntimeException | Error failure) {
            resourceFailure = failure;
        }
        Throwable classFailure = null;
        try {
            classes.rollback();
        } catch (final IOException | RuntimeException | Error failure) {
            classFailure = failure;
        }
        if (isFatalError(resourceFailure) || isFatalError(classFailure)) {
            final Throwable fatal = FatalErrors.combine(resourceFailure, classFailure);
            if (originalFailure != null) {
                suppress(fatal, originalFailure);
            }
            terminalize();
            throw (Error) fatal;
        }
        if (resourceFailure != null) {
            if (originalFailure != null) {
                suppress(resourceFailure, originalFailure);
            }
            if (classFailure != null) {
                suppress(resourceFailure, classFailure);
            }
            markUnrecoverable("Resource-output rollback failed; live resources may be inconsistent and the reload "
                + "engine is unrecoverable.", resourceFailure);
        }
        if (classFailure != null) {
            if (originalFailure != null) {
                suppress(classFailure, originalFailure);
            }
            if (classFailure instanceof UnrecoverableOutputException unrecoverableFailure) {
                throw unrecoverableFailure;
            }
            markUnrecoverable("Class-output rollback failed; live output may be inconsistent and the reload engine "
                + "is unrecoverable.", classFailure);
        }
    }

    private void rollbackAfterFatal(
        final TransactionalResourcePublisher.Publication resources,
        final ClassPublication classes,
        final Throwable fatal
    ) {
        try {
            rollbackContextPublications(resources, classes, null);
        } catch (final Throwable rollbackFailure) {
            suppress(fatal, rollbackFailure);
        }
    }

    private static ReloadOutcome toReloadOutcome(final RebuildOutcome rebuild) {
        return new ReloadOutcome(
            ReloadTier.CONTEXT_REBUILD, rebuild.success(), rebuild.detail(), rebuild.duration());
    }

    private static String describe(final Throwable failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    private void stopAfterTerminalFailure() {
        terminalize();
    }

    private ReloadOutcome reconcileFrameworkAfterRollback(
        final List<Path> sources,
        final boolean frameworkRefreshAttempted,
        final ReloadOutcome failure,
        final long startedAt
    ) {
        if (!frameworkRefreshAttempted || postRedefinitionHandler.isEmpty()) {
            return failure;
        }
        String detail;
        try {
            final PostRedefinitionOutcome reconciliation = Objects.requireNonNull(
                postRedefinitionHandler.orElseThrow().afterRollback(sources), "Framework rollback reconciliation result");
            if (reconciliation.success()) {
                return failure;
            }
            detail = reconciliation.detail();
        } catch (final Throwable reconciliationFailure) {
            if (isFatalError(reconciliationFailure)) {
                stopAfterTerminalFailure();
                throw reconciliationFailure;
            }
            detail = describe(reconciliationFailure);
        }
        stopAfterTerminalFailure();
        return outcome(ReloadTier.JVM_RESTART, false, failure.detail()
            + "; framework state could not be reconciled after class rollback; JVM restart required: " + detail, startedAt);
    }

    private ReloadOutcome applyPostRedefinition(
        final List<Path> changedSources,
        final boolean runtimeChanged,
        final ReloadOutcome provisional,
        final long startedAt,
        final Optional<EnhancedRedefinitionRequest> enhancedRequest,
        final List<Class<?>> redefinedClasses,
        final boolean[] contextRebuildRequested
    ) {
        if (!provisional.applied()
            || provisional.tier() != ReloadTier.IN_PLACE && provisional.tier() != ReloadTier.IN_PLACE_ENHANCED
            || postRedefinitionHandler.isEmpty()) {
            return provisional;
        }
        final long refreshStartedAt = System.nanoTime();
        try {
            final PostRedefinitionOutcome refresh;
            try {
                refresh = Objects.requireNonNull(
                    runtimeChanged ? postRedefinitionHandler.orElseThrow().afterRedefinition(
                        changedSources, enhancedRequest, redefinedClasses)
                        : postRedefinitionHandler.orElseThrow().afterPublication(changedSources),
                    "Post-redefinition handler returned null");
            } finally {
                phases.refreshNanos += System.nanoTime() - refreshStartedAt;
            }
            if (refresh.contextRebuildRequired()) {
                contextRebuildRequested[0] = true;
                return outcome(ReloadTier.CONTEXT_REBUILD, false, refresh.detail(), startedAt);
            }
            if (!refresh.success()) {
                return outcome(
                    ReloadTier.CONTEXT_REBUILD,
                    false,
                    "Post-redefinition framework refresh failed: " + refresh.detail(),
                    startedAt);
            }
            return outcome(provisional.tier(), true,
                provisional.detail() + " Framework refresh completed: " + refresh.detail(), startedAt);
        } catch (final Throwable exception) {
            rethrowFatal(exception);
            final String message = exception.getMessage() == null
                ? exception.getClass().getSimpleName() : exception.getMessage();
            return outcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "Post-redefinition framework refresh failed: " + message,
                startedAt);
        }
    }

    private ReloadOutcome applyResourcesAfterRedefinition(
        final List<Path> changedResources,
        final ReloadOutcome provisional,
        final long startedAt
    ) {
        if (changedResources.isEmpty()
            || !provisional.applied()
            || provisional.tier() != ReloadTier.IN_PLACE && provisional.tier() != ReloadTier.IN_PLACE_ENHANCED) {
            return provisional;
        }
        final ReloadOutcome resourceOutcome = evictResources(changedResources, startedAt);
        if (!resourceOutcome.applied()) {
            return outcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "Class redefinition succeeded but resource application failed: " + resourceOutcome.detail(),
                startedAt);
        }
        return outcome(
            provisional.tier(),
            true,
            provisional.detail() + " Resource application completed: " + resourceOutcome.detail(),
            startedAt);
    }

    private ReloadOutcome evictResources(final List<Path> changedResources, final long startedAt) {
        if (resourceEvictionHandler.isEmpty()) {
            return outcome(
                ReloadTier.RESOURCE,
                false,
                "Resource changes were not evicted because no resource eviction handler is registered; "
                    + "cached views, templates, or message bundles may still serve stale content.",
                startedAt);
        }
        final long evictionStartedAt = System.nanoTime();
        try {
            final AtomicReference<PublishedContent> reported = new AtomicReference<>(PublishedContent.unknown());
            final EvictionOutcome eviction = Objects.requireNonNull(
                resourceEvictionHandler.orElseThrow().evict(changedResources, content -> reported.updateAndGet(
                    earlier -> earlier.then(Objects.requireNonNull(content, "published content")))),
                "Resource eviction handler returned null");
            if (eviction.terminal()) {
                markUnrecoverable(
                    "Resource publication rollback failed; live resources or caches may be inconsistent and the "
                        + "reload engine is unrecoverable: " + eviction.detail(),
                    new IllegalStateException(eviction.detail()));
            }
            if (eviction.success()) {
                publishedContent = publishedContent.then(reported.get());
            }
            return new ReloadOutcome(
                ReloadTier.RESOURCE,
                eviction.success(),
                "Resource eviction handler cleared " + eviction.clearedCacheCount() + " framework cache"
                    + (eviction.clearedCacheCount() == 1 ? ": " : "s: ") + eviction.detail(),
                eviction.duration());
        } catch (final UnrecoverableOutputException exception) {
            throw exception;
        } catch (final Throwable exception) {
            if (isFatalError(exception)) {
                // The handler may have been publishing or restoring files when the JVM failed.
                stopAfterTerminalFailure();
                throw exception;
            }
            final String message = exception.getMessage() == null
                ? exception.getClass().getSimpleName()
                : exception.getMessage();
            return new ReloadOutcome(
                ReloadTier.RESOURCE,
                false,
                "Resource eviction handler failed: " + message,
                Duration.ofNanos(System.nanoTime() - evictionStartedAt));
        }
    }

    /**
     * Starts the source watcher. Repeated calls are harmless.
     */
    public void start() {
        synchronized (this) {
            if (closing || closed) {
                return;
            }
            if (unrecoverable) {
                throw unrecoverableState();
            }
            sourceWatcher.start();
        }
        if (closing || closed) {
            return;
        }
        awaitCompilerPrewarm();
        warmGormSources();
        if (reloadLock.tryLock()) {
            try {
                publishSpeculativeContext();
            } finally {
                reloadLock.unlock();
            }
        }
        startGrailsBaselineWarmup();
        startIsolatedBaselines();
    }

    /**
     * Stops the source watcher. Repeated calls are harmless.
     */
    public void stop() {
        sourceWatcher.stop();
    }

    /**
     * Returns whether this engine is actively watching source roots.
     *
     * @return {@code true} when the source watcher is active
     */
    public boolean isRunning() {
        return sourceWatcher.isRunning();
    }

    /**
     * Stops this engine and releases compiler resources. Repeated calls are harmless.
     */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closing = true;
        }
        // A reload can wait for an application that starts, and that may even be the one that ends this JVM. It
        // holds reloadLock, so it has to be told before anything here waits.
        contextRebuildHandler.ifPresent(handler -> {
            try {
                handler.cancelRebuild();
            } catch (final RuntimeException | Error failure) {
                rethrowFatal(failure);
                LOGGER.log(System.Logger.Level.WARNING, "Unable to cancel the context rebuild", failure);
            }
        });
        synchronized (speculativeLock) {
            speculativeContext = null;
            if (speculativeSlot != null) {
                abortSlotBeforeStart(speculativeSlot);
                speculativeSlot = null;
            }
        }
        for (final Runnable dropped : speculativeExecutor.shutdownNow()) {
            if (dropped instanceof java.util.concurrent.Future<?> future) {
                future.cancel(false);
            }
        }
        for (final SpeculativeSlot slot : activeSpeculativeSlots) {
            abortSlotBeforeStart(slot);
        }
        worker.close();
        try {
            speculativeExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        // Stop delivery before waiting for a reload transaction. A watcher callback may itself own
        // reloadLock, so reversing this order can deadlock shutdown against watcher termination.
        stop();
        final Thread warmup = gormWarmup;
        if (warmup != null) {
            warmup.interrupt();
        }
        final Thread grailsBaselines = grailsBaselineThread;
        if (grailsBaselines != null) {
            grailsBaselines.interrupt();
            try {
                grailsBaselines.join(2000);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        final Thread baselines = baselineThread;
        if (baselines != null) {
            baselines.interrupt();
        }
        reloadLock.lock();
        try {
            if (!closed) {
                closed = true;
                finderBaseline = null;
                gormSourceCache.clear();
                staticImportCache.clear();
                referenceScan.cancel(true);
                cancelPendingSnapshot();
                compiler.close();
                snapshotCompiler.close();
                baselineCompiler.close();
            }
        } finally {
            reloadLock.unlock();
        }
    }

    private ReloadOutcome redefine(
        final Map<Class<?>, byte[]> replacements,
        final Map<Class<?>, Long> epochs,
        final ReloadTier successTier,
        final long startedAt
    ) {
        if (!com.triumphinteractive.reload.agent.DefinedClassBytes.epochsMatch(epochs)) {
            return outcome(ReloadTier.CONTEXT_REBUILD, false,
                "Affected class was foreign-invalidated before mutation; rebuild the application context.", startedAt);
        }
        final var previousScope = com.triumphinteractive.reload.agent.DefinedClassBytes
            .beginRedefinition(replacements, epochs);
        final RedefinitionResult result;
        final com.triumphinteractive.reload.agent.DefinedClassBytes.CommitStatus commitStatus;
        try {
            result = Objects.requireNonNull(redefiner.apply(replacements), "Redefinition service returned null");
            commitStatus = com.triumphinteractive.reload.agent.DefinedClassBytes.commitBatch(
                result.success() ? replacements : Map.of(), epochs);
        } finally {
            com.triumphinteractive.reload.agent.DefinedClassBytes.endRedefinition(previousScope);
        }
        if (commitStatus == com.triumphinteractive.reload.agent.DefinedClassBytes.CommitStatus.INVALIDATED) {
            return outcome(ReloadTier.CONTEXT_REBUILD, false,
                "Affected class was foreign-invalidated across JVM mutation; runtime state is uncertain.", startedAt);
        }
        if (!result.success()) {
            return outcome(
                ReloadTier.CONTEXT_REBUILD,
                false,
                "In-place redefinition failed; escalated to CONTEXT_REBUILD: " + result.failureReason(),
                startedAt);
        }
        return outcome(
            successTier,
            true,
            "Redefined " + result.classCount() + " loaded class(es) in place"
                + (successTier == ReloadTier.IN_PLACE_ENHANCED ? " using enhanced class redefinition." : "."),
            startedAt);
    }

    private Optional<List<EnhancedRedefinitionRequest.ClassChange>> enhancedRedefinitionChanges(
        final ChangeSet changeSet,
        final List<Path> compilationSources,
        final Map<Path, Set<String>> sourceOwnership,
        final Set<String> previouslyPublishedNames,
        final Predicate<FileChange> initializersUnchanged,
        final Function<String, byte[]> classBytes
    ) {
        boolean structuralChangeFound = false;
        final List<EnhancedRedefinitionRequest.ClassChange> allChanges = new ArrayList<>();
        final Set<Path> normalizedCompilationSources = compilationSources.stream()
            .map(path -> path.toAbsolutePath().normalize())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        final Set<String> ownedOutputs = sourceOwnership.values().stream()
            .flatMap(Set::stream)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        // Enhanced redefinition can protect callers only inside the configured, compilable source
        // universe. A previously published application class without a current owning source may be
        // an undiscovered caller, so fail closed rather than redefining against stale bytecode.
        final Set<String> knownOutputs = new LinkedHashSet<>(ownedOutputs);
        for (final FileChange change : changeSet.changes()) {
            if (change.kind() != ChangeKind.DELETED) {
                continue;
            }
            try {
                if (isGeneratedGroovyClosureOutput(change, sourceOwnership)) {
                    knownOutputs.add(ClassShapeReader.read(change.previousBytes())
                        .internalName().replace('/', '.'));
                }
            } catch (final RuntimeException exception) {
                return Optional.empty();
            }
        }
        if (!knownOutputs.containsAll(previouslyPublishedNames)) {
            return Optional.empty();
        }
        for (final FileChange change : changeSet.changes()) {
            final Path fileName = change.path().getFileName();
            if (fileName == null || !fileName.toString().toLowerCase(Locale.ROOT).endsWith(".class")) {
                return Optional.empty();
            }
            if (change.kind() != ChangeKind.MODIFIED) {
                try {
                    if (!isGeneratedGroovyClosureOutput(change, sourceOwnership)) {
                        return Optional.empty();
                    }
                } catch (final RuntimeException exception) {
                    return Optional.empty();
                }
                continue;
            }
            final byte[] previousBytes = change.previousBytes();
            final byte[] currentBytes = change.currentBytes();
            if (previousBytes == null || currentBytes == null) {
                return Optional.empty();
            }
            try {
                final ClassShape previous = ClassShapeReader.read(previousBytes);
                final ClassShape current = ClassShapeReader.read(currentBytes);
                final ShapeDelta delta = ShapeComparator.compare(previous, current);
                final String binaryName = current.internalName().replace('/', '.');
                final List<Path> owners = sourceOwnership.entrySet().stream()
                    .filter(entry -> entry.getValue().contains(binaryName))
                    .map(Map.Entry::getKey)
                    .filter(normalizedCompilationSources::contains)
                    .toList();
                if (owners.size() != 1) {
                    return Optional.empty();
                }
                // Redefinition cannot apply new initializer code, whatever else changed in the class.
                if (InitializerComparator.changed(change, classBytes) && !initializersUnchanged.test(change)) {
                    return Optional.empty();
                }
                if (delta.structural()) {
                    if (!ShapeComparator.isEnhancedRedefinitionCandidate(previous, current)) {
                        return Optional.empty();
                    }
                    structuralChangeFound = true;
                }
                final Path owner = owners.getFirst();
                allChanges.add(new EnhancedRedefinitionRequest.ClassChange(
                    binaryName,
                    owner,
                    binaryName.equals(topLevelBinaryName(owner)),
                    Optional.empty(),
                    previous,
                    current,
                    delta));
            } catch (final RuntimeException exception) {
                return Optional.empty();
            }
        }
        return structuralChangeFound ? Optional.of(List.copyOf(allChanges)) : Optional.empty();
    }

    private boolean isGeneratedGroovyClosureOutput(
        final FileChange change,
        final Map<Path, Set<String>> sourceOwnership
    ) {
        final byte[] bytes = change.currentBytes() == null ? change.previousBytes() : change.currentBytes();
        if (bytes == null) {
            return false;
        }
        final ClassShape shape = ClassShapeReader.read(bytes);
        final String name = shape.internalName().replace('/', '.');
        final Map<Path, Set<String>> owners = change.currentBytes() == null
            ? committedSourceOwnership : sourceOwnership;
        return shape.superName().equals("groovy/lang/Closure")
            && owners.entrySet().stream().filter(entry -> entry.getValue().contains(name))
                .filter(entry -> isGroovySource(entry.getKey())).count() == 1;
    }

    private boolean hasEnhancedGeneratedFamily(
        final ChangeSet changes, final Map<Path, Set<String>> sourceOwnership, final Map<String, byte[]> currentBytes
    ) {
        for (final FileChange change : changes.changes()) {
            if (change.kind() != ChangeKind.MODIFIED && isGeneratedGroovyClosureOutput(change, sourceOwnership)) {
                final ClassShape closure = ClassShapeReader.read(
                    change.currentBytes() == null ? change.previousBytes() : change.currentBytes());
                if (currentBytes.values().stream().map(ClassShapeReader::read)
                    .filter(shape -> isGormServiceFamilyClass(shape, sourceOwnership))
                    .anyMatch(shape -> closure.nestHost().equals(shape.internalName())
                        || closure.declarationMetadata().stream().anyMatch(metadata -> metadata.startsWith(
                            "enclosing#3:" + shape.internalName().length() + ":" + shape.internalName())))) {
                    return true;
                }
            }
            if (change.currentBytes() == null) {
                continue;
            }
            final ClassShape shape = ClassShapeReader.read(change.currentBytes());
            if ((shape.accessFlags() & Opcodes.ACC_ABSTRACT) == 0
                || (shape.accessFlags() & Opcodes.ACC_INTERFACE) != 0
                || shape.classAnnotations().stream().noneMatch(annotation ->
                    annotation.equals("Lgrails/gorm/services/Service;")
                        || annotation.startsWith("Lgrails/gorm/services/Service;{"))) {
                continue;
            }
            final String name = shape.internalName().replace('/', '.');
            final int separator = name.lastIndexOf('.');
            final String implementation = name.substring(0, separator + 1) + "$"
                + name.substring(separator + 1) + "Implementation";
            if (sourceOwnership.entrySet().stream().anyMatch(entry -> isGroovySource(entry.getKey())
                && name.equals(topLevelBinaryName(entry.getKey())) && entry.getValue().contains(name)
                && entry.getValue().contains(implementation))) {
                return true;
            }
        }
        return false;
    }

    private boolean isGormServiceFamilyClass(
        final ClassShape shape, final Map<Path, Set<String>> sourceOwnership
    ) {
        if (shape.classAnnotations().stream().noneMatch(annotation ->
            annotation.equals("Lgrails/gorm/services/Service;")
                || annotation.startsWith("Lgrails/gorm/services/Service;{"))) {
            return false;
        }
        final String name = shape.internalName().replace('/', '.');
        return sourceOwnership.entrySet().stream().filter(entry -> isGroovySource(entry.getKey())).anyMatch(entry -> {
            final String root = topLevelBinaryName(entry.getKey());
            final int separator = root.lastIndexOf('.');
            final String implementation = root.substring(0, separator + 1) + "$"
                + root.substring(separator + 1) + "Implementation";
            return entry.getValue().contains(root) && entry.getValue().contains(implementation)
                && (name.equals(root) && (shape.accessFlags() & Opcodes.ACC_ABSTRACT) != 0
                    && (shape.accessFlags() & Opcodes.ACC_INTERFACE) == 0
                    || name.equals(implementation) && shape.superName().replace('/', '.').equals(root));
        });
    }

    private List<EnhancedRedefinitionRequest.GeneratedOutputChange> enhancedGeneratedOutputChanges(
        final ChangeSet changes,
        final Map<Path, Set<String>> sourceOwnership
    ) {
        return changes.changes().stream().filter(change -> change.kind() != ChangeKind.MODIFIED).map(change -> {
            final ClassShape previous = change.previousBytes() == null ? null : ClassShapeReader.read(change.previousBytes());
            final ClassShape current = change.currentBytes() == null ? null : ClassShapeReader.read(change.currentBytes());
            final String name = (current == null ? previous : current).internalName().replace('/', '.');
            final Map<Path, Set<String>> owners = current == null ? committedSourceOwnership : sourceOwnership;
            final Path owner = owners.entrySet().stream().filter(entry -> entry.getValue().contains(name))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
            return new EnhancedRedefinitionRequest.GeneratedOutputChange(name, owner,
                Optional.ofNullable(previous), Optional.ofNullable(current));
        }).toList();
    }

    private List<EnhancedRedefinitionRequest.ClassChange> withLoadedClasses(
        final List<EnhancedRedefinitionRequest.ClassChange> changes,
        final LoadedClassLookup.Snapshot loadedClasses
    ) {
        return changes.stream().map(change -> new EnhancedRedefinitionRequest.ClassChange(
            change.binaryName(),
            change.owningSource(),
            change.topLevel(),
            loadedClasses.find(change.binaryName()),
            change.previousShape(),
            change.currentShape(),
            change.delta())).toList();
    }

    private LoadedClassLookup.Snapshot preparationSnapshot(
        final Set<String> affectedNames,
        final Map<String, byte[]> currentBytes,
        final ClassLoader targetClassLoader
    ) {
        final Set<String> expected = new LinkedHashSet<>();
        for (final String name : affectedNames) {
            if (currentBytes.containsKey(name)) {
                expected.add(name);
            }
        }
        return loadedClassLookup.snapshot(expected, targetClassLoader);
    }

    private void beginDecision() {
        decisionClassifiedTier = ReloadTier.CONTEXT_REBUILD;
        decisionEnhancedCandidate = false;
        decisionEnhancedSupported = enhancedRedefinitionSupported.getAsBoolean();
        decisionPolicyAllowed = false;
        decisionDenyReason = ReloadDecision.DENY_NONE;
        lastMutationAttempted = false;
    }

    private void rememberClassification(final ReloadTier classifiedTier) {
        beginDecision();
        decisionClassifiedTier = classifiedTier;
    }

    private void rememberEnhancedGate(
        final ReloadTier classifiedTier,
        final Optional<EnhancedRedefinitionRequest> enhancedRequest
    ) {
        decisionEnhancedSupported = enhancedRedefinitionSupported.getAsBoolean();
        if (classifiedTier != ReloadTier.CONTEXT_REBUILD) {
            decisionEnhancedCandidate = false;
            decisionPolicyAllowed = false;
            decisionDenyReason = ReloadDecision.DENY_NONE;
            return;
        }
        decisionEnhancedCandidate = enhancedRequest.isPresent();
        if (enhancedRequest.isEmpty()) {
            decisionPolicyAllowed = false;
            decisionDenyReason = ReloadDecision.DENY_NOT_CANDIDATE;
            return;
        }
        if (!decisionEnhancedSupported) {
            decisionPolicyAllowed = false;
            decisionDenyReason = ReloadDecision.DENY_UNSUPPORTED_RUNTIME;
            return;
        }
        try {
            decisionPolicyAllowed = config.enhancedRedefinitionPolicy().allows(enhancedRequest.orElseThrow());
            decisionDenyReason = decisionPolicyAllowed
                ? ReloadDecision.DENY_NONE
                : ReloadDecision.DENY_POLICY;
        } catch (final Throwable exception) {
            rethrowFatal(exception);
            LOGGER.log(System.Logger.Level.WARNING, "Enhanced redefinition policy failed; denying request", exception);
            decisionPolicyAllowed = false;
            decisionDenyReason = ReloadDecision.DENY_POLICY_FAILED;
        }
    }

    void handleWatchBatch(final WatchBatch batch) {
        runWatcherTransaction(() -> handleWatchBatchOnTransactionThread(batch));
    }

    private void handleWatchBatchOnTransactionThread(final WatchBatch batch) {
        final boolean everyRoot = isFullRebuildBatch(batch);
        if (!everyRoot && !canResumeReconciliation()
            && batch.files().stream().map(file -> normalized(file.path())).allMatch(ReloadEngine::isExistingFile)) {
            reloadFromWatcher(batch.files().stream().map(file -> file.path()).toList());
            return;
        }
        reloadFullSourceSet(() -> {
            // Committed state decides whether a missing path was a directory, so this needs the reload lock.
            final Set<Path> directories = everyRoot ? configuredRoots() : changedDirectories(batch);
            if (directories.isEmpty() && !canResumeReconciliation()) {
                reloadExclusively(batch.files().stream().map(file -> file.path()).toList());
            } else {
                reloadChangedDirectories(batch, directories);
            }
        });
    }

    /** An ordinary save completes an earlier reconciliation, unless that still waits for a source root. */
    private boolean canResumeReconciliation() {
        if (pendingReconciliation.isEmpty()) {
            return false;
        }
        final List<Path> unavailable = unavailableSourceRoots();
        return pendingReconciliation.stream().noneMatch(path -> unavailable.stream().anyMatch(path::startsWith));
    }

    private List<Path> unavailableSourceRoots() {
        return initiallyExistingSourceRoots.stream().filter(root -> !SourceTree.isPlainDirectory(root)).toList();
    }

    /**
     * Reconciles changed directories, together with those an earlier attempt could not finish. A source root
     * that disappeared is reported as a failure, and nothing below it counts as deleted, because a branch
     * switch often brings it back. Everything else still reloads: first the resources, which need no other
     * file, and then the sources, whose compilation may have to wait for the missing root. What is not applied
     * stays pending, so the return of the root completes it.
     */
    private void reloadChangedDirectories(final WatchBatch batch, final Set<Path> directories) {
        final Set<Path> scope = new LinkedHashSet<>(directories);
        scope.addAll(pendingReconciliation);
        pendingReconciliation.addAll(directories);
        final List<Path> missing = unavailableSourceRoots().stream()
            .filter(root -> scope.stream().anyMatch(path -> path.startsWith(root) || root.startsWith(path))).toList();
        if (missing.isEmpty()) {
            final Optional<List<Path>> changed = reconcileOrReport(batch, scope);
            if (changed.isPresent()) {
                // Every difference is known now. A failed reload remembers its own files.
                pendingReconciliation.clear();
                if (changed.orElseThrow().isEmpty()) {
                    // Nothing was reloaded, so listeners must not see an applied reload and refresh the browser.
                    LOGGER.log(System.Logger.Level.INFO,
                        "Watcher reconciliation found no changed sources or resources.");
                } else {
                    reloadExclusively(changed.orElseThrow());
                }
            }
            return;
        }
        pendingReconciliation.addAll(missing);
        if (missing.stream().anyMatch(root -> directories.stream()
            .anyMatch(path -> path.startsWith(root) || root.startsWith(path)))) {
            notifyIncompleteReconciliation(new IOException("Configured source root is unavailable: "
                + missing.stream().map(Path::toString).collect(java.util.stream.Collectors.joining(", "))));
        }
        final Predicate<Path> available = path -> missing.stream().noneMatch(path::startsWith);
        final Set<Path> healthy = scope.stream().filter(available)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        final var files = batch.files().stream().filter(file -> available.test(normalized(file.path()))).toList();
        if (healthy.isEmpty() && files.isEmpty()) {
            return;
        }
        final Optional<List<Path>> changed = reconcileOrReport(new WatchBatch(files, batch.quietSince()), healthy);
        if (changed.isEmpty()) {
            return;
        }
        final Map<Boolean, List<Path>> bySource = changed.orElseThrow().stream()
            .collect(java.util.stream.Collectors.partitioningBy(ReloadEngine::isCompilableSource));
        boolean applied = true;
        for (final boolean source : new boolean[] {false, true}) {
            final List<Path> paths = bySource.get(source);
            applied &= paths.isEmpty() || reloadExclusively(paths).applied();
        }
        if (applied) {
            pendingReconciliation.removeAll(healthy);
        }
    }

    private static Path normalized(final Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static boolean isExistingFile(final Path path) {
        return Files.exists(path) && !Files.isDirectory(path);
    }

    /**
     * Finds the batch entries that stand for a whole directory. The watcher reports a source root or
     * a deleted directory this way, because it cannot name the files that were inside.
     */
    private Set<Path> changedDirectories(final WatchBatch batch) {
        final Set<Path> configuredRoots = configuredRoots();
        final WatcherConfig watched = watcherConfig;
        final Set<Path> directories = new LinkedHashSet<>();
        for (final var file : batch.files()) {
            final Path path = normalized(file.path());
            if (configuredRoots.contains(path) || Files.isDirectory(path)
                || !Files.exists(path) && (!hasWatchedExtension(path, watched) || hadCommittedFilesBelow(path))) {
                directories.add(path);
            }
        }
        return directories;
    }

    private boolean hadCommittedFilesBelow(final Path path) {
        return Stream.of(committedSourceContent.keySet(), committedSourceOwnership.keySet(),
                committedResourceDigests.keySet())
            .flatMap(Set::stream)
            .anyMatch(file -> !file.equals(path) && file.startsWith(path));
    }

    private Set<Path> configuredRoots() {
        return config.sourceRoots().stream().map(ReloadEngine::normalized)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static void runWatcherTransaction(final Runnable action) {
        if (!Thread.currentThread().isDaemon()) {
            action.run();
            return;
        }
        final FutureTask<Void> transaction = new FutureTask<>(() -> {
            action.run();
            return null;
        });
        Thread.ofPlatform().daemon(false).name("triumph-reload-transaction").start(transaction);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    transaction.get();
                    return;
                } catch (final InterruptedException exception) {
                    interrupted = true;
                } catch (final ExecutionException exception) {
                    final Throwable cause = exception.getCause();
                    if (cause instanceof RuntimeException runtimeException) {
                        throw runtimeException;
                    }
                    if (cause instanceof Error error) {
                        throw error;
                    }
                    throw new IllegalStateException("Watcher reload transaction failed", cause);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void reloadFromWatcher(final List<Path> changedSources) {
        reloadLock.lock();
        try {
            if (closing || closed || unrecoverable) {
                return;
            }
            reloadExclusively(changedSources);
        } finally {
            reloadLock.unlock();
        }
    }

    private boolean isFullRebuildBatch(final WatchBatch batch) {
        return batch.roots().containsAll(configuredRoots());
    }

    private void reloadFullSourceSet(final Runnable reconciliation) {
        reloadLock.lock();
        try {
            if (closing || closed || unrecoverable) {
                return;
            }
            reconciliation.run();
        } finally {
            finderBaseline = null;
            isolatedBaselines.invalidate();
            publishSpeculativeContext();
            reloadLock.unlock();
        }
    }

    /**
     * Reconciles a watcher batch whose individual events are not known: an overflow, an oversized
     * batch, or a directory that was deleted or replaced. Sources and watched resources are rescanned
     * and compared with their committed content, and files removed since the last commit are included.
     * Only real differences run through the ordinary compile, publish, and recovery transaction, so a
     * rebuild is never reported as applied over stale class output and an unchanged configuration file
     * never causes a rebuild.
     *
     * @param directories the directories to reconcile
     * @return the files that differ, or nothing after a reported failure
     */
    private Optional<List<Path>> reconcileOrReport(final WatchBatch batch, final Set<Path> directories) {
        try {
            return Optional.of(reconcile(batch, directories));
        } catch (final IOException | RuntimeException failure) {
            notifyIncompleteReconciliation(failure);
            return Optional.empty();
        }
    }


    private void notifyIncompleteReconciliation(final Exception failure) {
        beginDecision();
        notifyFailure(ReloadTier.CONTEXT_REBUILD, new IllegalStateException(
            "Watcher reconciliation was incomplete; the affected files are compared again later: "
                + describe(failure), failure));
    }

    private List<Path> reconcile(final WatchBatch batch, final Set<Path> directories) throws IOException {
        final Set<Path> configuredRoots = configuredRoots();
        final List<Path> unavailable = unavailableSourceRoots();
        // Nothing below a root that disappeared counts as deleted.
        final Predicate<Path> inScope = path -> directories.stream().anyMatch(path::startsWith)
            && unavailable.stream().noneMatch(path::startsWith);
        final Set<Path> reconciled = new LinkedHashSet<>();
        final List<Path> discovered = discoverCompilableSourcesBelow(directories);
        final Map<Path, byte[]> content = snapshotSourceContent(discovered, config.sourceRoots());
        for (final Path source : discovered) {
            final byte[] committed = committedSourceContent.get(source);
            if (committed == null || !Arrays.equals(committed, content.get(source))) {
                reconciled.add(source);
            }
        }
        final Set<Path> present = Set.copyOf(discovered);
        Stream.concat(committedSourceOwnership.keySet().stream(), committedSourceContent.keySet().stream())
            .map(path -> path.toAbsolutePath().normalize())
            .filter(inScope)
            .filter(path -> !present.contains(path))
            .forEach(reconciled::add);
        final Set<Path> resources = new LinkedHashSet<>(discoverWatchedResources(directories));
        committedResourceDigests.keySet().stream().filter(inScope).forEach(resources::add);
        resources.stream().filter(this::resourceDiffersFromCommitted).forEach(reconciled::add);
        for (final var file : batch.files()) {
            final Path path = normalized(file.path());
            if (configuredRoots.contains(path) || Files.isDirectory(path)) {
                continue;
            }
            // The scan above already compared the files below a reconciled source root.
            if (!inScope.test(path) || configuredRoots.stream().noneMatch(path::startsWith)) {
                reconciled.add(path);
            }
        }
        return List.copyOf(reconciled);
    }

    private void seedResourceDigests() {
        try {
            for (final Path resource : discoverWatchedResources(configuredRoots())) {
                resourceDigest(resource).ifPresent(digest -> committedResourceDigests.put(resource, digest));
            }
        } catch (final IOException | RuntimeException failure) {
            // A resource without a digest counts as changed, so reconciliation reloads more, never less.
            LOGGER.log(System.Logger.Level.WARNING,
                "Unable to record every watched resource; a later watcher overflow can reload unchanged resources.",
                failure);
        }
    }

    /**
     * Records the content that an applied reload published, as the publisher reported it. The files on disk say
     * nothing about it, because they can change at any time, even back to what they were before. A resource that
     * was not reported counts as changed until a reload reports it.
     */
    private void commitResourceDigests(final List<Path> changedSources) {
        final Set<Path> resources = new LinkedHashSet<>(publishedContent.sources());
        changedSources.stream().map(ReloadEngine::normalized)
            .filter(path -> !Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)).forEach(resources::add);
        for (final Path resource : resources) {
            if (isCompilableSource(resource) || owningRoot(resource) == null) {
                continue;
            }
            if (!publishedContent.knows(resource)) {
                committedResourceDigests.put(resource, "");
            } else if (publishedContent.sha256(resource).isPresent()) {
                committedResourceDigests.put(resource, publishedContent.sha256(resource).orElseThrow());
            } else {
                committedResourceDigests.remove(resource);
            }
        }
    }

    private boolean resourceDiffersFromCommitted(final Path resource) {
        final String committed = committedResourceDigests.get(resource);
        final Optional<String> current = resourceDigest(resource);
        return current.isEmpty() ? committed != null : current.orElseThrow().isEmpty()
            || !current.orElseThrow().equals(committed);
    }

    /**
     * Returns the SHA-256 of a watched resource, or nothing when it does not exist. The text is empty when the
     * content cannot be read, or must not be: a file outside the source roots, or one that is reached through a
     * symbolic link or a junction, is never read, exactly as no publisher would publish it.
     */
    private Optional<String> resourceDigest(final Path resource) {
        final Path root = owningRoot(resource);
        try {
            if (!Files.exists(resource, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            if (root == null || com.triumphinteractive.reload.core.DirectoryLinks.firstLink(root, resource) != null
                || !Files.isRegularFile(resource, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return Optional.of("");
            }
        } catch (final IOException unavailable) {
            return Optional.of("");
        }
        final java.security.MessageDigest digest = PublishedContent.sha256();
        try (java.io.InputStream input = Files.newInputStream(resource, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            final byte[] buffer = new byte[8192];
            for (int read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                digest.update(buffer, 0, read);
            }
            return Optional.of(java.util.HexFormat.of().formatHex(digest.digest()));
        } catch (final IOException failure) {
            return Files.exists(resource, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ? Optional.of("") : Optional.empty();
        }
    }

    /**
     * Finds the watched resources below the given directories. Symbolic links and junctions are not followed,
     * because no publisher accepts a file behind one.
     */
    private List<Path> discoverWatchedResources(final Set<Path> directories) throws IOException {
        final WatcherConfig watched = watcherConfig;
        final Set<Path> resources = new LinkedHashSet<>();
        for (final Path root : configuredRoots()) {
            for (final Path start : discoveryStarts(root, directories)) {
                resources.addAll(SourceTree.files(root, start, directory -> excludedFromWatch(directory, watched),
                    file -> !isCompilableSource(file) && hasWatchedExtension(file, watched)));
            }
        }
        return List.copyOf(resources);
    }

    /**
     * Returns whether a source can be compiled. One that only a symbolic link or a junction leads to counts as
     * deleted, because its content lies outside the source root.
     */
    private boolean sourceExists(final Path source) {
        final Path root = owningRoot(source);
        return root == null ? Files.exists(source) : SourceTree.isPlainFile(root, normalized(source));
    }

    /** Leaves out sources behind a link, except those whose classes must be retired since the link replaced them. */
    private List<Path> withoutLinkedSources(final List<Path> changedPaths) {
        return changedPaths.stream().filter(path -> {
            final Path source = normalized(path);
            if (!isCompilableSource(source) || !Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || sourceExists(source) || committedSourceContent.containsKey(source)
                || committedSourceOwnership.containsKey(source)) {
                return true;
            }
            LOGGER.log(System.Logger.Level.WARNING,
                "[triumph] Not reading " + source + ", because it is not a regular file inside its source root");
            return false;
        }).toList();
    }

    /**
     * Returns where to look below a source root for the files of the given directories: at the root itself, or
     * directly at the directories inside it, so an unrelated part of a large tree is never read.
     */
    private static List<Path> discoveryStarts(final Path root, final Set<Path> directories) {
        if (directories.stream().anyMatch(root::startsWith)) {
            return SourceTree.isPlainDirectory(root) ? List.of(root) : List.of();
        }
        return directories.stream()
            .filter(directory -> directory.startsWith(root) && Files.isDirectory(directory))
            .filter(directory -> directories.stream()
                .noneMatch(outer -> !outer.equals(directory) && directory.startsWith(outer)))
            .toList();
    }

    private Path owningRoot(final Path path) {
        return owningRoot(path, config.sourceRoots());
    }

    private static Path owningRoot(final Path path, final List<Path> sourceRoots) {
        final Path normalized = normalized(path);
        return sourceRoots.stream()
            .map(ReloadEngine::normalized)
            .filter(normalized::startsWith)
            .max(java.util.Comparator.comparingInt(Path::getNameCount))
            .orElse(null);
    }

    private static boolean hasWatchedExtension(final Path path, final WatcherConfig watched) {
        final String name = path.getFileName().toString();
        final int separator = name.lastIndexOf('.');
        return separator >= 0
            && watched.includedExtensions().contains(name.substring(separator + 1).toLowerCase(Locale.ROOT));
    }

    private static WatcherConfig watcherConfig(final EngineConfig config) {
        final WatcherConfig defaults = WatcherConfig.defaults();
        return new WatcherConfig(
            config.pollInterval(),
            config.quietPeriod(),
            defaults.includedExtensions(),
            defaults.excludedDirectoryNames(),
            defaults.maxBatchSize()).withAdditionalExtensions(WatcherConfig.configuredAdditionalExtensions());
    }

    private static List<Path> copySources(final List<Path> changedSources) {
        if (changedSources == null) {
            throw new IllegalArgumentException("changedSources must not be null");
        }
        final List<Path> sources = List.copyOf(changedSources);
        if (sources.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("changedSources must not contain null");
        }
        return sources;
    }

    private static boolean isJavaSource(final Path path) {
        final Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".java");
    }

    private static boolean isCompilableSource(final Path path) {
        return isJavaSource(path) || isGroovySource(path) && !isGrailsConfiguration(path);
    }

    private static boolean isGroovySource(final Path path) {
        final Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".groovy");
    }

    private static boolean isGrailsConfiguration(final Path path) {
        Path previous = null;
        for (final Path part : path) {
            if (previous != null
                && previous.toString().equalsIgnoreCase("grails-app")
                && part.toString().equalsIgnoreCase("conf")) {
                return true;
            }
            previous = part;
        }
        return false;
    }

    private static List<FileChange> resourceChanges(final List<Path> changedResources) {
        return changedResources.stream()
            .map(path -> new FileChange(path, ChangeKind.MODIFIED, null, null))
            .toList();
    }

    /**
     * Classifies a resource-only batch, then drops paths the eviction handler proves it can apply.
     *
     * <p>Only a rebuild verdict is relaxed, and only for the returned paths; what remains is
     * classified again, so an unrecognized file keeps its own tier. Mixed batches never reach here.</p>
     */
    private ReloadTier classifyResources(final ChangeSet changeSet, final List<Path> resources) {
        final ReloadTier tier = classifier.classify(changeSet);
        if (tier != ReloadTier.CONTEXT_REBUILD || resourceEvictionHandler.isEmpty()) {
            return tier;
        }
        final Set<Path> handled = new LinkedHashSet<>();
        try {
            for (final Path path : resourceEvictionHandler.orElseThrow().resourcesThatDoNotRequireContextRebuild(resources)) {
                handled.add(path.toAbsolutePath().normalize());
            }
        } catch (final RuntimeException uncertain) {
            return tier;
        }
        final List<FileChange> remaining = changeSet.changes().stream()
            .filter(change -> !handled.contains(change.path().toAbsolutePath().normalize()))
            .toList();
        if (remaining.size() == changeSet.changes().size()) {
            return tier;
        }
        return remaining.isEmpty() ? ReloadTier.RESOURCE : classifier.classify(new ChangeSet(remaining));
    }

    private static boolean containsModifiedStructuralClass(final ChangeSet changes) {
        for (final FileChange change : changes.changes()) {
            if (change.kind() != ChangeKind.MODIFIED || change.previousBytes() == null || change.currentBytes() == null) {
                continue;
            }
            try {
                if (ShapeComparator.compare(
                    ClassShapeReader.read(change.previousBytes()), ClassShapeReader.read(change.currentBytes())).structural()) {
                    return true;
                }
            } catch (final RuntimeException ignored) {
                return false;
            }
        }
        return false;
    }

    /** Requires a real initializer difference, because other rules can also force a body edit to rebuild. */
    static boolean containsOnlyInitializerChanges(
        final ChangeSet changes,
        final Predicate<FileChange> initializersUnchanged,
        final Function<String, byte[]> classBytes
    ) {
        if (containsModifiedStructuralClass(changes) || !changes.changes().stream().allMatch(change ->
            change.kind() == ChangeKind.MODIFIED && change.previousBytes() != null && change.currentBytes() != null)) {
            return false;
        }
        try {
            return changes.changes().stream().anyMatch(change ->
                InitializerComparator.changed(change, classBytes) && !initializersUnchanged.test(change));
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    private static Function<String, byte[]> classLookup(
        final Map<String, byte[]> current,
        final Map<String, byte[]> published,
        final ClassLoader loader
    ) {
        return name -> {
            final byte[] bytes = current.get(name);
            return bytes != null ? bytes : published.containsKey(name) ? published.get(name) : libraryTrait(name, loader);
        };
    }

    /**
     * Reads a trait helper or trait/parent interface that isn't part of the application.
     *
     * <p>The constructor of a class runs the initializers of its traits, which can call its methods.
     * Traversing transitive library trait inheritance also needs the trait interfaces themselves. Every
     * Grails controller has such traits, and without their code each edit would need a context rebuild.</p>
     *
     * @return the class bytes, or null for any other class and when the class can't be read
     */
    static byte[] libraryTrait(final String name, final ClassLoader loader) {
        if (loader == null || (!name.contains("$Trait$Helper") && name.matches(".*_(closure|lambda)\\d+"))) {
            return null;
        }
        try (InputStream input = loader.getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (input == null) {
                return null;
            }
            final byte[] bytes = input.readAllBytes();
            if (name.contains("$Trait$Helper")
                || (new ClassReader(bytes).getAccess() & org.objectweb.asm.Opcodes.ACC_INTERFACE) != 0) {
                return bytes;
            }
            return null;
        } catch (final IOException unreadable) {
            return null;
        }
    }

    private static ReloadTier atLeastRebuild(final boolean required, final ReloadTier tier) {
        return required && !tier.atLeast(ReloadTier.CONTEXT_REBUILD) ? ReloadTier.CONTEXT_REBUILD : tier;
    }

    /**
     * Accepts a class whose initializer code is identical when one compiler built both the committed
     * and the edited source.
     *
     * <p>Live bytes usually come from Gradle's compiler. It can emit equivalent generated initializer
     * code, such as Groovy trait setup, in another order. That difference is not a source edit and
     * must not force a context rebuild for an ordinary method body change.</p>
     */
    private Predicate<FileChange> initializersUnchanged(
        final Map<String, byte[]> provenCompilerPrevious,
        final Map<String, byte[]> compilerBytes,
        final Map<String, byte[]> publishedBytes,
        final ClassLoader loader
    ) {
        return change -> {
            final String name = new ClassReader(change.currentBytes()).getClassName().replace('/', '.');
            final Function<String, byte[]> previousClasses = type -> {
                final byte[] proven = provenCompilerPrevious.get(type);
                return proven == null && trustedCompilerBaselineOutputs.contains(type)
                    ? committedCompilerBytes.get(type) : proven;
            };
            final byte[] before = previousClasses.apply(name);
            final byte[] after = compilerBytes.get(name);
            return before != null && after != null && !InitializerComparator.possiblyChanged(
                before, withTraits(previousClasses, publishedBytes, loader),
                after, withTraits(compilerBytes::get, publishedBytes, loader));
        };
    }

    /** A trait whose source didn't change isn't compiled again, so its published helper class is the current one. */
    static Function<String, byte[]> withTraits(
        final Function<String, byte[]> compiled,
        final Map<String, byte[]> published,
        final ClassLoader loader
    ) {
        return name -> {
            final byte[] bytes = compiled.apply(name);
            // A closure class that this compiler didn't write can differ from the one that the caller declares.
            if (bytes != null || !name.contains("$Trait$Helper") && name.matches(".*_(closure|lambda)\\d+")) {
                return bytes;
            }
            return published.containsKey(name) ? published.get(name) : libraryTrait(name, loader);
        };
    }

    private static Set<String> structuralNames(final ChangeSet changes) {
        final Set<String> names = new LinkedHashSet<>();
        for (final FileChange change : changes.changes()) {
            if (change.kind() == ChangeKind.MODIFIED
                && change.previousBytes() != null && change.currentBytes() != null
                && ShapeComparator.compare(ClassShapeReader.read(change.previousBytes()),
                    ClassShapeReader.read(change.currentBytes())).structural()) {
                names.add(new ClassReader(change.currentBytes()).getClassName().replace('/', '.'));
            }
        }
        return names;
    }

    private PublishedReferenceIndex readyReferenceIndex() {
        try {
            PublishedReferenceIndex index = referenceIndex;
            if (index == null) {
                index = referenceScan.get(2, TimeUnit.SECONDS);
            }
            if (index != null && index.matches(config.outputDirectory())) {
                referenceIndex = index;
                return index;
            }
            // A body reload may have published classes before this index was stored. Rescan rather
            // than keeping a stale snapshot that would force every later structural reload to be full.
            index = PublishedReferenceIndex.scan(config.outputDirectory());
            referenceIndex = index;
            return index;
        } catch (final IOException | RuntimeException | ExecutionException | TimeoutException failure) {
            return null;
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private void refreshReferenceIndex(final Set<String> publishedNames) {
        try {
            final PublishedReferenceIndex current = referenceIndex;
            final PublishedReferenceIndex updated = current == null || publishedNames.isEmpty()
                ? PublishedReferenceIndex.scan(config.outputDirectory())
                : current.replacing(config.outputDirectory(), publishedNames);
            referenceIndex = updated.matches(config.outputDirectory())
                ? updated
                : PublishedReferenceIndex.scan(config.outputDirectory());
        } catch (final IOException | RuntimeException failure) {
            referenceIndex = null;
        }
    }

    static boolean allPublishedOutputsPresent(
        final Map<Path, Set<String>> committedOwnership, final Map<String, byte[]> publishedBytes
    ) {
        return committedOwnership.values().stream()
            .flatMap(Set::stream)
            .allMatch(publishedBytes::containsKey);
    }

    static Map<String, byte[]> publishedBytesFor(
        final List<Path> sources,
        final Map<Path, Set<String>> committedOwnership,
        final Map<String, byte[]> publishedBytes
    ) {
        final Map<String, byte[]> selected = new LinkedHashMap<>();
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            final Set<String> owned = committedOwnership.getOrDefault(normalized, Set.of());
            for (final String name : owned) {
                final byte[] bytes = publishedBytes.get(name);
                if (bytes != null) {
                    selected.put(name, bytes);
                }
            }
        }
        return Map.copyOf(selected);
    }

    static GormCompileScope.Selection selectGormStructuralScope(
        final List<Path> allSources,
        final List<Path> requested,
        final Map<Path, byte[]> committedContent,
        final Map<Path, Set<String>> committedOwnership,
        final Map<Path, Set<String>> currentOwnership,
        final Map<String, byte[]> compilerPrevious,
        final Map<String, byte[]> publishedPrevious,
        final PublishedReferenceIndex index,
        final ClassLoader loader,
        final GormTransformCertificate.Verifier verifier
    ) {
        return selectGormStructuralScope(allSources, requested, committedContent, committedOwnership,
            currentOwnership, compilerPrevious, publishedPrevious, index, loader, verifier,
            new GormCompileScope.SourceCache());
    }

    private static GormCompileScope.Selection selectGormStructuralScope(
        final List<Path> allSources,
        final List<Path> requested,
        final Map<Path, byte[]> committedContent,
        final Map<Path, Set<String>> committedOwnership,
        final Map<Path, Set<String>> currentOwnership,
        final Map<String, byte[]> compilerPrevious,
        final Map<String, byte[]> publishedPrevious,
        final PublishedReferenceIndex index,
        final ClassLoader loader,
        final GormTransformCertificate.Verifier verifier,
        final GormCompileScope.SourceCache cache
    ) {
        return GormCompileScope.select(
            new GormCompileScope.Inputs(
                allSources,
                requested,
                committedContent,
                committedOwnership,
                currentOwnership,
                compilerPrevious,
                publishedPrevious,
                index,
                loader,
                null),
            verifier, cache, snapshot -> indexStaticImports(snapshot.keySet(), index,
                path -> java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(snapshot.get(path))).toString()));
    }

    static void verifyGormPrePublication(
        final GormCompileScope.Selection selection,
        final Map<Path, byte[]> compiledSnapshot,
        final List<Path> sourceRoots,
        final ClassLoader loader,
        final GormTransformCertificate.Verifier verifier
    ) throws IOException {
        if (!diskMatches(new ArrayList<>(selection.snapshot().keySet()), selection.snapshot(), sourceRoots)) {
            throw new IOException("GORM compile inputs changed before publication.");
        }
        for (final Path source : selection.sources()) {
            final Path normalized = source.toAbsolutePath().normalize();
            if (!Arrays.equals(selection.snapshot().get(normalized), compiledSnapshot.get(normalized))) {
                throw new IOException("GORM candidate was compiled from different source inputs.");
            }
        }
        final GormTransformCertificate.Certificate providers = verifier.capture(loader);
        if (!providers.certified()) {
            throw new IOException(providers.block());
        }
        if (!selection.compilerFingerprint().equals(providers.fingerprint())) {
            throw new IOException("GORM compiler/provider fingerprint changed before publication.");
        }
    }

    /**
     * Returns the full universe unless a subset is allowed and every referencer is uniquely owned.
     * {@code subsetAllowed} is true when the handler will rebuild, or the batch is Groovy-only
     * without enhanced VM support and therefore cannot take the enhanced-redefinition path.
     */
    static List<Path> selectStructuralSources(
        final List<Path> allSources, final List<Path> requested, final Set<String> structuralNames,
        final Map<String, byte[]> currentBytes, final Map<String, byte[]> previousBytes,
        final Map<Path, Set<String>> currentOwnership, final Map<Path, Set<String>> committedOwnership,
        final PublishedReferenceIndex index, final boolean subsetAllowed
    ) {
        return selectStructuralSources(allSources, requested, structuralNames, currentBytes, previousBytes,
            Map.of(), currentOwnership, committedOwnership, index, subsetAllowed, Map.of(), ignored -> { });
    }

    static List<Path> selectStructuralSources(
        final List<Path> allSources, final List<Path> requested, final Set<String> structuralNames,
        final Map<String, byte[]> currentBytes, final Map<String, byte[]> previousBytes,
        final Map<String, byte[]> sameCompilerPrevious,
        final Map<Path, Set<String>> currentOwnership, final Map<Path, Set<String>> committedOwnership,
        final PublishedReferenceIndex index, final boolean subsetAllowed,
        final Map<Path, byte[]> rebuildBaseline, final java.util.function.Consumer<String> reason
    ) {
        return selectStructuralSources(allSources, requested, structuralNames, currentBytes, previousBytes,
            sameCompilerPrevious, currentOwnership, committedOwnership, index, subsetAllowed,
            rebuildBaseline, reason, List.of());
    }

    static List<Path> selectStructuralSources(
        final List<Path> allSources, final List<Path> requested, final Set<String> structuralNames,
        final Map<String, byte[]> currentBytes, final Map<String, byte[]> previousBytes,
        final Map<String, byte[]> sameCompilerPrevious,
        final Map<Path, Set<String>> currentOwnership, final Map<Path, Set<String>> committedOwnership,
        final PublishedReferenceIndex index, final boolean subsetAllowed,
        final Map<Path, byte[]> rebuildBaseline, final java.util.function.Consumer<String> reason,
        final List<Path> sourceRoots
    ) {
        if (!subsetAllowed || Boolean.getBoolean("triumph.reload.fullStructuralCompile") || index == null) {
            reason.accept(!subsetAllowed ? "subset-disallowed" : index == null ? "index-unavailable" : "forced-full");
            return allSources;
        }
        final Set<Path> importedDependents = staticImportDependents(allSources, structuralNames, index, sourceRoots);
        if (importedDependents == null) {
            reason.accept("static-import-evidence-unavailable");
            return allSources;
        }
        final Map<String, Set<Path>> owners = reverseOwnership(committedOwnership);
        // Current ownership replaces the committed entry for a just-compiled source.
        for (final Map.Entry<Path, Set<String>> entry : currentOwnership.entrySet()) {
            final Path source = entry.getKey().toAbsolutePath().normalize();
            owners.values().forEach(paths -> paths.remove(source));
        }
        currentOwnership.forEach((source, names) -> names.forEach(name -> owners
            .computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(source.toAbsolutePath().normalize())));
        final Set<Path> available = new LinkedHashSet<>(allSources);
        final Set<Path> selected = new LinkedHashSet<>(requested);
        selected.addAll(importedDependents);
        for (final String name : structuralNames) {
            final byte[] previous = previousBytes.get(name);
            final byte[] current = currentBytes.get(name);
            // Previous-text evidence may excuse interface order drift, not a different live hierarchy.
            // Live bytes still govern member safety, publication and rollback.
            final ClassReader livePrevious = previous == null ? null : new ClassReader(previous);
            final ClassReader next = current == null ? null : new ClassReader(current);
            final boolean sameLiveHierarchy = livePrevious != null && next != null
                && Objects.equals(livePrevious.getSuperName(), next.getSuperName())
                && Set.copyOf(Arrays.asList(livePrevious.getInterfaces()))
                    .equals(Set.copyOf(Arrays.asList(next.getInterfaces())));
            final byte[] hierarchyPrevious = sameLiveHierarchy
                ? sameCompilerPrevious.getOrDefault(name, previous) : previous;
            final String unsafe = previous == null || current == null ? "missing-shape"
                : PublishedReferenceIndex.changedHierarchy(hierarchyPrevious, current) ? "hierarchy-changed:canonicalEqual="
                    + sameLiveHierarchy
                    + ":nextGuard=" + index.unsafeMemberAdditionReason(previous, current)
                : index.unsafeMemberAdditionReason(previous, current);
            final boolean methodSignatureChanged =
                "method-removed-or-descriptor-or-access-changed".equals(unsafe);
            final String signatureBlock = methodSignatureChanged
                ? index.signatureClosureBlock(previous, current) : null;
            final String additionBlock = methodSignatureChanged
                ? index.simultaneousAdditionBlock(previous, current) : null;
            final boolean signatureClosure = methodSignatureChanged
                && signatureBlock == null && additionBlock == null;
            final String full = !signatureClosure && unsafe != null
                ? (additionBlock != null ? additionBlock : signatureBlock != null ? signatureBlock : unsafe)
                : PublishedReferenceIndex.changedInlinedConstant(previous, current) ? "inlined-constant-changed"
                // A successful addition proof already excludes every inherited name collision,
                // including constants erased from caller bytecode. Signature edits still need this guard.
                : unsafe != null && index.mayChangeInheritedConstant(previous, current, sameLiveHierarchy) ? "inherited-constant-risk"
                : removesFieldOrConstructor(previous, current) ? "member-removed" : null;
            if (full != null) {
                reason.accept(full + "@" + name);
                return allSources;
            }
            final Set<Path> changedOwners = owners.getOrDefault(name, Set.of());
            if (changedOwners.size() != 1 || !available.contains(changedOwners.iterator().next())) {
                reason.accept("changed-owner-ambiguous:" + name);
                return allSources;
            }
            final Path changedOwner = changedOwners.iterator().next();
            if (changedOwner.toString().replace('\\', '/').contains("/grails-app/domain/")) {
                reason.accept("domain-transform:" + name);
                // GORM transforms can rewrite the other side of an association without a bytecode edge.
                return allSources;
            }
            selected.add(changedOwner);
            // Only proven non-shadowing member additions reach this closure. Static properties and
            // inherited name rebinding can omit the source qualifier from consumer bytecode.
            final Set<String> referencers = new java.util.LinkedHashSet<>(index.dependentsOf(name));
            // A Java registry that only stores a binary name has no compile-time use of the
            // added member. Keep real linkage, source mentions, imports, and inherited callers.
            if (unsafe == null && !rebuildBaseline.isEmpty() && !name.contains("$")) {
                final Set<String> linked = index.compileDependentsOf(name, owners);
                referencers.removeIf(caller -> !linked.contains(caller)
                    && unchangedJavaRegistry(owners.get(caller).iterator().next(), name, rebuildBaseline, sourceRoots));
            }
            // A caller can invoke an inherited member through a subclass without mentioning this class.
            for (final String subclass : index.subclassesOf(name)) {
                referencers.add(subclass);
                referencers.addAll(index.dependentsOf(subclass));
            }
            for (final String referencer : referencers) {
                final Set<Path> sourceOwners = owners.getOrDefault(referencer, Set.of());
                final Path owner = sourceOwners.size() == 1 ? sourceOwners.iterator().next() : null;
                final Path selectedOwner = owner != null && available.contains(owner)
                    ? owner
                    : ownerOfEnclosingClass(referencer, owners, available);
                if (selectedOwner == null) {
                    reason.accept("referencer-owner-unresolved:" + referencer);
                    // A generated class is regenerated only by compiling its enclosing source. When
                    // that source cannot be resolved, omitting the referencer publishes the new
                    // target and leaves the caller on its previous bytecode.
                    return allSources;
                }
                selected.add(selectedOwner);
            }
        }
        return List.copyOf(selected);
    }

    static boolean unchangedJavaRegistry(
        final Path source, final String name, final Map<Path, byte[]> committed
    ) {
        return unchangedJavaRegistry(source, name, committed, List.of());
    }

    static boolean unchangedJavaRegistry(
        final Path source, final String name, final Map<Path, byte[]> committed, final List<Path> sourceRoots
    ) {
        final byte[] expected = committed.get(source);
        if (expected == null || !isJavaSource(source)) {
            return false;
        }
        try {
            if (!Arrays.equals(expected, readGuardedSource(source, sourceRoots))) {
                return false;
            }
            final String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .decode(java.nio.ByteBuffer.wrap(expected)).toString();
            return !text.contains("\\u") && !text.contains("\"\"\"")
                && !GormCompileScope.sourceReferences(source, expected).contains(name.substring(name.lastIndexOf('.') + 1));
        } catch (final IOException unavailable) {
            return false;
        }
    }

    private boolean contentDiffers(final Path source, final Map<Path, byte[]> snapshot) {
        final Path normalized = source.toAbsolutePath().normalize();
        final byte[] committed = committedSourceContent.get(normalized);
        final byte[] current = snapshot.get(normalized);
        return committed == null || current == null || !Arrays.equals(committed, current);
    }

    /**
     * Returns whether {@code source} is a user edit for framework decisions. A deleted source is a
     * change. A source absent from the compilation snapshot is compared with disk so an unchanged
     * file that was only recompiled as a referencer stays unchanged.
     */
    private boolean frameworkSourceChanged(final Path source, final Map<Path, byte[]> snapshot) {
        final Path normalized = source.toAbsolutePath().normalize();
        if (!sourceExists(normalized)) {
            return true;
        }
        final byte[] committed = committedSourceContent.get(normalized);
        if (committed == null) {
            return true;
        }
        final byte[] current = snapshot.get(normalized);
        if (current != null) {
            return !Arrays.equals(committed, current);
        }
        try {
            return !Arrays.equals(committed, readSource(normalized, config.sourceRoots()));
        } catch (final IOException failure) {
            return true;
        }
    }

    /**
     * Returns whether framework adapters must see this source. Unchanged text with unchanged
     * normalized output is only a referencer that was recompiled. Changed output is visible even
     * when the source text was not edited.
     */
    private boolean presentedToFramework(
        final Path source,
        final Map<Path, byte[]> snapshot,
        final Map<Path, Set<String>> ownership,
        final Map<String, byte[]> currentBytes,
        final Map<String, byte[]> previousBytes
    ) {
        return frameworkSourceChanged(source, snapshot)
            || ownedOutputChanged(source, ownership, currentBytes, previousBytes);
    }

    private boolean ownedOutputChanged(
        final Path source,
        final Map<Path, Set<String>> ownership,
        final Map<String, byte[]> currentBytes,
        final Map<String, byte[]> previousBytes
    ) {
        final Path normalized = source.toAbsolutePath().normalize();
        Set<String> names = null;
        for (final Map.Entry<Path, Set<String>> entry : ownership.entrySet()) {
            if (entry.getKey().toAbsolutePath().normalize().equals(normalized)) {
                names = entry.getValue();
                break;
            }
        }
        if (names == null) {
            names = committedSourceOwnership.get(normalized);
        }
        if (names == null) {
            return false;
        }
        for (final String name : names) {
            final byte[] current = currentBytes.get(name);
            if (current == null) {
                continue;
            }
            final byte[] previous = previousBytes.get(name);
            if (previous == null || !Arrays.equals(previous, current)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Sources passed to an in-place framework refresh. Real source or output changes are included.
     * A byte-identical referencer is included only when that path alone would not force a context
     * rebuild, so an unchanged domain is not reported as a domain edit.
     */
    private List<Path> notificationSources(
        final List<Path> lifecycleSources,
        final Map<Path, byte[]> snapshot,
        final Map<Path, Set<String>> ownership,
        final Map<String, byte[]> currentBytes,
        final Map<String, byte[]> previousBytes
    ) {
        final List<Path> notification = new ArrayList<>();
        for (final Path source : lifecycleSources) {
            if (presentedToFramework(source, snapshot, ownership, currentBytes, previousBytes)) {
                notification.add(source);
                continue;
            }
            final boolean forcesRebuild = contextRebuildHandler
                .map(handler -> handler.requiresRebuild(List.of(source)))
                .orElse(false);
            if (!forcesRebuild) {
                notification.add(source);
            }
        }
        return List.copyOf(notification);
    }

    private Map<String, byte[]> referencerBaseline(
        final Path owner,
        final ClassLoader loader,
        final Map<Path, Map<String, byte[]>> cache
    ) throws IOException {
        if (cache.containsKey(owner)) {
            return cache.get(owner);
        }
        if (!isGroovySource(owner)) {
            cache.put(owner, Map.of());
            return Map.of();
        }
        if (!committedSourceContent.containsKey(owner)) {
            cache.put(owner, null);
            return null;
        }
        // Referencers use the same isolated committed-text compile as the original edit.
        // Validate the generation, exact text, loader and output stamp before reusing it.
        final Optional<Map<String, byte[]>> known = engineCompiledBaseline(owner).or(() ->
            isolatedBaselines.lookup(owner, committedSourceContent.get(owner), loader,
                () -> IsolatedBaselines.OutputStamp.of(config.outputDirectory())));
        final Map<String, byte[]> baseline = known.orElseGet(() -> {
            try {
                return compileGroovySnapshots(List.of(owner), loader, committedContent(List.of(owner)));
            } catch (final IOException failure) {
                return null;
            }
        });
        cache.put(owner, baseline);
        return baseline;
    }

    private static byte[] referencerPrevious(
        final String name,
        final Map<String, byte[]> sameCompiler,
        final Map<String, byte[]> baseline,
        final Map<String, byte[]> published,
        final boolean groovyOwner
    ) {
        final byte[] known = sameCompiler.get(name);
        if (known != null) {
            return known;
        }
        final byte[] snapshotted = baseline.get(name);
        if (snapshotted != null) {
            return snapshotted;
        }
        return groovyOwner ? null : published.get(name);
    }

    private boolean publishedClassExists(final String binaryName) {
        final Path classFile = config.outputDirectory().resolve(binaryName.replace('.', '/') + ".class");
        return Files.exists(classFile);
    }

    private static boolean removesFieldOrConstructor(final byte[] previous, final byte[] current) {
        if (previous == null || current == null) {
            return false;
        }
        try {
            return ShapeComparator.compare(ClassShapeReader.read(previous), ClassShapeReader.read(current))
                .reasons().stream().anyMatch(ReloadEngine::fieldOrConstructorChange);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    private static boolean fieldOrConstructorChange(final String reason) {
        return reason.startsWith("field removed:")
            || reason.startsWith("field descriptor changed:")
            || reason.startsWith("field access flags changed:")
            || reason.startsWith("method removed: <")
            || reason.startsWith("method descriptor changed: <")
            || reason.startsWith("method access flags changed: <");
    }

    /**
     * A compiler-generated closure or inner class has no source of its own. Compiling the source that
     * owns its enclosing class regenerates it, so that source is the referencer's owner.
     */
    private static Path ownerOfEnclosingClass(
        final String binaryName,
        final Map<String, Set<Path>> owners,
        final Set<Path> available
    ) {
        String enclosing = binaryName;
        while (enclosing.indexOf('$') >= 0) {
            enclosing = enclosing.substring(0, enclosing.lastIndexOf('$'));
            final Set<Path> found = owners.getOrDefault(enclosing, Set.of());
            if (found.size() == 1 && available.contains(found.iterator().next())) {
                return found.iterator().next();
            }
        }
        return null;
    }

    @FunctionalInterface
    interface StructuralCompiler {
        CapturedCompilation compile(List<Path> sources) throws IOException;
    }

    record CapturedCompilation(CompilationResult result, Map<Path, byte[]> sourceSnapshot) { }

    record StructuralCompilation(
        CompilationResult result, List<Path> sources, Duration duration, Map<Path, byte[]> sourceSnapshot) { }

    private static boolean sameSources(final List<Path> left, final List<Path> right) {
        if (left.size() != right.size()) {
            return false;
        }
        final Set<Path> normalized = left.stream()
            .map(source -> source.toAbsolutePath().normalize())
            .collect(java.util.stream.Collectors.toSet());
        return right.stream().map(source -> source.toAbsolutePath().normalize()).allMatch(normalized::contains);
    }

    /** Retry a failed subset against the complete universe and report the complete result. */
    static StructuralCompilation compileWithFallback(
        final List<Path> selected, final List<Path> allSources, final StructuralCompiler compile
    ) throws IOException {
        final long start = System.nanoTime();
        if (!selected.equals(allSources)) {
            try {
                final CapturedCompilation subset = compile.compile(selected);
                if (subset.result().success()) {
                    return new StructuralCompilation(subset.result(), selected,
                        Duration.ofNanos(System.nanoTime() - start), subset.sourceSnapshot());
                }

            } catch (final IOException | RuntimeException ignored) {
                // The complete compilation is authoritative, including its failure diagnostics.
            }
        }
        final CapturedCompilation complete = compile.compile(allSources);
        return new StructuralCompilation(complete.result(), allSources,
            Duration.ofNanos(System.nanoTime() - start), complete.sourceSnapshot());
    }

    private StructuralCompilation compileStructuralSources(
        final List<Path> selected,
        final List<Path> originallyChanged,
        final List<Path> allSources,
        final ClassLoader loader,
        final PublishedReferenceIndex index,
        final Set<String> structuralNames,
        final Map<String, byte[]> previousBytes,
        final Map<String, byte[]> sameCompilerPrevious,
        final Map<String, byte[]> publishedBytes,
        final Map<Path, Set<String>> currentOwnership,
        final Map<Path, Set<String>> committedOwnership,
        final CompilationResult alreadyCompiled,
        final Map<Path, byte[]> compiledSnapshot,
        final LoadedClassLookup.Snapshot loadedClasses,
        final Set<String> missingLiveEvidence
    ) throws IOException {
        final StructuralCompiler compile = paths -> compileCaptured(paths, loader);
        StructuralCompilation result = sameSources(selected, originallyChanged)
            && diskMatches(selected, compiledSnapshot, config.sourceRoots())
            ? new StructuralCompilation(alreadyCompiled, selected, Duration.ZERO,
                snapshotFor(selected, compiledSnapshot))
            : compileWithFallback(selected, allSources, compile);
        if (result.sources().equals(allSources) || !result.result().success()) {
            return result;
        }
        final Set<Path> compiled = new LinkedHashSet<>(result.sources());
        final Set<String> examined = new LinkedHashSet<>(structuralNames);
        final Map<Path, Map<String, byte[]>> referencerBaselines = new LinkedHashMap<>();
        final Map<String, byte[]> resolvedPrevious = new java.util.HashMap<>();
        for (int round = 0; round < 3; round++) {
            final Set<String> newlyStructural = new LinkedHashSet<>();
            loadedClasses.prefetch(result.result().classBytes().keySet());
            final Map<String, byte[]> normalizedBytes = normalizeGroovyLiveDeclarations(
                result.result().classBytes(), loadedClasses, previousBytes);
            for (final Map.Entry<Path, Set<String>> entry : result.result().sourceOwnership().entrySet()) {
                final Path owner = entry.getKey().toAbsolutePath().normalize();
                if (examined.containsAll(entry.getValue())) {
                    continue;
                }
                final Map<String, byte[]> baseline = sameCompilerPrevious.keySet().containsAll(entry.getValue())
                    ? sameCompilerPrevious : referencerBaseline(owner, loader, referencerBaselines);
                if (baseline == null) {
                    return compileWithFallback(allSources, allSources, compile);
                }
                for (final String name : entry.getValue()) {
                    byte[] before = referencerPrevious(
                        name, previousBytes, baseline, publishedBytes, isGroovySource(owner));
                    final byte[] after = normalizedBytes.get(name);
                    final Optional<Class<?>> loaded = loadedClasses.find(name);
                    if (loaded.isPresent() && after != null) {
                        before = liveClassBytes.rollbackBytes(loaded.orElseThrow());
                        if (before == null) {
                            missingLiveEvidence.add(name);
                            return compileWithFallback(allSources, allSources, compile);
                        }
                    } else if (after != null) {
                        before = unloadedPreviousBytes(name, before, publishedBytes, missingLiveEvidence);
                        if (missingLiveEvidence.contains(name)) {
                            return compileWithFallback(allSources, allSources, compile);
                        }
                    }
                    if (before != null) {
                        resolvedPrevious.put(name, before);
                    }
                    if (before == null && after != null && !examined.contains(name) && publishedClassExists(name)) {
                        return compileWithFallback(allSources, allSources, compile);
                    }
                    if (before != null && after != null && !examined.contains(name)
                        && ShapeComparator.compare(ClassShapeReader.read(before), ClassShapeReader.read(after)).structural()) {
                        newlyStructural.add(name);
                    }
                }
            }
            if (newlyStructural.isEmpty()) {
                return result;
            }
            examined.addAll(newlyStructural);
            final Map<String, byte[]> expansionPrevious = new java.util.HashMap<>(previousBytes);
            final Map<String, byte[]> expansionCompilerPrevious = new java.util.HashMap<>(sameCompilerPrevious);
            referencerBaselines.values().forEach(baseline -> {
                if (baseline != null) {
                    expansionPrevious.putAll(baseline);
                    expansionCompilerPrevious.putAll(baseline);
                }
            });
            expansionPrevious.putAll(resolvedPrevious);
            final List<Path> expanded = withUnpublishedFailures(selectStructuralSources(
                allSources, List.copyOf(compiled), newlyStructural,
                result.result().classBytes(), expansionPrevious, expansionCompilerPrevious, result.result().sourceOwnership(),
                committedOwnership, index, true, Map.of(), ignored -> { }, config.sourceRoots()), allSources);
            if (expanded.equals(allSources) || (round == 2 && !compiled.containsAll(expanded))) {
                final StructuralCompilation full = compileWithFallback(allSources, allSources, compile);
                return new StructuralCompilation(full.result(), full.sources(),
                    result.duration().plus(full.duration()), full.sourceSnapshot());
            }
            if (compiled.containsAll(expanded)) {
                return result;
            }
            compiled.addAll(expanded);
            final StructuralCompilation next = compileWithFallback(List.copyOf(compiled), allSources, compile);
            result = new StructuralCompilation(next.result(), next.sources(),
                result.duration().plus(next.duration()), next.sourceSnapshot());
            if (result.sources().equals(allSources) || !result.result().success()) {
                return result;
            }
        }
        return result;
    }

    private static String compileDetail(final int compiled, final int total, final Duration elapsed) {
        return " compiled " + compiled + " of " + total + " sources in " + elapsed.toMillis() + "ms";
    }

    private List<Path> discoverCompilableSources() throws IOException {
        return discoverCompilableSources(false);
    }

    private List<Path> discoverCompilableSources(final boolean allowEmpty) throws IOException {
        final Set<Path> sources = new LinkedHashSet<>();
        for (final Path sourceRoot : config.sourceRoots()) {
            if (!SourceTree.isPlainDirectory(normalized(sourceRoot))) {
                // Roots already absent at startup (optional Grails/Java directories) are ignored; a root
                // that disappeared while watching still fails closed.
                if (initiallyExistingSourceRoots.contains(sourceRoot.toAbsolutePath().normalize())) {
                    throw new IOException("Configured source root is unavailable for complete structural compilation: "
                        + sourceRoot);
                }
                continue;
            }
            sources.addAll(compilableSourcesBelow(normalized(sourceRoot)));
        }
        if (sources.isEmpty() && !allowEmpty) {
            throw new IOException("No compilable application sources were discovered for structural redefinition.");
        }
        return List.copyOf(sources);
    }

    /** Finds the sources below the given directories. The owning source root still decides what is excluded. */
    private List<Path> discoverCompilableSourcesBelow(final Set<Path> directories) throws IOException {
        final Set<Path> sources = new LinkedHashSet<>();
        for (final Path root : configuredRoots()) {
            for (final Path start : discoveryStarts(root, directories)) {
                sources.addAll(compilableSourcesBelow(start));
            }
        }
        return List.copyOf(sources);
    }

    private List<Path> compilableSourcesBelow(final Path directory) throws IOException {
        final WatcherConfig watched = watcherConfig;
        return SourceTree.files(Objects.requireNonNull(owningRoot(directory), "owning source root"), directory,
            path -> excludedFromWatch(path, watched), ReloadEngine::isCompilableSource);
    }

    private static Map<String, byte[]> readClassBytes(final Path outputDirectory) throws IOException {
        final Map<String, byte[]> bytes = new LinkedHashMap<>();
        if (!Files.isDirectory(outputDirectory)) {
            return bytes;
        }
        try (Stream<Path> paths = Files.walk(outputDirectory)) {
            for (final Path path : paths.filter(Files::isRegularFile)
                .filter(file -> file.getFileName().toString().endsWith(".class")).toList()) {
                final String relative = outputDirectory.relativize(path).toString();
                final String binaryName = relative.substring(0, relative.length() - ".class".length())
                    .replace('/', '.').replace('\\', '.');
                bytes.put(binaryName, Files.readAllBytes(path));
            }
        }
        return bytes;
    }

    private Map<String, byte[]> sameCompilerPreviousBytes(
        final List<Path> compilableSources,
        final PublishedClassBytes diskBytes,
        final ClassLoader targetClassLoader,
        final Map<String, byte[]> provenCompilerPrevious
    ) throws IOException {
        final PendingSnapshot pending = pendingSnapshot;
        pendingSnapshot = null;
        final Map<String, byte[]> reused = new LinkedHashMap<>();
        final List<Path> untrustedSources = new ArrayList<>();
        if (!partitionSnapshotSources(compilableSources, reused, untrustedSources)) {
            cancel(pending);
            return diskBytes;
        }
        if (untrustedSources.isEmpty()) {
            cancel(pending);
            provenCompilerPrevious.putAll(reused);
            return diskBytes.withOverlay(reused);
        }
        final long snapshotStartedAt = System.nanoTime();
        final Map<Path, byte[]> committedText = committedContent(untrustedSources);
        final Map<String, byte[]> compiledSnapshots;
        if (pending != null && pending.matches(untrustedSources, committedText)) {
            final SnapshotResult result = pending.await();
            compiledSnapshots = result.classBytes();
            phases.snapshotSource = result.source();
        } else {
            cancel(pending);
            compiledSnapshots = compileGroovySnapshots(untrustedSources, targetClassLoader, committedText);
            phases.snapshotSource = "inline";
        }
        phases.snapshotNanos = System.nanoTime() - snapshotStartedAt;
        if (compiledSnapshots == null) {
            return diskBytes;
        }
        final Map<String, byte[]> merged = new LinkedHashMap<>(reused);
        merged.putAll(compiledSnapshots);
        provenCompilerPrevious.putAll(merged);
        return diskBytes.withOverlay(merged);
    }

    private Optional<Map<String, byte[]>> engineCompiledBaseline(final Path source) {
        final Set<String> owned = committedSourceOwnership.get(source.toAbsolutePath().normalize());
        if (owned == null || owned.isEmpty()) {
            return Optional.empty();
        }
        final Map<String, byte[]> bytes = new LinkedHashMap<>();
        for (final String name : owned) {
            final byte[] committed = committedCompilerBytes.get(name);
            if (committed == null
                || !trustedCompilerBaselineOutputs.contains(name)
                || !engineCompiledBaselineOutputs.contains(name)) {
                return Optional.empty();
            }
            bytes.put(name, committed);
        }
        return Optional.of(bytes);
    }

    /**
     * Splits the committed Groovy sources of this batch into reusable engine baselines and sources
     * whose previous text must be compiled. Returns false when no committed Groovy source is present.
     */
    private boolean partitionSnapshotSources(
        final List<Path> compilableSources,
        final Map<String, byte[]> reused,
        final List<Path> untrustedSources
    ) {
        final List<Path> groovySources = compilableSources.stream()
            .filter(ReloadEngine::isGroovySource)
            .filter(source -> committedSourceContent.containsKey(source.toAbsolutePath().normalize()))
            .toList();
        if (groovySources.isEmpty()) {
            return false;
        }
        // Reuse only isolated-source output for an isolated edit. Compiling the whole application
        // can change Groovy synthetic fields even when the source itself is unchanged.
        for (final Path source : groovySources) {
            final Optional<Map<String, byte[]>> committed = compilableSources.size() == 1
                ? engineCompiledBaseline(source) : Optional.empty();
            if (committed.isPresent()) {
                reused.putAll(committed.orElseThrow());
            } else {
                untrustedSources.add(source);
            }
        }
        return true;
    }

    private Map<Path, byte[]> committedContent(final List<Path> sources) {
        final Map<Path, byte[]> content = new LinkedHashMap<>();
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            content.put(normalized, committedSourceContent.get(normalized));
        }
        return content;
    }

    /**
     * Starts the previous-text snapshot compile beside the changed-source compile. The snapshot reads
     * only the committed text copied here, so the reload-time result is the same as compiling it inline.
     * A single-source batch may instead use a startup isolated baseline whose evidence still matches.
     */
    private PendingSnapshot beginSnapshotCompile(
        final List<Path> compilableSources,
        final ClassLoader targetClassLoader
    ) {
        final List<Path> untrusted = new ArrayList<>();
        if (!partitionSnapshotSources(compilableSources, new LinkedHashMap<>(), untrusted) || untrusted.isEmpty()) {
            return null;
        }
        final List<Path> sources = List.copyOf(untrusted);
        final Map<Path, byte[]> content = committedContent(sources);
        final boolean isolated = compilableSources.size() == 1;
        final FutureTask<SnapshotResult> task = new FutureTask<>(() -> {
            if (isolated) {
                final Path source = sources.get(0).toAbsolutePath().normalize();
                final Optional<Map<String, byte[]>> background = isolatedBaselines.lookup(
                    source, content.get(source), targetClassLoader,
                    () -> IsolatedBaselines.OutputStamp.of(config.outputDirectory()));
                if (background.isPresent()) {
                    return new SnapshotResult(background.orElseThrow(), "background");
                }
            }
            return new SnapshotResult(
                compileGroovySnapshots(sources, targetClassLoader, content), "concurrent");
        });
        final Thread thread = new Thread(task, "triumph-reload-snapshot");
        thread.setDaemon(true);
        thread.start();
        return new PendingSnapshot(sources, content, task);
    }

    private void cancelPendingSnapshot() {
        cancel(pendingSnapshot);
        pendingSnapshot = null;
    }

    private static void cancel(final PendingSnapshot pending) {
        if (pending != null) {
            pending.task().cancel(false);
        }
    }

    private record SnapshotResult(Map<String, byte[]> classBytes, String source) {
    }

    private record PendingSnapshot(
        List<Path> sources,
        Map<Path, byte[]> content,
        FutureTask<SnapshotResult> task
    ) {
        boolean matches(final List<Path> untrusted, final Map<Path, byte[]> committedText) {
            if (!sources.equals(untrusted) || !content.keySet().equals(committedText.keySet())) {
                return false;
            }
            for (final Map.Entry<Path, byte[]> entry : content.entrySet()) {
                if (!Arrays.equals(entry.getValue(), committedText.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }

        SnapshotResult await() throws IOException {
            try {
                return task.get();
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("Interrupted while compiling the previous source text.");
            } catch (final ExecutionException failure) {
                final Throwable cause = failure.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IOException(cause);
            }
        }
    }

    private Map<String, byte[]> compileGroovySnapshots(
        final List<Path> groovySources,
        final ClassLoader targetClassLoader,
        final Map<Path, byte[]> committedText
    ) throws IOException {
        final Path sourceStaging = fileOperations.createTempDirectory("triumph-reload-snapshot-src-");
        final Path classStaging = fileOperations.createTempDirectory("triumph-reload-snapshot-classes-");
        try {
            final List<Path> snapshots = new ArrayList<>();
            for (final Path source : groovySources) {
                final Path snapshot = groovySnapshotPath(sourceStaging, source);
                fileOperations.createDirectories(snapshot.getParent());
                fileOperations.write(snapshot, committedText.get(source.toAbsolutePath().normalize()));
                snapshots.add(snapshot);
            }
            final CompilationResult compiled = worker.compile(snapshotCompiler,
                snapshots, classStaging, config.outputDirectory(), targetClassLoader, "snapshot");
            return compiled.success() ? compiled.classBytes() : null;
        } finally {
            fileOperations.deleteRecursively(sourceStaging);
            fileOperations.deleteRecursively(classStaging);
        }
    }

    private void awaitCompilerPrewarm() {
        try {
            compiler.awaitPrewarm();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void warmGormSources() {
        if (contextRebuildHandler.isEmpty() || gormWarmup != null || !reloadLock.tryLock()) {
            return;
        }
        try {
            if (closing || gormWarmup != null || Boolean.getBoolean("triumph.reload.fullStructuralCompile")
                || committedSourceContent.keySet().stream().noneMatch(GormCompileScope::isDomainPath)) {
                return;
            }
            // Only detached source facts. Selection revalidates bytes and name resolution on every edit.
            final var content = Map.copyOf(committedSourceContent);
            final var ownership = copyOwnership(committedSourceOwnership);
            final var loader = config.resolveTargetClassLoader();
            final Thread worker = new Thread(() -> {
                try {
                    if (!closing) {
                        gormSourceCache.warm(content, ownership, loader);
                        if (!closing && !Thread.currentThread().isInterrupted()) {
                            content.forEach((path, bytes) -> {
                                if (!closing && !Thread.currentThread().isInterrupted()) {
                                    staticImportCache.read(path, bytes);
                                }
                            });
                        }
                    }
                } finally {
                    if (closing) {
                        gormSourceCache.clear();
                        staticImportCache.clear();
                    }
                }
            }, "triumph-gorm-sources");
            worker.setDaemon(true);
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.setContextClassLoader(ReloadEngine.class.getClassLoader());
            gormWarmup = worker;
            if (!closing) {
                worker.start();
            }
        } catch (final RuntimeException unavailable) {
            // A cold lookup is always valid.
        } finally {
            reloadLock.unlock();
        }
    }

    private void startGrailsBaselineWarmup() {
        final String mode = System.getProperty("triumph.reload.baselineWarmup", "async");
        if ("sync".equalsIgnoreCase(mode)) {
            warmGrailsBaselines();
            return;
        }
        synchronized (this) {
            if (closing || closed || grailsBaselineThread != null) {
                return;
            }
            final Thread thread = new Thread(this::warmGrailsBaselines, "triumph-grails-baselines");
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            thread.setContextClassLoader(ReloadEngine.class.getClassLoader());
            grailsBaselineThread = thread;
            thread.start();
        }
    }

    private void warmGrailsBaselines() {
        final String configured = System.getProperty("triumph.reload.controllerBaselines");
        if ("false".equalsIgnoreCase(configured) || closing || closed || !reloadLock.tryLock()) {
            return;
        }
        final ClassLoader loader;
        final long generation;
        final Map<Path, byte[]> texts = new LinkedHashMap<>();
        try {
            final boolean explicit = "true".equalsIgnoreCase(configured);
            if (closing || closed || !explicit && baselineSources.size() < 20
                || committedSourceContent.keySet().stream().noneMatch(source -> isGroovySource(source)
                    && source.toString().replace('\\', '/').contains("/grails-app/"))) {
                return;
            }
            loader = config.resolveTargetClassLoader();
            generation = isolatedBaselines.generation();
            final PublishedReferenceIndex index = explicit ? null : readyReferenceIndex();
            final List<Path> paths = GrailsBaselineSelection.select(committedSourceContent, committedSourceOwnership,
                index == null ? ignored -> Set.of() : index::dependentsOf, explicit);
            for (final Path source : paths) {
                if (engineCompiledBaseline(source).isEmpty() && !isolatedBaselines.contains(source)) {
                    texts.put(source, committedSourceContent.get(source));
                }
            }
        } catch (final RuntimeException failure) {
            return;
        } finally {
            reloadLock.unlock();
        }
        final long started = System.nanoTime();
        final IsolatedBaselines.OutputStamp stamp = IsolatedBaselines.OutputStamp.of(config.outputDirectory());
        if (stamp == null || texts.isEmpty()) {
            return;
        }
        int warmed = 0;
        for (final Map.Entry<Path, byte[]> entry : texts.entrySet()) {
            if (closing || closed || Thread.currentThread().isInterrupted()
                || isolatedBaselines.generation() != generation
                || reloadLock.isLocked()
                || isolatedBaselines.contains(entry.getKey())) {
                return;
            }
            try {
                final Map<String, String> beforeProps = StagedGroovyWorker.snapshotCompilerProperties();
                final Map<String, byte[]> compiled = compileIsolatedBaseline(
                    entry.getKey(), entry.getValue(), loader);
                if (compiled != null && isolatedBaselines.offer(
                    entry.getKey(), entry.getValue(), loader, generation, stamp, compiled, beforeProps)) {
                    warmed++;
                }
            } catch (final IOException | RuntimeException failure) {
                LOGGER.log(System.Logger.Level.DEBUG, "Grails baseline compile failed for " + entry.getKey(), failure);
            }
        }
        if (warmed > 0 && !closing && !closed && !Thread.currentThread().isInterrupted()) {
            try {
                prepareFinderBaseline(texts, loader, generation, stamp);
            } catch (final IOException | RuntimeException unavailable) {
                LOGGER.log(System.Logger.Level.DEBUG, "Finder control unavailable", unavailable);
            }
            LOGGER.log(System.Logger.Level.INFO, "Warmed " + warmed + " Grails baseline(s) in "
                + Duration.ofNanos(System.nanoTime() - started).toMillis() + "ms.");
        }
    }

    // One bounded group on the persistent Groovy worker only. Compile outside reloadLock, then
    // publish the control only if no transaction or classpath change intervened.
    private void prepareFinderBaseline(final Map<Path, byte[]> candidates, final ClassLoader loader,
        final long generation, final IsolatedBaselines.OutputStamp stamp) throws IOException {
        if (!worker.enabledFor(loader, config.outputDirectory()) || closing || !reloadLock.tryLock()) {
            return;
        }
        final List<Path> group;
        final Map<Path, byte[]> original;
        final Map<String, byte[]> published;
        final Set<String> family = new LinkedHashSet<>();
        try {
            if (closing || isolatedBaselines.generation() != generation || contextRebuildHandler.isEmpty()
                || postRedefinitionHandler.isEmpty() || Boolean.getBoolean("triumph.reload.fullStructuralCompile")
                || !enhancedRedefinitionSupported.getAsBoolean()) {
                return;
            }
            group = FinderBaseline.predict(candidates, committedSourceOwnership, referenceIndex);
            if (group.isEmpty() || !committedSourceContent.keySet().containsAll(group)) {
                return;
            }
            if (!trustedCompilerBaselineOutputs.containsAll(committedPublishedBytes.keySet())) {
                return;
            }
            published = Map.copyOf(committedPublishedBytes);
            original = Map.copyOf(committedContent(group));
            group.forEach(path -> family.addAll(committedSourceOwnership.get(path)));
        } finally {
            reloadLock.unlock();
        }
        final var providers = GormTransformCertificate.capture(loader);
        if (!providers.certified() || closing || isolatedBaselines.generation() != generation
            || !stamp.equals(IsolatedBaselines.OutputStamp.of(config.outputDirectory()))
            || !FinderBaseline.sameOutput(config.outputDirectory(), published)) {
            return;
        }
        if (closing || isolatedBaselines.generation() != generation || reloadLock.isLocked()) {
            return;
        }
        final Map<String, String> beforeProps = StagedGroovyWorker.snapshotCompilerProperties();
        final var control = compileBaseline(group, original, loader, true);
        if (control == null || !family.equals(control.keySet()) || closing
            || !beforeProps.equals(StagedGroovyWorker.snapshotCompilerProperties())
            || !stamp.equals(IsolatedBaselines.OutputStamp.of(config.outputDirectory()))
            || !FinderBaseline.sameOutput(config.outputDirectory(), published)
            || !providers.equals(GormTransformCertificate.capture(loader)) || !reloadLock.tryLock()) {
            return;
        }
        try {
            if (!closing && isolatedBaselines.generation() == generation
                && beforeProps.equals(StagedGroovyWorker.snapshotCompilerProperties())) {
                finderBaseline = new FinderBaseline(group, original, loader, generation, stamp,
                    providers.fingerprint(), beforeProps, control);
                publishSpeculativeContext();
                LOGGER.log(System.Logger.Level.INFO, "Warmed one finder control with " + group.size() + " sources.");
            }
        } finally {
            reloadLock.unlock();
        }
    }

    /**
     * Compiles each committed Groovy source in isolation on a low-priority daemon thread after the
     * watcher starts. This also warms the in-process Groovy compiler and its transforms before the
     * first edit. Results are only offered to {@link IsolatedBaselines}; nothing here mutates
     * reload state, and each result is checked again when a reload wants to use it.
     */
    private void startIsolatedBaselines() {
        if (!Boolean.getBoolean("triumph.reload.startupBaselines")) {
            return;
        }
        if (baselineThread != null) {
            return;
        }
        final ClassLoader loader;
        final List<Path> sources = new ArrayList<>();
        final Map<Path, byte[]> content = new LinkedHashMap<>();
        final long generation;
        // start() holds this monitor; never wait here for a reload that might need it.
        if (!reloadLock.tryLock()) {
            return;
        }
        try {
            for (final Map.Entry<Path, byte[]> entry : committedSourceContent.entrySet()) {
                if (isGroovySource(entry.getKey()) && engineCompiledBaseline(entry.getKey()).isEmpty()) {
                    sources.add(entry.getKey());
                    content.put(entry.getKey(), entry.getValue());
                }
            }
            if (sources.isEmpty()) {
                return;
            }
            loader = config.resolveTargetClassLoader();
            generation = isolatedBaselines.generation();
        } catch (final RuntimeException failure) {
            return;
        } finally {
            reloadLock.unlock();
        }
        sources.sort(java.util.Comparator.comparingInt(ReloadEngine::baselinePriority));
        final Thread thread = new Thread(
            () -> compileIsolatedBaselines(sources, content, loader, generation), "triumph-reload-baselines");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        baselineThread = thread;
        thread.start();
    }

    private void compileIsolatedBaselines(
        final List<Path> sources,
        final Map<Path, byte[]> content,
        final ClassLoader loader,
        final long generation
    ) {
        final IsolatedBaselines.OutputStamp stamp = IsolatedBaselines.OutputStamp.of(config.outputDirectory());
        if (stamp == null) {
            return;
        }
        for (final Path source : sources) {
            if (closing || Thread.currentThread().isInterrupted() || isolatedBaselines.generation() != generation) {
                return;
            }
            try {
                final Map<String, String> beforeProps = StagedGroovyWorker.snapshotCompilerProperties();
                final Map<String, byte[]> compiled = compileIsolatedBaseline(source, content.get(source), loader);
                isolatedBaselines.offer(source, content.get(source), loader, generation, stamp, compiled, beforeProps);
            } catch (final IOException | RuntimeException failure) {
                LOGGER.log(System.Logger.Level.DEBUG, "Isolated baseline compile failed for " + source, failure);
            }
        }
    }

    /** Uses plain file operations: background work must not consume injected reload failures. */
    private Map<String, byte[]> compileIsolatedBaseline(
        final Path source,
        final byte[] text,
        final ClassLoader loader
    ) throws IOException {
        return compileBaseline(List.of(source), Map.of(source, text), loader, false);
    }

    private Map<String, byte[]> compileBaseline(final List<Path> sources, final Map<Path, byte[]> contents,
        final ClassLoader loader, final boolean finder) throws IOException {
        if (closing || closed || Thread.currentThread().isInterrupted()) {
            return null;
        }
        final Path sourceStaging = Files.createTempDirectory("triumph-reload-baseline-src-");
        try {
            final List<Path> snapshots = new ArrayList<>();
            for (final Path source : sources) {
                if (closing || closed || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                final Path snapshot = groovySnapshotPath(sourceStaging, source);
                Files.createDirectories(snapshot.getParent());
                Files.write(snapshot, contents.get(source));
                snapshots.add(snapshot);
            }
            if (closing || closed || Thread.currentThread().isInterrupted()) {
                return null;
            }
            final Path classStaging = Files.createTempDirectory("triumph-reload-baseline-classes-");
            try {
                final CompilationResult compiled = finder
                    ? worker.compileRemote(baselineCompiler, snapshots, classStaging, config.outputDirectory(),
                        loader, "finder-control")
                    : worker.compile(baselineCompiler, snapshots, classStaging, config.outputDirectory(),
                        loader, "baseline");
                return compiled.success() ? compiled.classBytes() : null;
            } finally {
                deleteQuietly(classStaging);
            }
        } finally {
            deleteQuietly(sourceStaging);
        }
    }

    private static void deleteQuietly(final Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            for (final Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (final IOException | RuntimeException ignored) {
            // A leftover temp directory is outside the application output.
        }
    }

    private static int baselinePriority(final Path source) {
        final String text = source.toString().replace('\\', '/');
        return text.contains("/grails-app/controllers/") || text.contains("/grails-app/services/")
            || text.contains("/grails-app/taglib/") || text.endsWith("Interceptor.groovy") ? 0 : 1;
    }

    /** Test seam: waits for the startup isolated baseline thread. */
    boolean awaitIsolatedBaselines(final Duration timeout) throws InterruptedException {
        final Thread thread = baselineThread;
        if (thread == null) {
            return false;
        }
        thread.join(timeout.toMillis());
        return !thread.isAlive();
    }

    /** Test seam: whether a startup isolated baseline is recorded for the source. */
    boolean hasIsolatedBaseline(final Path source) {
        return isolatedBaselines.contains(source);
    }

    /** Test seam: the per-phase suffix of the last reload detail. */
    String lastPhaseDetail() {
        return phases.detail();
    }

    private static final class ReloadPhases {
        private long beforeClassificationNanos;
        private long beforeRedefinitionNanos;
        private long companionsNanos;
        private long prepareNanos;
        private long frameworkScopeNanos;
        private long recheckNanos;
        private long publicationNanos;
        private long snapshotNanos;
        private long previewNanos;
        private String scopeReason = "not-structural";
        private String snapshotSource = "none";
        private long classifyNanos;
        private boolean warmControl;
        private boolean speculativeHit;
        private long gormSelectNanos;
        private long gormCompileNanos;
        private long gormValidateNanos;
        private long gormVerifyNanos;
        private long gormOwnershipNanos;
        private long preloadNanos;
        private long redefineNanos;
        private long refreshNanos;

        void reset() {
            beforeClassificationNanos = 0;
            beforeRedefinitionNanos = 0;
            companionsNanos = 0;
            prepareNanos = 0;
            frameworkScopeNanos = 0;
            recheckNanos = 0;
            publicationNanos = 0;
            snapshotNanos = 0;
            previewNanos = 0;
            scopeReason = "not-structural";
            snapshotSource = "none";
            classifyNanos = 0;
            warmControl = false;
            speculativeHit = false;
            gormSelectNanos = 0;
            gormCompileNanos = 0;
            gormValidateNanos = 0;
            gormVerifyNanos = 0;
            gormOwnershipNanos = 0;
            preloadNanos = 0;
            redefineNanos = 0;
            refreshNanos = 0;
        }

        String detail() {
            return " phases: snapshot=" + millis(snapshotNanos) + "ms(" + snapshotSource + ")"
                + " preview=" + millis(previewNanos) + "ms"
                + " scope=" + scopeReason
                + " classify=" + millis(classifyNanos) + "ms"
                + " redefine=" + millis(redefineNanos) + "ms"
                + " refresh=" + millis(refreshNanos) + "ms"
                + " beforeClassify=" + millis(beforeClassificationNanos) + "ms"
                + (beforeRedefinitionNanos == 0 ? "" : " beforeRedefine=" + millis(beforeRedefinitionNanos)
                    + "ms publish=" + millis(publicationNanos) + "ms companions=" + millis(companionsNanos)
                    + "ms preload=" + millis(preloadNanos) + "ms"
                    + " prepare=" + millis(prepareNanos) + "ms frameworkScope=" + millis(frameworkScopeNanos)
                    + "ms recheck=" + millis(recheckNanos) + "ms")
                + (warmControl ? " control=prepared" : "")
                + (speculativeHit ? " speculative=hit" : "")
                + (gormSelectNanos == 0 ? "" : " gormSelect=" + millis(gormSelectNanos) + "ms"
                    + " gormCompile=" + millis(gormCompileNanos) + "ms"
                    + " gormValidate=" + millis(gormValidateNanos) + "ms"
                    + " gormVerify=" + millis(gormVerifyNanos) + "ms"
                    + " gormOwnership=" + millis(gormOwnershipNanos) + "ms");
        }

        private static long millis(final long nanos) {
            return TimeUnit.NANOSECONDS.toMillis(nanos);
        }
    }

    private Path groovySnapshotPath(final Path staging, final Path source) {
        final Path absolute = source.toAbsolutePath().normalize();
        for (int index = 0; index < absolute.getNameCount(); index++) {
            if ("grails-app".equals(absolute.getName(index).toString())) {
                return staging.resolve(absolute.subpath(index, absolute.getNameCount()));
            }
        }
        final String topLevel = topLevelBinaryName(source);
        if (topLevel != null) {
            final String extension = isJavaSource(source) ? ".java" : ".groovy";
            return staging.resolve(topLevel.replace('.', '/') + extension);
        }
        return staging.resolve(source.getFileName());
    }

    private CompilationResult compileInStaging(
        final List<Path> sourceFiles,
        final ClassLoader targetClassLoader
    ) throws IOException {
        final Path stagingDirectory = fileOperations.createTempDirectory("triumph-reload-classes-");
        Exception compilationFailure = null;
        try {
            if (sourceFiles.isEmpty()) {
                return new CompilationResult(true, Map.of(), Map.of(), List.of(), Duration.ZERO);
            }
            final CompilationResult compiled = worker.compile(compiler, sourceFiles, stagingDirectory,
                config.outputDirectory(), targetClassLoader, "edit");
            runPendingCompilationReadHook();
            return compiled;
        } catch (final IOException | RuntimeException exception) {
            compilationFailure = exception;
            throw exception;
        } finally {
            try {
                fileOperations.deleteRecursively(stagingDirectory);
            } catch (final IOException | RuntimeException cleanupFailure) {
                if (compilationFailure != null) {
                    compilationFailure.addSuppressed(cleanupFailure);
                } else {
                    throw cleanupFailure;
                }
            }
        }
    }

    /**
     * Establishes which classes disappear with the deleted sources of this batch.
     *
     * <p>Startup provenance covers only the directory the engine publishes to. A Java source whose
     * classes live in a sibling output therefore starts without any owned class, and deleting it would
     * look like an empty change.</p>
     *
     * @return whether every deleted source has certain ownership
     */
    private boolean resolveRetiredClasses(final List<Path> sources) throws IOException {
        final Map<Path, RetiredClasses> retired = new LinkedHashMap<>();
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            if (sourceExists(normalized)) {
                continue;
            }
            final SiblingClassOutputs.Attribution attribution = SiblingClassOutputs.attribute(
                config.outputDirectory(), normalized, committedSourceContent, committedSourceOwnership);
            if (attribution.ambiguity() != null) {
                LOGGER.log(System.Logger.Level.WARNING,
                    "Classes of the deleted source " + normalized + " are ambiguous: " + attribution.ambiguity());
                return false;
            }
            // Sibling classes stay out of the committed ownership. Another build can give them a new owner,
            // so a retry must verify them again.
            final Set<String> published = new LinkedHashSet<>(
                committedSourceOwnership.getOrDefault(normalized, Set.of()));
            for (final String name : Stream.concat(List.copyOf(published).stream(), attribution.classes().keySet().stream())
                .distinct().toList()) {
                final Path classFile = classFile(name);
                if (!Files.isRegularFile(classFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                final byte[] bytes = fileOperations.readAllBytes(classFile);
                final String recorded = SiblingClassOutputs.sourceFile(bytes);
                if (normalized.getFileName().toString().equals(recorded)) {
                    published.add(name);
                } else if (published.contains(name)
                    && !Arrays.equals(bytes, committedPublishedBytes.get(name))) {
                    // A class without a source file name proves no owner either, so the recorded one is stale.
                    LOGGER.log(System.Logger.Level.WARNING, "Classes of the deleted source " + normalized
                        + " are ambiguous: another build replaced " + classFile + " with a class "
                        + (recorded == null ? "that does not name its source file" : "of " + recorded));
                    return false;
                }
            }
            retired.put(normalized, new RetiredClasses(published, attribution.classes()));
        }
        retiredClasses = Map.copyOf(retired);
        return true;
    }

    /**
     * Returns the classes whose files in the engine's own output this batch may replace or remove.
     *
     * <p>A class that a deleted source left only in a sibling output still makes the batch a rebuild. A file
     * of the same name in the engine's output then belongs to another source and must stay, unless this batch
     * compiled it or a source of this batch is known to own it.</p>
     */
    private Set<String> publishedNames(
        final Set<String> affectedNames,
        final List<Path> sources,
        final Map<String, byte[]> currentBytes
    ) {
        final Set<String> siblingOnly = new LinkedHashSet<>();
        retiredClasses.values().forEach(retired -> siblingOnly.addAll(retired.siblings().keySet()));
        retiredClasses.values().forEach(retired -> siblingOnly.removeAll(retired.published()));
        siblingOnly.removeAll(currentBytes.keySet());
        sources.forEach(source -> siblingOnly.removeAll(
            committedSourceOwnership.getOrDefault(source.toAbsolutePath().normalize(), Set.of())));
        if (siblingOnly.isEmpty()) {
            return affectedNames;
        }
        final Set<String> published = new LinkedHashSet<>(affectedNames);
        published.removeAll(siblingOnly);
        return published;
    }

    private OwnershipResolution affectedClassNames(
        final List<Path> sources,
        final Map<String, byte[]> previousBytes,
        final Map<String, byte[]> currentBytes
    ) {
        final Set<String> affected = new LinkedHashSet<>();
        for (final Map.Entry<String, byte[]> entry : currentBytes.entrySet()) {
            if (!Arrays.equals(previousBytes.get(entry.getKey()), entry.getValue())) {
                affected.add(entry.getKey());
            }
        }
        boolean ambiguous = false;
        for (final Path source : sources) {
            final Path normalizedSource = source.toAbsolutePath().normalize();
            final Set<String> ownedNames = committedSourceOwnership.get(normalizedSource);
            if (ownedNames != null) {
                affected.addAll(ownedNames);
                final RetiredClasses retired = retiredClasses.get(normalizedSource);
                if (retired != null) {
                    affected.addAll(retired.names());
                }
            } else if (!sourceExists(source)) {
                // A deleted source has no compilable declaration from which exact ownership can be
                // recovered. Its path is not evidence of its declared package, so inferred names
                // must never be published or deleted.
                ambiguous = true;
            } else if (!baselineDiscoveryAvailable || baselineSources.contains(normalizedSource)) {
                // This source existed when the engine was constructed, but baseline compilation did
                // not establish its exact outputs. Current output cannot reveal classes removed by
                // this first edit, so publication would risk leaving stale live classes behind.
                ambiguous = true;
            } else {
                final String topLevelName = topLevelBinaryName(source);
                if (topLevelName != null) {
                    if (hasCompetingSource(source, topLevelName)) {
                        ambiguous = true;
                    } else {
                        previousBytes.keySet().stream()
                            .filter(name -> name.equals(topLevelName) || name.startsWith(topLevelName + '$'))
                            .forEach(affected::add);
                    }
                }
            }
        }
        return new OwnershipResolution(affected, ambiguous);
    }

    private boolean hasOwnershipConflict(
        final List<Path> changedSources,
        final Map<Path, Set<String>> currentOwnership,
        final Set<String> previouslyPublishedNames
    ) {
        final Set<Path> changed = changedSources.stream()
            .map(path -> path.toAbsolutePath().normalize())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        final Map<Path, Set<String>> normalizedCurrent = new LinkedHashMap<>();
        currentOwnership.forEach((source, names) -> normalizedCurrent.put(
            source.toAbsolutePath().normalize(), Set.copyOf(names)));

        final Map<String, Set<Path>> currentOwnersByName = reverseOwnership(normalizedCurrent);
        if (currentOwnersByName.values().stream().anyMatch(owners -> owners.size() > 1)) {
            return true;
        }
        final Map<String, Set<Path>> committedOwnersByName = reverseOwnership(committedSourceOwnership);
        for (final Map.Entry<String, Set<Path>> entry : currentOwnersByName.entrySet()) {
            final String name = entry.getKey();
            final Path currentOwner = entry.getValue().iterator().next();
            if (previouslyPublishedNames.contains(name) && !committedOwnersByName.containsKey(name)) {
                return true;
            }
            for (final Path previousOwner : committedOwnersByName.getOrDefault(name, Set.of())) {
                if (previousOwner.equals(currentOwner)) {
                    continue;
                }
                if (!changed.contains(previousOwner)
                    || normalizedCurrent.getOrDefault(previousOwner, Set.of()).contains(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, Set<Path>> reverseOwnership(final Map<Path, Set<String>> ownership) {
        final Map<String, Set<Path>> reversed = new LinkedHashMap<>();
        ownership.forEach((source, names) -> names.forEach(name -> reversed
            .computeIfAbsent(name, ignored -> new LinkedHashSet<>())
            .add(source.toAbsolutePath().normalize())));
        return reversed;
    }

    private boolean hasCompetingSource(final Path changedSource, final String binaryName) {
        final Path normalizedChangedSource = changedSource.toAbsolutePath().normalize();
        final String relativeName = binaryName.replace('.', '/');
        for (final Path sourceRoot : config.sourceRoots()) {
            final Path normalizedRoot = sourceRoot.toAbsolutePath().normalize();
            for (final String extension : List.of(".java", ".groovy")) {
                final Path candidate = normalizedRoot.resolve(relativeName + extension).normalize();
                if (!candidate.equals(normalizedChangedSource) && Files.isRegularFile(candidate)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void commitOwnership(
        final List<Path> sources,
        final Map<Path, Set<String>> currentOwnership,
        final Set<String> currentNames,
        final Map<Path, byte[]> sourceContentSnapshot
    ) {
        for (final Path source : sources) {
            final Path normalizedSource = source.toAbsolutePath().normalize();
            if (!sourceContentSnapshot.containsKey(normalizedSource)) {
                committedSourceOwnership.remove(normalizedSource);
                continue;
            }
            final Set<String> exactOwnership = currentOwnership.get(normalizedSource);
            if (exactOwnership != null) {
                committedSourceOwnership.put(normalizedSource, Set.copyOf(exactOwnership));
                continue;
            }
            final String topLevelName = topLevelBinaryName(source);
            if (topLevelName != null) {
                committedSourceOwnership.put(normalizedSource, currentNames.stream()
                    .filter(name -> name.equals(topLevelName) || name.startsWith(topLevelName + '$'))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet()));
            }
        }
    }

    private Set<Path> changedCompilationSources(
        final List<Path> sources,
        final List<Path> explicitlyRequestedSources,
        final Map<Path, byte[]> sourceContentSnapshot
    ) {
        final Set<Path> changed = explicitlyRequestedSources.stream()
            .map(source -> source.toAbsolutePath().normalize())
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            final byte[] committed = committedSourceContent.get(normalized);
            if (committed == null || !Arrays.equals(committed, sourceContentSnapshot.get(normalized))) {
                changed.add(normalized);
            }
        }
        return changed;
    }

    /**
     * Runs once, after the next compilation has read its sources and before that attempt is accepted.
     * Tests use this to save a newer edit inside the compile/commit window.
     */
    void runAfterNextCompilationRead(final Runnable action) {
        afterCompilationRead = Objects.requireNonNull(action, "action");
    }

    private void runPendingCompilationReadHook() {
        final Runnable pending = afterCompilationRead;
        if (pending == null) {
            return;
        }
        afterCompilationRead = null;
        pending.run();
    }

    private CapturedCompilation compileCaptured(
        final List<Path> sourceFiles,
        final ClassLoader targetClassLoader
    ) throws IOException {
        IOException unstable = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            final Map<Path, byte[]> before = snapshotSourceContent(sourceFiles, config.sourceRoots());
            final CompilationResult result = compileInStaging(sourceFiles, targetClassLoader);
            if (sameSnapshot(before, snapshotSourceContent(sourceFiles, config.sourceRoots()))) {
                return new CapturedCompilation(result, before);
            }
            unstable = new IOException("Source changed while compiling; the compilation was not applied.");
        }
        throw unstable;
    }

    private static boolean diskMatches(
        final List<Path> sources, final Map<Path, byte[]> snapshot, final List<Path> sourceRoots
    ) throws IOException {
        final Map<Path, byte[]> expected = snapshotFor(sources, snapshot);
        return expected != null && sameSnapshot(expected, snapshotSourceContent(sources, sourceRoots));
    }

    private static Map<Path, byte[]> snapshotFor(final List<Path> sources, final Map<Path, byte[]> snapshot) {
        final Map<Path, byte[]> selected = new LinkedHashMap<>();
        for (final Path source : sources) {
            final byte[] content = snapshot.get(source.toAbsolutePath().normalize());
            if (content == null) {
                return null;
            }
            selected.put(source.toAbsolutePath().normalize(), content);
        }
        return Map.copyOf(selected);
    }

    private static boolean sameSnapshot(final Map<Path, byte[]> left, final Map<Path, byte[]> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (final Map.Entry<Path, byte[]> entry : left.entrySet()) {
            if (!Arrays.equals(entry.getValue(), right.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private boolean excludedFromWatch(final Path source, final WatcherConfig watched) {
        final Path owningRoot = owningRoot(source);
        return owningRoot != null && com.triumphinteractive.reload.watch.SourceWatcher.isExcludedUnderRoot(
            owningRoot, normalized(source), watched);
    }

    private static Set<Path> staticImportDependents(
        final List<Path> sources, final Set<String> changedNames, final PublishedReferenceIndex index,
        final List<Path> sourceRoots
    ) {
        final var lookup = indexStaticImports(sources, index,
            path -> new String(readGuardedSource(path, sourceRoots), java.nio.charset.StandardCharsets.UTF_8));
        return lookup == null ? null : lookup.apply(changedNames);
    }

    private record ParsedStaticImports(boolean unscannable, Set<String> namedTargets, Set<String> wildcardTargets) {
        static final ParsedStaticImports UNSCANNABLE = new ParsedStaticImports(true, Set.of(), Set.of());
    }

    private static ParsedStaticImports parseStaticImports(final Path source, final String text) {
        if (text.contains("\\u") || text.contains("\"\"\"")
            || isGroovySource(source) && groovyLiteralIsUnscanned(text)) {
            return ParsedStaticImports.UNSCANNABLE;
        }
        final String stripped = stripSourceComments(text, isGroovySource(source));
        if (stripped == null) {
            return ParsedStaticImports.UNSCANNABLE;
        }
        final Set<String> namedTargets = new LinkedHashSet<>();
        final Set<String> wildcardTargets = new LinkedHashSet<>();
        final java.util.regex.Matcher imports = STATIC_IMPORT.matcher(stripped);
        while (imports.find()) {
            final java.util.regex.Matcher target = STATIC_IMPORT_TARGET.matcher(stripped);
            target.region(imports.end(), stripped.length());
            if (!target.lookingAt()) {
                return ParsedStaticImports.UNSCANNABLE;
            }
            final String rawOwner = target.group(1).replaceAll("\\s", "");
            if ("*".equals(target.group(2))) {
                wildcardTargets.add(rawOwner);
            } else {
                namedTargets.add(rawOwner);
            }
        }
        return new ParsedStaticImports(false, Set.copyOf(namedTargets), Set.copyOf(wildcardTargets));
    }

    private static final class StaticImportCache {
        private record Entry(byte[] bytes, ParsedStaticImports parsed) { }

        private final java.util.concurrent.ConcurrentHashMap<Path, Entry> entries =
            new java.util.concurrent.ConcurrentHashMap<>();

        ParsedStaticImports read(final Path source, final byte[] bytes) {
            final Path normalized = source.toAbsolutePath().normalize();
            final Entry cached = entries.get(normalized);
            if (cached != null && Arrays.equals(cached.bytes(), bytes)) {
                return cached.parsed();
            }
            final byte[] snapshot = bytes.clone();
            final ParsedStaticImports parsed;
            try {
                final String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(snapshot)).toString();
                parsed = parseStaticImports(normalized, text);
            } catch (final IOException invalidUtf8) {
                entries.put(normalized, new Entry(snapshot, ParsedStaticImports.UNSCANNABLE));
                return ParsedStaticImports.UNSCANNABLE;
            }
            entries.put(normalized, new Entry(snapshot, parsed));
            return parsed;
        }

        void retainAll(final Set<Path> active) {
            entries.keySet().retainAll(active);
        }

        void clear() {
            entries.clear();
        }
    }

    private Function<Set<String>, Set<Path>> indexStaticImportsCached(
        final Map<Path, byte[]> snapshot, final PublishedReferenceIndex index
    ) {
        final Map<String, Set<Path>> named = new LinkedHashMap<>();
        final Set<String> wildcards = new LinkedHashSet<>();
        for (final Map.Entry<Path, byte[]> entry : snapshot.entrySet()) {
            final Path source = entry.getKey();
            final ParsedStaticImports parsed = staticImportCache.read(source, entry.getValue());
            if (parsed.unscannable() || !accumulateStaticImports(source, parsed, index, named, wildcards)) {
                return null;
            }
        }
        staticImportCache.retainAll(snapshot.keySet());
        return staticImportMatcher(index, named, wildcards);
    }

    private static boolean accumulateStaticImports(
        final Path source, final ParsedStaticImports parsed, final PublishedReferenceIndex index,
        final Map<String, Set<Path>> named, final Set<String> wildcards
    ) {
        for (final String rawOwner : parsed.wildcardTargets()) {
            final String owner = resolveStaticImportOwner(rawOwner, index);
            if (owner == null) {
                return false;
            }
            wildcards.add(owner);
        }
        for (final String rawOwner : parsed.namedTargets()) {
            final String owner = resolveStaticImportOwner(rawOwner, index);
            if (owner == null) {
                return false;
            }
            named.computeIfAbsent(owner, ignored -> new LinkedHashSet<>()).add(source);
        }
        return true;
    }

    private static Function<Set<String>, Set<Path>> staticImportMatcher(
        final PublishedReferenceIndex index, final Map<String, Set<Path>> named, final Set<String> wildcards
    ) {
        return changedNames -> {
            final Set<String> related = new LinkedHashSet<>(changedNames);
            for (final String name : changedNames) {
                related.addAll(index.subclassesOf(name));
                related.addAll(index.ancestorsOf(name));
            }
            final Set<Path> selected = new LinkedHashSet<>();
            for (final String owner : related) {
                if (wildcards.contains(owner)) {
                    return null;
                }
                selected.addAll(named.getOrDefault(owner, Set.of()));
            }
            return selected;
        };
    }

    @FunctionalInterface
    private interface SourceText {
        String read(Path source) throws IOException;
    }

    // GORM expands a transitive closure. Parse imports once from the exact snapshot it validated.
    private static Function<Set<String>, Set<Path>> indexStaticImports(
        final Iterable<Path> sources, final PublishedReferenceIndex index, final SourceText reader
    ) {
        final Map<String, Set<Path>> named = new LinkedHashMap<>();
        final Set<String> wildcards = new LinkedHashSet<>();
        for (final Path source : sources) {
            try {
                final ParsedStaticImports parsed = parseStaticImports(source, reader.read(source));
                if (parsed.unscannable() || !accumulateStaticImports(source, parsed, index, named, wildcards)) {
                    return null;
                }
            } catch (final IOException failure) {
                return null;
            }
        }
        return staticImportMatcher(index, named, wildcards);
    }

    private static String resolveStaticImportOwner(final String owner, final PublishedReferenceIndex index) {
        String binary = owner;
        while (true) {
            if (index.contains(binary) || ReloadEngine.class.getClassLoader()
                .getResource(binary.replace('.', '/') + ".class") != null) {
                return binary;
            }
            final int separator = binary.lastIndexOf('.');
            if (separator < 0) {
                return null;
            }
            binary = binary.substring(0, separator) + '$' + binary.substring(separator + 1);
        }
    }

    /** Dollar-slashy and triple-quoted Groovy literals are not Java comments or strings. */
    private static boolean groovyLiteralIsUnscanned(final String text) {
        return text.contains("$/") || text.contains("'''") || text.contains("\"\"\"");
    }

    private static String stripSourceComments(final String text, final boolean groovy) {
        final StringBuilder stripped = new StringBuilder(text.length());
        boolean lineComment = false;
        boolean blockComment = false;
        boolean string = false;
        boolean character = false;
        for (int index = 0; index < text.length(); index++) {
            final char current = text.charAt(index);
            final char next = index + 1 < text.length() ? text.charAt(index + 1) : '\0';
            if (lineComment) {
                if (current == '\n' || current == '\r') {
                    lineComment = false;
                    stripped.append('\n');
                    if (current == '\r' && next == '\n') {
                        index++;
                    }
                }
                continue;
            }
            if (blockComment) {
                if (current == '*' && next == '/') {
                    blockComment = false;
                    stripped.append(' ');
                    index++;
                } else if (current == '\n') {
                    stripped.append(current);
                }
                continue;
            }
            if (string || character) {
                stripped.append(current);
                if (current == '\\' && next != '\0') {
                    stripped.append(next);
                    index++;
                } else if (string && current == '"') {
                    string = false;
                } else if (character && current == '\'') {
                    character = false;
                }
                continue;
            }
            if (current == '/' && next == '/') {
                lineComment = true;
                index++;
                continue;
            }
            if (current == '/' && next == '*') {
                blockComment = true;
                index++;
                continue;
            }
            if (groovy && current == '/') {
                // Without Groovy lexing a slashy literal cannot be distinguished from division.
                return null;
            }
            if (current == '"') {
                string = true;
            } else if (current == '\'') {
                character = true;
            }
            stripped.append(current);
        }
        return blockComment || string || character ? null : stripped.toString();
    }

    /**
     * Reads the sources, and fails when one of them is no longer a regular file inside its source root. A source
     * or a directory above it can become a link at any time, also while an earlier snapshot is being compiled.
     */
    private static Map<Path, byte[]> snapshotSourceContent(
        final List<Path> sources, final List<Path> sourceRoots
    ) throws IOException {
        final Map<Path, byte[]> snapshot = new LinkedHashMap<>();
        for (final Path source : sources) {
            final Path normalized = normalized(source);
            snapshot.put(normalized, readSource(normalized, sourceRoots));
        }
        return Map.copyOf(snapshot);
    }

    static byte[] readGuardedSource(final Path source, final List<Path> sourceRoots) throws IOException {
        if (sourceRoots != null && !sourceRoots.isEmpty()) {
            return readSource(source, sourceRoots);
        }
        final java.nio.file.attribute.BasicFileAttributes attributes = Files.readAttributes(
            source, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw new IOException("Source is not a regular file: " + source);
        }
        try (java.io.InputStream input = Files.newInputStream(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return input.readAllBytes();
        }
    }

    private static byte[] readSource(final Path source, final List<Path> sourceRoots) throws IOException {
        final Path root = owningRoot(source, sourceRoots);
        if (root == null) {
            throw new IOException("Source is outside the configured source roots: " + source);
        }
        return ResourcePathGuard.read(root, source)
            .orElseThrow(() -> new java.nio.file.NoSuchFileException(source.toString()));
    }

    private static List<Path> affectedSources(
        final List<Path> requestedSources,
        final Set<String> affectedNames,
        final Map<Path, Set<String>> sourceOwnership
    ) {
        final Set<Path> affected = requestedSources.stream()
            .map(source -> source.toAbsolutePath().normalize())
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        sourceOwnership.forEach((source, ownedNames) -> {
            if (ownedNames.stream().anyMatch(affectedNames::contains)) {
                affected.add(source.toAbsolutePath().normalize());
            }
        });
        return List.copyOf(affected);
    }

    private record SpeculativeContext(
        long generation,
        ClassLoader loader,
        Map<Path, byte[]> committedSources,
        Map<String, byte[]> committedPublished,
        FinderBaseline finderBaseline
    ) { }

    private record SpeculativeResult(
        IsolatedBaselines.OutputStamp outputStamp,
        Map<String, String> compilerProperties,
        CapturedCompilation captured
    ) { }

    static final class SpeculativeSlot {
        private final List<Path> sources;
        private final ClassLoader loader;
        private final long generation;
        private final java.util.concurrent.atomic.AtomicBoolean started =
            new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.CountDownLatch completed =
            new java.util.concurrent.CountDownLatch(1);
        private volatile SpeculativeResult result;
        private volatile java.util.concurrent.Future<?> future;

        SpeculativeSlot(final List<Path> sources, final ClassLoader loader, final long generation) {
            this.sources = sources;
            this.loader = loader;
            this.generation = generation;
        }

        List<Path> sources() {
            return sources;
        }

        ClassLoader loader() {
            return loader;
        }

        long generation() {
            return generation;
        }

        boolean isCompleted() {
            return completed.getCount() == 0;
        }

        void bindFuture(final java.util.concurrent.Future<?> submitted) {
            this.future = submitted;
        }

        boolean beginExecution() {
            return started.compareAndSet(false, true);
        }

        void finishExecution(final SpeculativeResult value) {
            this.result = value;
            completed.countDown();
        }

        /** Cancels the task only if it has not started yet, releasing awaiters immediately. */
        boolean abortBeforeStart() {
            if (started.compareAndSet(false, true)) {
                final var submitted = future;
                if (submitted != null) {
                    submitted.cancel(false);
                }
                completed.countDown();
                return true;
            }
            return false;
        }

        /** Cancels if unstarted; otherwise waits for the running task's finally block to finish. */
        boolean cancelAndDrain(final long timeout, final TimeUnit unit) {
            if (abortBeforeStart()) {
                return true;
            }
            try {
                return completed.await(timeout, unit);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return completed.getCount() == 0;
            }
        }

        SpeculativeResult awaitResult(final long timeout, final TimeUnit unit) {
            try {
                if (completed.await(timeout, unit)) {
                    return result;
                }
                return null;
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private static java.util.concurrent.ExecutorService createSpeculativeExecutor() {
        final java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 30L, TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(),
            task -> {
                final Thread thread = Thread.ofPlatform()
                    .daemon(true)
                    .inheritInheritableThreadLocals(false)
                    .priority(Thread.NORM_PRIORITY)
                    .name("triumph-speculative-compile")
                    .unstarted(task);
                thread.setContextClassLoader(ReloadEngine.class.getClassLoader());
                return thread;
            });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private SpeculativeSlot detachSpeculativeSlot() {
        synchronized (speculativeLock) {
            speculativeContext = null;
            final SpeculativeSlot slot = speculativeSlot;
            speculativeSlot = null;
            return slot;
        }
    }

    private void publishSpeculativeContext() {
        if (closing || closed || unrecoverable || !worker.isConfigured()
            || committedSourceContent.keySet().stream().noneMatch(ReloadEngine::isGroovySource)) {
            synchronized (speculativeLock) {
                speculativeContext = null;
            }
            return;
        }
        try {
            final ClassLoader loader = config.resolveTargetClassLoader();
            if (!worker.enabledFor(loader, config.outputDirectory())) {
                synchronized (speculativeLock) {
                    speculativeContext = null;
                }
                return;
            }
            final SpeculativeContext next = new SpeculativeContext(
                isolatedBaselines.generation(),
                loader,
                Map.copyOf(committedSourceContent),
                Map.copyOf(committedPublishedBytes),
                finderBaseline);
            synchronized (speculativeLock) {
                speculativeContext = closing || closed || unrecoverable ? null : next;
            }
        } catch (final RuntimeException | Error unavailable) {
            synchronized (speculativeLock) {
                speculativeContext = null;
            }
            rethrowFatal(unavailable);
        }
    }

    private void onSpeculativeHint(final Path rawPath) {
        if (rawPath == null || closing || closed || unrecoverable || afterCompilationRead != null) {
            return;
        }
        final Path path = rawPath.toAbsolutePath().normalize();
        if (!isGroovySource(path) || !sourceExists(path)) {
            return;
        }
        final SpeculativeContext snapshot;
        synchronized (speculativeLock) {
            snapshot = speculativeContext;
        }
        if (snapshot == null || !worker.isConfigured()) {
            return;
        }
        final byte[] committed = snapshot.committedSources().get(path);
        if (committed == null) {
            return;
        }
        final List<Path> targets;
        final FinderBaseline baseline = snapshot.finderBaseline();
        if (baseline != null && baseline.sources().size() > 1
            && baseline.sources().getFirst().equals(path)
            && baseline.loader() == snapshot.loader()
            && baseline.generation() == snapshot.generation()
            && GormFinderRedefinition.mayAddFinder(path, committed)) {
            targets = baseline.sources();
        } else {
            targets = List.of(path);
        }
        synchronized (speculativeLock) {
            if (closing || closed || unrecoverable || speculativeContext != snapshot) {
                return;
            }
            if (speculativeSlot != null && speculativeSlot.generation() == snapshot.generation()
                && speculativeSlot.loader() == snapshot.loader()
                && speculativeSlot.sources().equals(targets)
                && !speculativeSlot.isCompleted()) {
                return;
            }
            if (speculativeSlot != null) {
                abortSlotBeforeStart(speculativeSlot);
            }
            speculativeSlot = submitSpeculative(
                targets, snapshot.loader(), snapshot.generation(), snapshot.committedPublished());
        }
    }

    private void abortSlotBeforeStart(final SpeculativeSlot slot) {
        if (slot.abortBeforeStart()) {
            activeSpeculativeSlots.remove(slot);
        }
    }

    private SpeculativeSlot submitSpeculative(
        final List<Path> targets, final ClassLoader loader, final long generation,
        final Map<String, byte[]> committedPublished
    ) {
        final SpeculativeSlot slot = new SpeculativeSlot(targets, loader, generation);
        activeSpeculativeSlots.add(slot);
        try {
            final var future = speculativeExecutor.submit(() -> {
                if (!slot.beginExecution()) {
                    activeSpeculativeSlots.remove(slot);
                    return;
                }
                SpeculativeResult computed = null;
                try {
                    computed = compileSpeculative(targets, loader, generation, committedPublished);
                } catch (final IOException | RuntimeException ignored) {
                    computed = null;
                } finally {
                    slot.finishExecution(computed);
                    activeSpeculativeSlots.remove(slot);
                }
            });
            slot.bindFuture(future);
            return slot;
        } catch (final java.util.concurrent.RejectedExecutionException rejected) {
            slot.abortBeforeStart();
            activeSpeculativeSlots.remove(slot);
            return null;
        }
    }

    private SpeculativeResult compileSpeculative(
        final List<Path> sources, final ClassLoader loader, final long generation,
        final Map<String, byte[]> committedPublished
    ) throws IOException {
        if (closing || closed || isolatedBaselines.generation() != generation) {
            return null;
        }
        final PublishedClassBytes beforeDisk = PublishedClassBytes.scan(
            config.outputDirectory(), Files::readAllBytes);
        if (closing || isolatedBaselines.generation() != generation
            || !FinderBaseline.sameOutput(beforeDisk, committedPublished)) {
            return null;
        }
        final Map<Path, byte[]> before = snapshotSourceContent(sources, config.sourceRoots());
        final Map<String, String> beforeProps = StagedGroovyWorker.snapshotCompilerProperties();
        final Path stagingDirectory = Files.createTempDirectory("triumph-reload-speculative-");
        try {
            final CompilationResult result = worker.compileRemote(compiler, sources, stagingDirectory,
                config.outputDirectory(), loader, "speculative");
            final IsolatedBaselines.OutputStamp afterStamp = IsolatedBaselines.OutputStamp.of(config.outputDirectory());
            if (afterStamp == null || !beforeDisk.outputStamp().equals(afterStamp)
                || !beforeProps.equals(StagedGroovyWorker.snapshotCompilerProperties())
                || !sameSnapshot(before, snapshotSourceContent(sources, config.sourceRoots()))) {
                return null;
            }
            return new SpeculativeResult(afterStamp, beforeProps, new CapturedCompilation(result, before));
        } finally {
            try (var paths = Files.walk(stagingDirectory)) {
                for (final Path entry : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(entry);
                }
            } catch (final IOException | RuntimeException ignored) {
                // Best-effort cleanup of speculative staging dir.
            }
        }
    }

    private CapturedCompilation consumeOrCompile(
        final List<Path> sourceFiles,
        final ClassLoader targetClassLoader,
        final PublishedClassBytes previousBytes,
        final SpeculativeSlot speculative
    ) throws IOException {
        final IsolatedBaselines.OutputStamp currentStamp = previousBytes.outputStamp();
        if (speculative != null && afterCompilationRead == null && currentStamp != null
            && speculative.generation() == isolatedBaselines.generation()
            && speculative.loader() == targetClassLoader) {
            final List<Path> normalized = sourceFiles.stream()
                .map(path -> path.toAbsolutePath().normalize()).toList();
            if (speculative.sources().equals(normalized)) {
                final SpeculativeResult result = speculative.awaitResult(
                    worker.longestCompilation().toSeconds(), TimeUnit.SECONDS);
                if (result != null && currentStamp.equals(result.outputStamp())
                    && result.compilerProperties().equals(StagedGroovyWorker.snapshotCompilerProperties())
                    && result.captured().result().success()
                    && diskMatches(normalized, result.captured().sourceSnapshot(), config.sourceRoots())) {
                    final PublishedClassBytes postWaitDisk = PublishedClassBytes.scan(
                        config.outputDirectory(), fileOperations::readAllBytes);
                    if (currentStamp.equals(postWaitDisk.outputStamp())
                        && FinderBaseline.sameOutput(postWaitDisk, committedPublishedBytes)
                        && result.compilerProperties().equals(StagedGroovyWorker.snapshotCompilerProperties())
                        && worker.enabledFor(targetClassLoader, config.outputDirectory())) {
                        phases.speculativeHit = true;
                        return result.captured();
                    }
                }
            }
        }
        return compileCaptured(sourceFiles, targetClassLoader);
    }

    private void drainAllSpeculativeBeforeMutation(final SpeculativeSlot slot) throws IOException {
        if (slot != null) {
            drainOneBeforeMutation(slot);
        }
        for (final SpeculativeSlot active : List.copyOf(activeSpeculativeSlots)) {
            drainOneBeforeMutation(active);
        }
    }

    private void drainOneBeforeMutation(final SpeculativeSlot slot) throws IOException {
        if (slot.abortBeforeStart()) {
            activeSpeculativeSlots.remove(slot);
            return;
        }
        if (!slot.cancelAndDrain(worker.longestCompilation().toSeconds(), TimeUnit.SECONDS)) {
            throw new IOException("Speculative compilation did not finish before reload mutation.");
        }
    }

    private void drainSpeculative(final SpeculativeSlot slot) {
        if (slot == null) {
            return;
        }
        if (slot.abortBeforeStart()) {
            activeSpeculativeSlots.remove(slot);
            return;
        }
        slot.cancelAndDrain(worker.longestCompilation().toSeconds(), TimeUnit.SECONDS);
    }

    // For an additive finder we can often predict the whole compilation group from committed
    // ownership. Compile that exact group on both sides of the edit, then reselect with the actual
    // service outputs. No prediction alone authorizes a subset, publication or redefinition.
    private GormFinderRedefinition.Pair tryFinderPair(
        final List<Path> sources, final ClassLoader loader, final SpeculativeSlot incomingSpeculative
    ) {
        final Path service = sources.getFirst().toAbsolutePath().normalize();
        if (!GormFinderRedefinition.mayAddFinder(service, committedSourceContent.get(service))) {
            return null;
        }
        SpeculativeSlot parallelSlot = null;
        boolean ownsParallelSlot = false;
        if (afterCompilationRead == null && finderBaseline != null
            && finderBaseline.sources().size() > 1
            && finderBaseline.sources().getFirst().equals(service)
            && finderBaseline.loader() == loader
            && finderBaseline.generation() == isolatedBaselines.generation()) {
            if (incomingSpeculative != null
                && incomingSpeculative.generation() == isolatedBaselines.generation()
                && incomingSpeculative.loader() == loader
                && incomingSpeculative.sources().equals(finderBaseline.sources())) {
                parallelSlot = incomingSpeculative;
            } else if (worker.enabledFor(loader, config.outputDirectory())) {
                parallelSlot = submitSpeculative(finderBaseline.sources(), loader,
                    isolatedBaselines.generation(), Map.copyOf(committedPublishedBytes));
                ownsParallelSlot = parallelSlot != null;
            }
        }
        try {
            final long start = System.nanoTime();
            final List<Path> universe = discoverCompilableSources();
            final Map<String, byte[]> published = publishedBytesFor(
                sources, committedSourceOwnership, committedPublishedBytes);
            final PublishedReferenceIndex index = readyReferenceIndex();
            final var capturedCert = new java.util.concurrent.atomic.AtomicReference<GormTransformCertificate.Certificate>();
            final var capturedImports = new java.util.concurrent.atomic.AtomicReference<Function<Set<String>, Set<Path>>>();
            final var predicted = GormCompileScope.select(
                new GormCompileScope.Inputs(
                    universe, sources, committedSourceContent, committedSourceOwnership, Map.of(),
                    published, published, index, loader, null, config.sourceRoots()),
                loaderArg -> {
                    final var cert = GormTransformCertificate.capture(loaderArg);
                    capturedCert.set(cert);
                    return cert;
                },
                gormSourceCache,
                snap -> {
                    final var resolved = indexStaticImportsCached(snap, index);
                    capturedImports.set(resolved);
                    return resolved;
                });
            if (!predicted.certified() || !predicted.statelessService()
                || predicted.editKind() != GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD
                || predicted.sources().size() >= universe.size()) {
                return null;
            }
            final long controlStart = System.nanoTime();
            final boolean warm;
            PublishedClassBytes pairDisk = null;
            if (finderBaseline != null) {
                pairDisk = PublishedClassBytes.scan(config.outputDirectory(), fileOperations::readAllBytes);
                warm = finderBaseline.matches(predicted, committedSourceContent, loader,
                    isolatedBaselines.generation(), pairDisk.outputStamp())
                    && FinderBaseline.sameOutput(pairDisk, committedPublishedBytes);
            } else {
                warm = false;
            }
            final Map<String, byte[]> control = warm ? finderBaseline.bytes() : finderCallerControl(predicted, loader);
            if (control.isEmpty()) {
                return null;
            }
            final long controlNanos = System.nanoTime() - controlStart;
            CapturedCompilation edited = null;
            if (parallelSlot != null && warm && pairDisk != null
                && parallelSlot.sources().equals(predicted.sources())) {
                final SpeculativeResult spec = parallelSlot.awaitResult(
                    worker.longestCompilation().toSeconds(), TimeUnit.SECONDS);
                if (spec != null && pairDisk.outputStamp().equals(spec.outputStamp())
                    && spec.compilerProperties().equals(StagedGroovyWorker.snapshotCompilerProperties())
                    && spec.captured().result().success()
                    && sameSnapshot(snapshotFor(predicted.sources(), predicted.snapshot()),
                        spec.captured().sourceSnapshot())
                    && diskMatches(predicted.sources(), spec.captured().sourceSnapshot(),
                        config.sourceRoots())) {
                    final PublishedClassBytes postWaitDisk = PublishedClassBytes.scan(
                        config.outputDirectory(), fileOperations::readAllBytes);
                    if (pairDisk.outputStamp().equals(postWaitDisk.outputStamp())
                        && FinderBaseline.sameOutput(postWaitDisk, committedPublishedBytes)
                        && spec.compilerProperties().equals(StagedGroovyWorker.snapshotCompilerProperties())
                        && worker.enabledFor(loader, config.outputDirectory())) {
                        edited = spec.captured();
                        phases.speculativeHit = true;
                    }
                }
            }
            if (edited == null) {
                edited = compileCaptured(predicted.sources(), loader);
            }
            final var pair = GormFinderRedefinition.pair(predicted, control,
                edited, loader, capturedCert.get(), index, capturedImports.get());
            if (pair != null) {
                phases.gormSelectNanos = controlStart - start;
                phases.snapshotSource = "paired-finder";
                phases.warmControl = warm;
                phases.snapshotNanos = controlNanos;
            }
            return pair;
        } catch (final IOException | RuntimeException unavailable) {
            return null;
        } finally {
            if (ownsParallelSlot) {
                drainSpeculative(parallelSlot);
            }
        }
    }

    // Gradle and the isolated compiler can emit different Groovy scaffolding even on
    // untouched callers. Compare the entire selected group with the exact same group
    // compiled against the committed service. A changed binding must remain visible.
    private Map<String, byte[]> finderCallerControl(
        final GormCompileScope.Selection scope, final ClassLoader loader
    ) {
        if (scope.sources().size() < 2 || !scope.sources().stream().allMatch(ReloadEngine::isGroovySource)
            || !committedSourceContent.keySet().containsAll(scope.sources())) {
            return Map.of();
        }
        try {
            final Map<String, byte[]> prior = compileGroovySnapshots(
                scope.sources(), loader, committedContent(scope.sources()));
            final Set<String> expected = scope.sources().stream()
                .flatMap(path -> committedSourceOwnership.getOrDefault(path, Set.of()).stream())
                .collect(java.util.stream.Collectors.toSet());
            return prior != null && expected.equals(prior.keySet()) ? prior : Map.of();
        } catch (final IOException | RuntimeException unavailable) {
            return Map.of();
        }
    }

    private CompilerNormalization normalizeUnchangedSourceOutputs(
        final Map<String, byte[]> compiledBytes,
        final Map<Path, Set<String>> sourceOwnership,
        final Map<String, byte[]> previousBytes,
        final Set<Path> changedSources, final Map<String, byte[]> callerControl
    ) {
        final Set<String> changedOutputs = sourceOwnership.entrySet().stream()
            .filter(entry -> changedSources.contains(entry.getKey().toAbsolutePath().normalize()))
            .flatMap(entry -> entry.getValue().stream())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        final Map<String, byte[]> normalized = new LinkedHashMap<>(compiledBytes);
        final boolean[] complete = {compilerBaselineAvailable};
        sourceOwnership.values().stream().flatMap(Set::stream)
            .filter(name -> !changedOutputs.contains(name))
            .forEach(name -> {
                final byte[] compilerBaseline = committedCompilerBytes.get(name);
                if (compilerBaseline == null || !trustedCompilerBaselineOutputs.contains(name)) {
                    complete[0] = false;
                    return;
                }
                if (!sameCompilerSemantics(callerControl.getOrDefault(name, compilerBaseline), compiledBytes.get(name))) {
                    return;
                }
                final byte[] previous = previousBytes.get(name);
                if (previous != null && Arrays.equals(committedPublishedBytes.get(name), previous)) {
                    normalized.put(name, previous);
                }
            });
        return new CompilerNormalization(Map.copyOf(normalized), complete[0]);
    }

    private boolean isTrustedStartupBaseline(
        final Path source,
        final Set<String> ownedNames,
        final Map<String, byte[]> compilerBaseline,
        final boolean publishedProvenanceMatches
    ) {
        try {
            final boolean groovySource = source.toString().toLowerCase(Locale.ROOT).endsWith(".groovy");
            for (final String name : ownedNames) {
                final byte[] baseline = compilerBaseline.get(name);
                final Path publishedFile = classFile(name);
                if (baseline == null || !Files.isRegularFile(publishedFile)) {
                    return false;
                }
                if (!groovySource && !sameCompilerSemantics(baseline, Files.readAllBytes(publishedFile))) {
                    return false;
                }
                if (groovySource && !publishedProvenanceMatches) {
                    return false;
                }
            }
            return true;
        } catch (final IOException | RuntimeException failure) {
            return false;
        }
    }

    private static boolean sameCompilerSemantics(final byte[] left, final byte[] right) {
        if (right == null) {
            return false;
        }
        final byte[] canonicalLeft = canonicalClassBytes(left);
        final byte[] canonicalRight = canonicalClassBytes(right);
        if (Arrays.equals(canonicalLeft, canonicalRight)) {
            return true;
        }
        if (!isJava25CompilerAgainstJava21Publication(canonicalLeft, canonicalRight)) {
            return false;
        }
        canonicalLeft[6] = canonicalRight[6];
        canonicalLeft[7] = canonicalRight[7];
        return Arrays.equals(canonicalLeft, canonicalRight);
    }

    private static boolean isJava25CompilerAgainstJava21Publication(final byte[] compiler, final byte[] published) {
        return classMinorVersion(compiler) == 0
            && classMinorVersion(published) == 0
            && classMajorVersion(compiler) == Opcodes.V25
            && classMajorVersion(published) == Opcodes.V21;
    }

    private static int classMinorVersion(final byte[] bytes) {
        return (Byte.toUnsignedInt(bytes[4]) << 8) | Byte.toUnsignedInt(bytes[5]);
    }

    private static int classMajorVersion(final byte[] bytes) {
        return (Byte.toUnsignedInt(bytes[6]) << 8) | Byte.toUnsignedInt(bytes[7]);
    }

    private static byte[] canonicalClassBytes(final byte[] bytes) {
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(bytes).accept(writer, ClassReader.SKIP_DEBUG);
        return writer.toByteArray();
    }

    private void commitCompilerBaseline(
        final List<Path> sources,
        final Map<Path, Set<String>> sourceOwnership,
        final Map<String, byte[]> compilerBytes,
        final boolean isolatedCompilation
    ) {
        final Set<String> replacedOutputs = new LinkedHashSet<>();
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            replacedOutputs.addAll(committedSourceOwnership.getOrDefault(normalized, Set.of()));
            replacedOutputs.addAll(sourceOwnership.getOrDefault(normalized, Set.of()));
            if (retiredClasses.containsKey(normalized)) {
                replacedOutputs.addAll(retiredClasses.get(normalized).names());
            }
        }
        replacedOutputs.forEach(committedCompilerBytes::remove);
        trustedCompilerBaselineOutputs.removeAll(replacedOutputs);
        engineCompiledBaselineOutputs.removeAll(replacedOutputs);
        for (final String name : replacedOutputs) {
            final byte[] bytes = compilerBytes.get(name);
            if (bytes != null) {
                committedCompilerBytes.put(name, bytes);
                trustedCompilerBaselineOutputs.add(name);
                if (isolatedCompilation) {
                    engineCompiledBaselineOutputs.add(name);
                }
            }
        }
        compilerBaselineAvailable = true;
    }

    private List<Path> includePendingUnpublished(final List<Path> requested) throws IOException {
        if (unpublishedFailedSources.isEmpty() && !pendingFailedBatch) {
            return requested;
        }
        return withUnpublishedFailures(requested, discoverCompilableSources(true));
    }

    private void rememberUnpublishedFailures(final List<Path> failedBatch) {
        if (!baselineDiscoveryAvailable) {
            pendingFailedBatch = true;
        }
        final Set<Path> tracked = new LinkedHashSet<>();
        if (baselineDiscoveryAvailable) {
            for (final Path source : baselineSources) {
                tracked.add(source.toAbsolutePath().normalize());
            }
        }
        for (final Path source : committedSourceContent.keySet()) {
            tracked.add(source.toAbsolutePath().normalize());
        }
        for (final Path source : failedBatch) {
            if (source != null && isCompilableSource(source)) {
                tracked.add(source.toAbsolutePath().normalize());
            }
        }
        for (final Path source : tracked) {
            unpublishedFailedSources.remove(source);
            pendingDeletedSources.remove(source);
            if (diskDiffersFromCommitted(source)) {
                (sourceExists(source) ? unpublishedFailedSources : pendingDeletedSources).add(source);
            }
        }
    }

    /**
     * Adds every deleted source whose classes an earlier failed batch left behind.
     *
     * <p>Nothing reports the deletion again, so the next source change must complete it.</p>
     */
    private List<Path> withPendingDeletions(final List<Path> requested) {
        if (requested.isEmpty()) {
            return requested;
        }
        // A pending source can come back, and a source with a failed edit can be deleted afterward.
        for (final Path source : Stream.concat(
            pendingDeletedSources.stream(), unpublishedFailedSources.stream()).toList()) {
            final Set<Path> expected = sourceExists(source) ? unpublishedFailedSources : pendingDeletedSources;
            if (!expected.contains(source)) {
                unpublishedFailedSources.remove(source);
                pendingDeletedSources.remove(source);
                if (diskDiffersFromCommitted(source)) {
                    expected.add(source);
                }
            }
        }
        final Set<Path> known = requested.stream().map(source -> source.toAbsolutePath().normalize())
            .collect(java.util.stream.Collectors.toSet());
        return Stream.concat(requested.stream(),
            pendingDeletedSources.stream().filter(source -> !known.contains(source))).toList();
    }

    private boolean diskDiffersFromCommitted(final Path source) {
        final Path normalized = source.toAbsolutePath().normalize();
        final byte[] committed = committedSourceContent.get(normalized);
        if (!sourceExists(normalized)) {
            return committed != null;
        }
        if (committed == null) {
            return true;
        }
        try {
            return !Arrays.equals(committed, readSource(normalized, config.sourceRoots()));
        } catch (final IOException failure) {
            pendingFailedBatch = true;
            return true;
        }
    }

    private List<Path> withUnpublishedFailures(final List<Path> selected, final List<Path> allSources) {
        if (pendingFailedBatch) {
            phases.scopeReason = "pending-failed-batch";
            return allSources;
        }
        if (unpublishedFailedSources.isEmpty()) {
            return selected;
        }
        final Set<Path> already = new LinkedHashSet<>();
        for (final Path source : selected) {
            already.add(source.toAbsolutePath().normalize());
        }
        final Map<Path, Path> available = new LinkedHashMap<>();
        for (final Path source : allSources) {
            available.put(source.toAbsolutePath().normalize(), source);
        }
        final List<Path> expanded = new ArrayList<>(selected);
        for (final Path failed : List.copyOf(unpublishedFailedSources)) {
            final Path normalized = failed.toAbsolutePath().normalize();
            if (!diskDiffersFromCommitted(normalized)) {
                unpublishedFailedSources.remove(normalized);
                continue;
            }
            final Path source = available.get(normalized);
            if (source == null) {
                phases.scopeReason = "pending-failed-unresolved";
                return allSources;
            }
            if (already.add(normalized)) {
                expanded.add(source);
            }
        }
        return List.copyOf(expanded);
    }

    private void commitRecoveredFailures(final Map<Path, byte[]> snapshot) {
        final List<Path> recovered = new ArrayList<>();
        for (final Path source : unpublishedFailedSources) {
            final Path normalized = source.toAbsolutePath().normalize();
            if (snapshot.containsKey(normalized)) {
                recovered.add(normalized);
            }
        }
        if (!recovered.isEmpty()) {
            commitSourceContent(recovered, snapshot);
            unpublishedFailedSources.removeAll(recovered);
        }
        if (unpublishedFailedSources.isEmpty()) {
            pendingFailedBatch = false;
        }
    }

    private void commitSourceContent(final List<Path> sources, final Map<Path, byte[]> sourceContentSnapshot) {
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            final byte[] content = sourceContentSnapshot.get(normalized);
            if (content != null) {
                committedSourceContent.put(normalized, content);
            } else {
                committedSourceContent.remove(normalized);
            }
        }
    }

    private String topLevelBinaryName(final Path source) {
        final Path absoluteSource = source.toAbsolutePath().normalize();
        for (final Path root : config.sourceRoots()) {
            final Path absoluteRoot = root.toAbsolutePath().normalize();
            if (absoluteSource.startsWith(absoluteRoot)) {
                final String relative = absoluteRoot.relativize(absoluteSource).toString();
                final int extensionLength = sourceExtensionLength(relative);
                if (extensionLength > 0) {
                    return relative.substring(0, relative.length() - extensionLength)
                        .replace('/', '.').replace('\\', '.');
                }
            }
        }
        return null;
    }

    private static int sourceExtensionLength(final String path) {
        final String lowerCase = path.toLowerCase(Locale.ROOT);
        if (lowerCase.endsWith(".java")) {
            return ".java".length();
        }
        return lowerCase.endsWith(".groovy") ? ".groovy".length() : 0;
    }

    private Map<String, byte[]> normalizeGroovyLiveDeclarations(
        final Map<String, byte[]> compiledBytes,
        final LoadedClassLookup.Snapshot loadedClasses,
        final Map<String, byte[]> provenCompilerPrevious
    ) {
        final Map<String, byte[]> retained = new LinkedHashMap<>(compiledBytes);
        loadedClasses.prefetch(compiledBytes.keySet());
        com.triumphinteractive.reload.agent.DefinedClassBytes.prepare(compiledBytes.keySet().stream()
            .map(loadedClasses::find).flatMap(Optional::stream).toList());
        compiledBytes.forEach((name, current) -> loadedClasses.find(name).ifPresent(type -> {
            final byte[] live = liveClassBytes.rollbackBytes(type);
            if (live == null) {
                return;
            }
            final GroovyDeclarations candidate = groovyDeclarations(current);
            if (!candidate.groovy()) {
                return;
            }
            final GroovyDeclarations previous = groovyDeclarations(live);
            final var missing = previous.cacheFields().stream()
                .filter(field -> !candidate.fields().contains(field))
                .toList();
            final String liveSignature = previous.signature();
            final String currentSignature = candidate.signature();
            final byte[] compilerPrevious = provenCompilerPrevious.get(name);
            final boolean reorderSignature = liveSignature != null && currentSignature != null
                && compilerPrevious != null && currentSignature.equals(classSignature(compilerPrevious))
                && !liveSignature.equals(currentSignature)
                && signatureKey(liveSignature).equals(signatureKey(currentSignature));
            if (!missing.isEmpty() || reorderSignature) {
                final ClassWriter writer = new ClassWriter(0);
                new ClassReader(current).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public void visit(final int version, final int access, final String internalName,
                        final String signature, final String superName, final String[] interfaces) {
                        super.visit(version, access, internalName, reorderSignature ? liveSignature : signature,
                            superName, interfaces);
                    }
                }, 0);
                missing.forEach(field -> writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                    field, "Lorg/codehaus/groovy/reflection/ClassInfo;",
                    null, null).visitEnd());
                retained.put(name, writer.toByteArray());
            }
        }));
        return retained;
    }

    private record GroovyDeclarations(String signature, boolean groovy, Set<String> fields, List<String> cacheFields) { }

    private static byte[] withoutGroovyCacheFields(final byte[] bytes) {
        final GroovyDeclarations declarations = groovyDeclarations(bytes);
        if (!declarations.groovy() || declarations.cacheFields().isEmpty()) {
            return bytes;
        }
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(final int access, final String name,
                final String descriptor, final String signature, final Object value) {
                return declarations.cacheFields().contains(name) ? null
                    : super.visitField(access, name, descriptor, signature, value);
            }
        }, 0);
        return writer.toByteArray();
    }

    private static GroovyDeclarations groovyDeclarations(final byte[] bytes) {
        final String[] signature = {null};
        final boolean[] groovy = {false};
        final Set<String> fields = new java.util.HashSet<>();
        final List<String> cacheFields = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(final int version, final int access, final String name, final String genericSignature,
                final String superName, final String[] interfaces) {
                signature[0] = genericSignature;
            }

            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(final int access, final String name,
                final String descriptor, final String genericSignature, final String[] exceptions) {
                groovy[0] |= name.equals("$getStaticMetaClass");
                return null;
            }

            @Override
            public org.objectweb.asm.FieldVisitor visitField(final int access, final String name,
                final String descriptor, final String genericSignature, final Object value) {
                fields.add(name);
                if (!name.matches("\\$staticClassInfo\\$*")
                    || !descriptor.equals("Lorg/codehaus/groovy/reflection/ClassInfo;")
                    || access != (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC)
                    || genericSignature != null || value != null) {
                    return null;
                }
                return new org.objectweb.asm.FieldVisitor(Opcodes.ASM9) {
                    private boolean annotated;

                    @Override
                    public org.objectweb.asm.AnnotationVisitor visitAnnotation(final String annotation, final boolean visible) {
                        annotated = true;
                        return null;
                    }

                    @Override
                    public org.objectweb.asm.AnnotationVisitor visitTypeAnnotation(final int reference,
                        final org.objectweb.asm.TypePath path, final String annotation, final boolean visible) {
                        annotated = true;
                        return null;
                    }

                    @Override
                    public void visitEnd() {
                        if (!annotated) {
                            cacheFields.add(name);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return new GroovyDeclarations(signature[0], groovy[0], fields, cacheFields);
    }

    private static String classSignature(final byte[] bytes) {
        final String[] signature = {null};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(final int version, final int access, final String name, final String genericSignature,
                final String superName, final String[] interfaces) {
                signature[0] = genericSignature;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return signature[0];
    }

    private static String signatureKey(final String signature) {
        final List<SignatureWriter> interfaces = new ArrayList<>();
        final SignatureWriter prefix = new SignatureWriter() {
            @Override
            public SignatureVisitor visitInterface() {
                final SignatureWriter interfaceSignature = new SignatureWriter();
                interfaces.add(interfaceSignature);
                return interfaceSignature;
            }
        };
        new SignatureReader(signature).accept(prefix);
        return prefix + interfaces.stream().map(SignatureWriter::toString).sorted().toList().toString();
    }

    private Map<String, byte[]> livePreviousBytes(
        final Set<String> affectedNames,
        final Map<String, byte[]> publishedBytes,
        final Map<String, byte[]> diskBytes,
        final Map<String, byte[]> currentBytes,
        final LoadedClassLookup.Snapshot loadedClasses,
        final Set<String> missingLiveEvidence
    ) {
        final Map<String, byte[]> previous = new LinkedHashMap<>();
        for (final String name : affectedNames) {
            byte[] bytes = publishedBytes.get(name);
            if (currentBytes.containsKey(name)) {
                final Optional<Class<?>> type = loadedClasses.find(name);
                if (type.isPresent()) {
                    final byte[] live = liveClassBytes.rollbackBytes(type.orElseThrow());
                    if (live == null) {
                        missingLiveEvidence.add(name);
                    } else {
                        bytes = live;
                    }
                } else {
                    bytes = unloadedPreviousBytes(name, bytes, diskBytes, missingLiveEvidence);
                }
            } else {
                bytes = unloadedPreviousBytes(name, bytes, diskBytes, missingLiveEvidence);
            }
            if (bytes != null) {
                previous.put(name, bytes);
            }
        }
        return previous;
    }

    private byte[] unloadedPreviousBytes(
        final String name,
        final byte[] fallback,
        final Map<String, byte[]> diskBytes,
        final Set<String> missingLiveEvidence
    ) {
        final byte[] committed = committedCompilerBytes.get(name);
        final byte[] published = committedPublishedBytes.get(name);
        if (committed != null || published != null || diskBytes.containsKey(name)
            || committedSourceOwnership.values().stream().anyMatch(names -> names.contains(name))
            || retiredClasses.values().stream().anyMatch(retired -> retired.names().contains(name))) {
            if (committed == null || published == null || !Arrays.equals(published, diskBytes.get(name))) {
                missingLiveEvidence.add(name);
            }
            return committed != null ? committed : published != null ? published : fallback;
        }
        return fallback;
    }

    private List<FileChange> buildChanges(
        final Set<String> affectedNames,
        final Map<String, byte[]> previousBytes,
        final Map<String, byte[]> currentBytes
    ) {
        final List<FileChange> changes = new ArrayList<>();
        for (final String name : affectedNames) {
            final byte[] previous = previousBytes.get(name);
            final byte[] current = currentBytes.get(name);
            final ChangeKind kind;
            if (previous == null) {
                kind = ChangeKind.CREATED;
            } else if (current == null) {
                kind = ChangeKind.DELETED;
            } else {
                kind = ChangeKind.MODIFIED;
            }
            changes.add(new FileChange(classFile(name), kind, previous, current));
        }
        return changes;
    }

    private Path classFile(final String binaryName) {
        return config.outputDirectory().resolve(binaryName.replace('.', '/') + ".class");
    }

    private final class ClassPublication {
        private final Map<String, byte[]> currentBytes;
        private final Set<String> affectedNames;
        private final Set<String> retained;
        private final List<ClassMutation> mutations = new ArrayList<>();
        private boolean published;
        private boolean completed;

        private ClassPublication(
            final Map<String, byte[]> currentBytes,
            final Set<String> affectedNames,
            final Set<String> retained
        ) {
            this.currentBytes = currentBytes;
            this.affectedNames = affectedNames;
            this.retained = retained;
        }

        private void publish() throws IOException {
            prepare();
            try {
                for (final ClassMutation mutation : mutations) {
                    if (mutation.backup() != null) {
                        moveUnlocked(mutation.target(), mutation.backup(), false);
                        mutation.backedUp = true;
                    }
                    if (mutation.replacement() != null) {
                        moveUnlocked(mutation.replacement(), mutation.target(), true);
                        mutation.installed = true;
                    }
                }
                published = true;
            } catch (final IOException | RuntimeException | Error failure) {
                try {
                    rollbackMutations();
                } catch (final IOException | RuntimeException | Error rollbackFailure) {
                    if (isFatalError(failure) || isFatalError(rollbackFailure)) {
                        terminalize();
                        throw (Error) FatalErrors.combine(failure, rollbackFailure);
                    }
                    suppress(rollbackFailure, failure);
                    markUnrecoverable(
                        "Class-output rollback failed; live output may be inconsistent and the reload engine "
                            + "is unrecoverable.",
                        rollbackFailure);
                }
                throw failure;
            }
        }

        private void prepare() throws IOException {
            try {
                for (final String name : affectedNames) {
                    final Path target = classFile(name);
                    if (retained.contains(name)) {
                        // Recheck the actual file, bypassing the transaction's lazy read cache.
                        // The JVM plan, ownership and rollback evidence still cover this name.
                        if (!Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            || !Arrays.equals(currentBytes.get(name), fileOperations.readAllBytes(target))) {
                            throw new IOException("Retained class changed before publication: " + name);
                        }
                        continue;
                    }
                    final Path parent = Objects.requireNonNull(target.getParent(), "class file parent");
                    fileOperations.createDirectories(parent);
                    final byte[] bytes = currentBytes.get(name);
                    final Path replacement;
                    if (bytes == null) {
                        replacement = null;
                    } else {
                        replacement = fileOperations.createTempFile(
                            parent, ".triumph-reload-prepared-", ".artifact");
                        try {
                            fileOperations.write(replacement, bytes);
                        } catch (final IOException | RuntimeException failure) {
                            deleteAbandoned(replacement, failure);
                            throw failure;
                        }
                    }
                    final Path backup;
                    if (fileOperations.exists(target)) {
                        Path placeholder = null;
                        try {
                            placeholder = fileOperations.createTempFile(
                                parent, ".triumph-reload-backup-", ".artifact");
                            deleteUnlocked(placeholder);
                        } catch (final IOException | RuntimeException failure) {
                            deleteAbandoned(placeholder, failure);
                            deleteAbandoned(replacement, failure);
                            throw failure;
                        }
                        backup = placeholder;
                    } else {
                        backup = null;
                    }
                    mutations.add(new ClassMutation(target, replacement, backup));
                }
            } catch (final IOException | RuntimeException | Error failure) {
                try {
                    cleanupArtifacts();
                } catch (final IOException | RuntimeException | Error cleanupFailure) {
                    if (!isFatalError(failure)) {
                        suppress(cleanupFailure, failure);
                        throw cleanupFailure;
                    }
                    suppress(failure, cleanupFailure);
                }
                throw failure;
            }
        }

        /** Removes a file of a mutation that was never recorded. The failure that caused it stays primary. */
        private void deleteAbandoned(final Path artifact, final Exception failure) {
            if (artifact == null) {
                return;
            }
            try {
                deleteUnlocked(artifact);
            } catch (final IOException | RuntimeException cleanupFailure) {
                suppress(failure, cleanupFailure);
            }
        }

        private boolean published() {
            return published;
        }

        private boolean completed() {
            return completed;
        }

        private void commit() {
            // Every class is in place, so nothing after this point may roll the output back.
            completed = true;
            try {
                cleanupArtifacts();
            } catch (final IOException | RuntimeException | Error cleanupFailure) {
                if (isFatalError(cleanupFailure)) {
                    terminalize();
                    throw (Error) cleanupFailure;
                }
                // The leftover is not named like a class, so no loader and no later scan can pick it up.
                LOGGER.log(System.Logger.Level.WARNING,
                    "Unable to remove a class-publication backup; live class output remains committed.",
                    cleanupFailure);
            }
        }

        private void rollback() throws IOException {
            if (!completed) {
                try {
                    rollbackMutations();
                    // An unchecked failure here, such as a SecurityException from a file move, must never
                    // escape as an ordinary recoverable failure: that would mask the original error and
                    // leave new or mixed bytes installed while the reload reports applied=false.
                } catch (final IOException | RuntimeException | Error rollbackFailure) {
                    markUnrecoverable(
                        "Class-output rollback failed; live output may be inconsistent and the reload engine "
                            + "is unrecoverable.",
                        rollbackFailure);
                }
                completed = true;
            }
        }

        /** Tries every file, even after one fails. */
        private void rollbackMutations() throws IOException {
            Throwable failure = null;
            for (int index = mutations.size() - 1; index >= 0; index--) {
                final ClassMutation mutation = mutations.get(index);
                try {
                    if (mutation.backedUp) {
                        moveUnlocked(mutation.backup(), mutation.target(), true);
                        mutation.backedUp = false;
                    } else if (mutation.installed) {
                        deleteUnlocked(mutation.target());
                    }
                } catch (final IOException | RuntimeException | Error exception) {
                    failure = FatalErrors.combine(failure, exception);
                }
            }
            published = false;
            if (failure != null) {
                throwPrimary(failure);
            }
            cleanupArtifactsQuietly();
        }

        /** Tries every file, even after one fails. */
        private void cleanupArtifacts() throws IOException {
            Throwable failure = null;
            for (final ClassMutation mutation : mutations) {
                for (final Path artifact : new Path[] {mutation.replacement(), mutation.backup()}) {
                    if (artifact == null) {
                        continue;
                    }
                    try {
                        deleteUnlocked(artifact);
                    } catch (final IOException | RuntimeException | Error exception) {
                        failure = FatalErrors.combine(failure, exception);
                    }
                }
            }
            if (failure != null) {
                throwPrimary(failure);
            }
        }

        private void moveUnlocked(final Path source, final Path target, final boolean replace) throws IOException {
            FileLockRetry.run(target, () -> fileOperations.move(source, target, replace));
        }

        private void deleteUnlocked(final Path path) throws IOException {
            FileLockRetry.run(path, () -> fileOperations.deleteIfExists(path));
        }

        private void cleanupArtifactsQuietly() {
            try {
                cleanupArtifacts();
            } catch (final IOException exception) {
                LOGGER.log(System.Logger.Level.WARNING,
                    "Unable to remove a class-publication backup; live class output remains committed.", exception);
            }
        }

    }

    /** Stops the engine. A fatal JVM error stays the primary failure instead of becoming a cause. */
    private void markUnrecoverable(final String message, final Throwable failure) {
        terminalize();
        rethrowFatal(failure);
        throw new UnrecoverableOutputException(message, failure);
    }

    private void terminalize() {
        unrecoverable = true;
        sourceWatcher.requestStop();
    }

    private static UnrecoverableOutputException unrecoverableState() {
        return new UnrecoverableOutputException(
            "Reload engine is unrecoverable because live output may be inconsistent.");
    }

    private static final class ClassMutation {
        private final Path target;
        private final Path replacement;
        private final Path backup;
        private boolean backedUp;
        private boolean installed;

        private ClassMutation(final Path target, final Path replacement, final Path backup) {
            this.target = target;
            this.replacement = replacement;
            this.backup = backup;
        }

        private Path target() {
            return target;
        }

        private Path replacement() {
            return replacement;
        }

        private Path backup() {
            return backup;
        }
    }

    private record OwnershipResolution(Set<String> affectedNames, boolean ambiguous) {
        private OwnershipResolution {
            affectedNames = Set.copyOf(affectedNames);
        }

        private OwnershipResolution orAmbiguous(final boolean other) {
            return new OwnershipResolution(affectedNames, ambiguous || other);
        }
    }

    private record CompilerNormalization(Map<String, byte[]> classBytes, boolean complete) {
    }

    private record RedefinitionPlan(
        Map<Class<?>, byte[]> forwardReplacements,
        Map<Class<?>, byte[]> previousReplacements,
        Map<Class<?>, Long> invalidationEpochs
    ) {
        private RedefinitionPlan {
            forwardReplacements = copyReplacements(forwardReplacements);
            previousReplacements = copyReplacements(previousReplacements);
            invalidationEpochs = Map.copyOf(invalidationEpochs);
        }

        @Override
        public Map<Class<?>, byte[]> forwardReplacements() {
            return copyReplacements(forwardReplacements);
        }

        @Override
        public Map<Class<?>, byte[]> previousReplacements() {
            return copyReplacements(previousReplacements);
        }

        private static Map<Class<?>, byte[]> copyReplacements(final Map<Class<?>, byte[]> replacements) {
            final Map<Class<?>, byte[]> copied = new LinkedHashMap<>();
            replacements.forEach((type, bytes) -> copied.put(
                Objects.requireNonNull(type, "replacement type"),
                Objects.requireNonNull(bytes, "replacement bytes").clone()));
            return Map.copyOf(copied);
        }
    }

    private record RedefinitionPreparation(
        RedefinitionPlan plan,
        Set<String> unloadedNames,
        ReloadOutcome failure
    ) {
        private RedefinitionPreparation {
            unloadedNames = Set.copyOf(unloadedNames);
        }

        private static RedefinitionPreparation success(
            final RedefinitionPlan plan,
            final Set<String> unloadedNames
        ) {
            return new RedefinitionPreparation(
                Objects.requireNonNull(plan, "plan"), unloadedNames, null);
        }

        private static RedefinitionPreparation failure(final ReloadOutcome failure) {
            return new RedefinitionPreparation(null, Set.of(), Objects.requireNonNull(failure, "failure"));
        }
    }

    private enum NoResourcePublication implements TransactionalResourcePublisher.Publication {
        INSTANCE;

        @Override
        public void publish() { }

        @Override
        public void commit() { }

        @Override
        public void rollback() { }
    }

    interface FileOperations {
        Path createTempDirectory(String prefix) throws IOException;

        Path createTempFile(Path directory, String prefix, String suffix) throws IOException;

        void createDirectories(Path directory) throws IOException;

        void write(Path path, byte[] bytes) throws IOException;

        boolean exists(Path path);

        void move(Path source, Path target, boolean replace) throws IOException;

        boolean deleteIfExists(Path path) throws IOException;

        void deleteRecursively(Path directory) throws IOException;

        default byte[] readAllBytes(final Path path) throws IOException {
            return Files.readAllBytes(path);
        }
    }

    static FileOperations defaultFileOperations() {
        return new NioFileOperations();
    }

    static final class UnrecoverableOutputException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private UnrecoverableOutputException(final String message) {
            super(message);
        }

        private UnrecoverableOutputException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    private static final class NioFileOperations implements FileOperations {
        @Override
        public Path createTempDirectory(final String prefix) throws IOException {
            return Files.createTempDirectory(prefix);
        }

        @Override
        public Path createTempFile(
            final Path directory,
            final String prefix,
            final String suffix
        ) throws IOException {
            return Files.createTempFile(directory, prefix, suffix);
        }

        @Override
        public void createDirectories(final Path directory) throws IOException {
            Files.createDirectories(directory);
        }

        @Override
        public void write(final Path path, final byte[] bytes) throws IOException {
            Files.write(path, bytes);
        }

        @Override
        public boolean exists(final Path path) {
            return Files.exists(path);
        }

        @Override
        public void move(final Path source, final Path target, final boolean replace) throws IOException {
            try {
                if (replace) {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                }
            } catch (final AtomicMoveNotSupportedException exception) {
                if (replace) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.move(source, target);
                }
            }
        }

        @Override
        public boolean deleteIfExists(final Path path) throws IOException {
            return Files.deleteIfExists(path);
        }

        @Override
        public void deleteRecursively(final Path directory) throws IOException {
            if (!Files.exists(directory)) {
                return;
            }
            try (Stream<Path> paths = Files.walk(directory)) {
                final List<Path> entries = paths.sorted(java.util.Comparator.reverseOrder()).toList();
                for (final Path entry : entries) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    private static ReloadOutcome outcome(
        final ReloadTier tier,
        final boolean applied,
        final String detail,
        final long startedAt
    ) {
        return new ReloadOutcome(tier, applied, detail, Duration.ofNanos(System.nanoTime() - startedAt));
    }

    private void notifyCompleted(final ReloadOutcome outcome) {
        notifySafely(() -> listener.onReloadCompleted(
            outcome.tier(), outcome.applied(), outcome.detail(), outcome.duration()));
        emitDecision(outcome.tier(), outcome.applied(), outcome.detail(), outcome.duration());
    }

    private void notifyResult(final ReloadTier selectedTier, final ReloadOutcome outcome) {
        if (outcome.applied() && outcome.tier() == ReloadTier.CONTEXT_REBUILD) {
            // Keep the persistent Groovy worker alive when the replacement classloader is a
            // proven Triumph loader over the launch classpath; retire it only if the application
            // switched to an incompatible or custom loader.
            boolean workerStillEligible = false;
            try {
                final ClassLoader nextLoader = config.resolveTargetClassLoader();
                workerStillEligible = worker.enabledFor(nextLoader, config.outputDirectory());
            } catch (final RuntimeException | Error ignored) {
                // Treat any inspection/traversal failure as worker ineligibility without failing the applied rebuild.
                rethrowFatal(ignored);
            }
            if (!workerStillEligible) {
                worker.retireForUnsupportedLoader();
            }
        }
        if (!outcome.applied()
            && (selectedTier == ReloadTier.IN_PLACE
                || selectedTier == ReloadTier.IN_PLACE_ENHANCED
                || selectedTier == ReloadTier.CONTEXT_REBUILD && contextRebuildHandler.isPresent()
                || selectedTier == ReloadTier.RESOURCE)) {
            notifySafely(() -> listener.onReloadFailed(selectedTier, new IllegalStateException(outcome.detail())));
            emitDecision(selectedTier, false, outcome.detail(), outcome.duration());
        } else {
            notifyCompleted(outcome);
        }
    }

    private void notifyFailure(final ReloadTier tier, final Throwable error) {
        notifySafely(() -> listener.onReloadFailed(tier, error));
        final String detail = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        emitDecision(tier, false, detail, Duration.ZERO);
    }

    private void emitDecision(
        final ReloadTier selectedTier,
        final boolean applied,
        final String detail,
        final Duration duration
    ) {
        final ReloadDecision decision = new ReloadDecision(
            decisionClassifiedTier,
            selectedTier,
            decisionEnhancedCandidate,
            decisionEnhancedSupported,
            decisionPolicyAllowed,
            decisionDenyReason,
            lastMutationAttempted,
            applied,
            detail,
            duration);
        notifySafely(() -> listener.onReloadDecided(decision));
    }

    private static void notifySafely(final Runnable callback) {
        try {
            callback.run();
        } catch (final RuntimeException | Error exception) {
            rethrowFatal(exception);
            LOGGER.log(System.Logger.Level.ERROR, "Reload listener failed; continuing reload work.", exception);
        }
    }
}

