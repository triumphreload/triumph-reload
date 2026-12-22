package com.triumphinteractive.reload.engine;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collections;
import java.util.Enumeration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.ForwardingJavaFileObject;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Compiles changed Java sources and, when Groovy is available at runtime, Groovy sources against
 * existing application output.
 *
 * <p>When the target loader contains Grails, Groovy compilation attaches
 * {@code GrailsAwareInjectionOperation} so {@code grails-app/domain} sources receive GORM AST
 * unless {@code GlobalGrailsClassInjectorTransformation} is already on the loader. Attaching both
 * duplicates TagLib methods; the global transform is the one that also injects TagLib traits.
 * Whenever {@code GrailsAwareInjectionOperation} is present on the target loader, Groovy compiles
 * serialize on that defining class and clear cached injector state before and after each compile
 * (including failed compiles) without clearing runtime discovery registries.
 * Classes being recompiled are hidden from the compile parent, the thread context loader, and
 * Groovy classpath directories that already contain their {@code .class} files so Groovy cannot
 * reuse a previously loaded schema. Additional top-level classes in the same Groovy file are
 * not hidden. The engine module still has no compile-time Grails dependency.</p>
 *
 * <p>Compiling only changed sources is the first of the three costs the architecture attacks,
 * followed by framework scanning and application initialization.</p>
 */
public final class IncrementalCompiler implements AutoCloseable {
    private static final int MAX_CACHED_PROFILES = 8;
    private final Object lock;
    private final JavaCompiler compiler;
    private final StandardJavaFileManager fileManager;
    private final String pathSeparator;
    private final String runtimeClassPath;
    /** Published-class evidence per published directory; compiler flags do not change while the app runs. */
    private final Map<Path, CompletableFuture<PublishedCompilationProfile.ClassEvidence>> classEvidence;
    /** Scans started before any compile; each is checked against the published files once before use. */
    private final Set<CompletableFuture<PublishedCompilationProfile.ClassEvidence>> unverifiedPrewarms;
    /** Per-archive processor declarations, so a new application loader does not reopen every jar. */
    private final Map<PublishedCompilationProfile.ArchiveKey, Boolean> processorArchives;
    /** Processor result per compile classpath, so a reload does not stat every classpath entry again. */
    private final Map<String, Boolean> processorsByClasspath;
    private volatile Thread prewarmThread;
    private boolean closed;
    private volatile Set<Path> systemLaunchRoots;

    /**
     * Creates a compiler with one reusable file manager and a resolved runtime classpath.
     */
    public IncrementalCompiler() {
        this(new Object(), new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet(), new ConcurrentHashMap<>(),
            new ConcurrentHashMap<>());
    }

    /**
     * Shares the compilation lock as well as evidence with {@code evidenceSource}: Grails AST
     * transforms share mutable state through the target loader even with separate file managers.
     */
    IncrementalCompiler(final IncrementalCompiler evidenceSource) {
        this(evidenceSource.lock, evidenceSource.classEvidence, evidenceSource.unverifiedPrewarms,
            evidenceSource.processorArchives,
            evidenceSource.processorsByClasspath);
    }

    private IncrementalCompiler(
        final Object lock,
        final Map<Path, CompletableFuture<PublishedCompilationProfile.ClassEvidence>> classEvidence,
        final Set<CompletableFuture<PublishedCompilationProfile.ClassEvidence>> unverifiedPrewarms,
        final Map<PublishedCompilationProfile.ArchiveKey, Boolean> processorArchives,
        final Map<String, Boolean> processorsByClasspath
    ) {
        this.lock = lock;
        this.classEvidence = classEvidence;
        this.unverifiedPrewarms = unverifiedPrewarms;
        this.processorArchives = processorArchives;
        this.processorsByClasspath = processorsByClasspath;
        compiler = ToolProvider.getSystemJavaCompiler();
        fileManager = compiler == null
            ? null
            : compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8);
        pathSeparator = System.getProperty("path.separator");
        runtimeClassPath = System.getProperty("java.class.path", "");
    }

    /**
     * Compiles source files into the configured output directory without propagating failures.
     * Calls are serialized because the warm file manager is mutable and shared.
     *
     * @param sourceFiles Java source files to compile
     * @param outputDirectory class output directory, also included on the compilation classpath
     * @return generated class bytes and readable diagnostics
     */
    public CompilationResult compile(final List<Path> sourceFiles, final Path outputDirectory) {
        return compile(sourceFiles, outputDirectory, IncrementalCompiler.class.getClassLoader());
    }

    CompilationResult compile(
        final List<Path> sourceFiles,
        final Path outputDirectory,
        final ClassLoader targetClassLoader
    ) {
        return compile(sourceFiles, outputDirectory, outputDirectory, targetClassLoader);
    }

    /**
     * Compiles source files into {@code outputDirectory} against {@code classPathDirectory}
     * and {@code targetClassLoader}.
     *
     * <p>ReloadEngine uses a staging output directory so previously published application
     * classes remain on the compile classpath until publication. Groovy compilation hides
     * classes being recompiled from that classpath and from the compile parent.</p>
     *
     * @param sourceFiles Java or Groovy sources to compile
     * @param outputDirectory class output directory
     * @param classPathDirectory previously published application classes
     * @param targetClassLoader application loader that may already define those classes
     * @return generated class bytes and readable diagnostics
     */
    public CompilationResult compile(
        final List<Path> sourceFiles,
        final Path outputDirectory,
        final Path classPathDirectory,
        final ClassLoader targetClassLoader
    ) {
        final long startedAt = System.nanoTime();
        synchronized (lock) {
            final long acquiredAt = System.nanoTime();
            try {
                if (closed) {
                    return failure("The incremental compiler is closed.", startedAt);
                }
                if (sourceFiles == null || sourceFiles.isEmpty()) {
                    return failure("No source files were supplied.", startedAt);
                }
                if (sourceFiles.stream().anyMatch(path -> path == null)) {
                    return failure("A source path was null.", startedAt);
                }
                if (outputDirectory == null) {
                    return failure("The output directory was null.", startedAt);
                }
                if (targetClassLoader == null) {
                    return failure("The target class loader was null.", startedAt);
                }
                final Path normalizedOutput = outputDirectory.toAbsolutePath().normalize();
                if (classPathDirectory == null) {
                    return failure("The classpath directory was null.", startedAt);
                }
                final Path normalizedClassPath = classPathDirectory.toAbsolutePath().normalize();
                Files.createDirectories(normalizedOutput);
                final List<Path> groovySources = sourceFiles.stream()
                    .filter(IncrementalCompiler::isGroovySource)
                    .toList();
                final List<Path> javaSources = sourceFiles.stream()
                    .filter(path -> !isGroovySource(path))
                    .toList();
                if (!groovySources.isEmpty() && !javaSources.isEmpty()) {
                    return compileMixed(
                        javaSources, groovySources, normalizedOutput, normalizedClassPath,
                        targetClassLoader, startedAt);
                }
                // Each compiler already returns an immutable result. Reassembling it would
                // defensively clone every generated class twice more.
                return groovySources.isEmpty()
                    ? compileJava(javaSources, normalizedOutput, normalizedClassPath, targetClassLoader, startedAt)
                    : compileGroovy(groovySources, normalizedOutput, normalizedClassPath, targetClassLoader,
                        startedAt, false);
            } catch (final Exception exception) {
                return failure(exception.getClass().getSimpleName() + ": " + readableMessage(exception), startedAt);
            } finally {
                System.getLogger(IncrementalCompiler.class.getName()).log(System.Logger.Level.DEBUG,
                    "compile-timing thread=" + Thread.currentThread().getName()
                        + " sources=" + (sourceFiles == null ? 0 : sourceFiles.size())
                        + " waitMs=" + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(acquiredAt - startedAt)
                        + " workMs=" + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acquiredAt));
            }
        }
    }

    private CompilationResult compileMixed(
        final List<Path> javaSources,
        final List<Path> groovySources,
        final Path outputDirectory,
        final Path classPathDirectory,
        final ClassLoader targetClassLoader,
        final long startedAt
    ) throws IOException {
        final Path stagingDirectory = Files.createTempDirectory(
            outputDirectory.getParent(), ".triumph-mixed-");
        try {
            final List<Path> allSources = new ArrayList<>(groovySources);
            allSources.addAll(javaSources);
            final CompilationResult jointResult = compileGroovy(
                allSources, stagingDirectory, classPathDirectory, targetClassLoader, startedAt, true);
            if (!jointResult.success()) {
                return jointResult;
            }

            // Re-run javac against the complete staged Groovy output. Joint compilation supplies
            // Groovy stubs to javac, while this pass validates and captures Java against final
            // Groovy bytecode rather than publishing either language's partial output.
            final CompilationResult javaResult = compileJava(
                javaSources, stagingDirectory, classPathDirectory, targetClassLoader, startedAt);
            if (!javaResult.success()) {
                return javaResult;
            }

            final Map<String, byte[]> generatedBytes = new LinkedHashMap<>(jointResult.classBytes());
            generatedBytes.putAll(javaResult.classBytes());
            final Map<Path, Set<String>> ownership = new LinkedHashMap<>(jointResult.sourceOwnership());
            ownership.putAll(javaResult.sourceOwnership());
            for (final Map.Entry<String, byte[]> generated : generatedBytes.entrySet()) {
                final Path classFile = outputDirectory.resolve(
                    generated.getKey().replace('.', java.io.File.separatorChar) + ".class");
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, generated.getValue());
            }
            final List<String> compilationDiagnostics = new ArrayList<>(jointResult.diagnostics());
            compilationDiagnostics.addAll(javaResult.diagnostics());
            return new CompilationResult(
                true, generatedBytes, ownership, compilationDiagnostics, elapsed(startedAt));
        } finally {
            deleteTree(stagingDirectory);
        }
    }

    private CompilationResult compileJava(
        final List<Path> sourceFiles,
        final Path outputDirectory,
        final Path classPathDirectory,
        final ClassLoader targetClassLoader,
        final long startedAt
    ) throws IOException {
        final DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        final Map<String, byte[]> generatedBytes = new LinkedHashMap<>();
        final Map<Path, Set<String>> sourceOwnership = new LinkedHashMap<>();
        if (compiler == null || fileManager == null) {
            return failure("The running Java runtime does not provide a system compiler.", startedAt);
        }
        try {
            final Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(sourceFiles);
            final Set<Path> normalizedSources = sourceFiles.stream()
                .map(path -> path.toAbsolutePath().normalize())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            normalizedSources.forEach(source -> sourceOwnership.put(source, new LinkedHashSet<>()));
            final CapturingFileManager capturingManager = new CapturingFileManager(
                fileManager, generatedBytes, sourceOwnership, normalizedSources);
            final boolean success = Boolean.TRUE.equals(compiler.getTask(
                null,
                capturingManager,
                collector,
                compilerOptions(compilationPaths(outputDirectory, classPathDirectory, targetClassLoader)),
                null,
                units
            ).call());
            return new CompilationResult(
                success, generatedBytes, sourceOwnership, diagnostics(collector), elapsed(startedAt));
        } catch (final RuntimeException exception) {
            final List<String> compilationDiagnostics = new ArrayList<>(diagnostics(collector));
            compilationDiagnostics.add(exception.getClass().getSimpleName() + ": " + readableMessage(exception));
            return new CompilationResult(false, Map.of(), compilationDiagnostics, elapsed(startedAt));
        }
    }

    private CompilationResult compileGroovy(
        final List<Path> sourceFiles,
        final Path outputDirectory,
        final Path classPathDirectory,
        final ClassLoader targetClassLoader,
        final long startedAt,
        final boolean jointCompilation
    ) {
        URLClassLoader excludedClasspathLoader = null;
        final ClassLoader previousContext = Thread.currentThread().getContextClassLoader();
        try {
            final CompilationPaths paths = compilationPaths(
                outputDirectory, classPathDirectory, targetClassLoader);
            final PublishedCompilationProfile profile = profile(paths, jointCompilation);
            final Set<String> hiddenNames = groovyBinaryNames(sourceFiles);
            final boolean launchLoader = !jointCompilation && paths.targetClassPath().isEmpty()
                && targetClassLoader == ClassLoader.getSystemClassLoader()
                && "jdk.internal.loader.ClassLoaders$AppClassLoader".equals(targetClassLoader.getClass().getName());
            final Set<Path> roots = launchLoader ? cachedSystemLaunchRoots(targetClassLoader) : Set.of();
            final GroovyClasspath groovyPaths = groovyClasspath(
                classpath(paths), hiddenNames, paths.outputDirectory(), paths.classPathDirectory(),
                launchLoader, roots);
            final ClassLoader classpathParent;
            if (groovyPaths.siblingDirectories().isEmpty()) {
                classpathParent = targetClassLoader;
            } else {
                excludedClasspathLoader = new URLClassLoader(
                    classpathUrls(groovyPaths.siblingDirectories()), targetClassLoader);
                classpathParent = excludedClasspathLoader;
            }
            final ClassLoader compileParent = hiddenNames.isEmpty()
                ? classpathParent
                : new HidingClassLoader(classpathParent, hiddenNames);
            Thread.currentThread().setContextClassLoader(compileParent);
            final GrailsCompilerState grailsState = GrailsCompilerState.forLoader(targetClassLoader);
            return grailsState.runSerialized(() -> executeGroovyCompilation(
                sourceFiles,
                outputDirectory,
                profile,
                groovyPaths,
                compileParent,
                targetClassLoader,
                grailsState,
                startedAt,
                jointCompilation));
        } catch (final ClassNotFoundException | NoClassDefFoundError unavailable) {
            return failure(
                "Groovy incremental compilation is unavailable; change was not applied: "
                    + readableMessage(unavailable),
                startedAt);
        } catch (final ReflectiveOperationException | LinkageError | IOException failure) {
            final Throwable cause = failure instanceof InvocationTargetException invocation
                && invocation.getCause() != null ? invocation.getCause() : failure;
            return failure("Groovy compilation failed; change was not applied: " + readableMessage(cause), startedAt);
        } finally {
            Thread.currentThread().setContextClassLoader(previousContext);
            if (excludedClasspathLoader != null) {
                try {
                    excludedClasspathLoader.close();
                } catch (final IOException ignored) {
                    // The compilation result remains authoritative; a transient loader close failure is non-fatal.
                }
            }
        }
    }

    private CompilationResult executeGroovyCompilation(
        final List<Path> sourceFiles,
        final Path outputDirectory,
        final PublishedCompilationProfile profile,
        final GroovyClasspath groovyPaths,
        final ClassLoader compileParent,
        final ClassLoader targetClassLoader,
        final GrailsCompilerState grailsState,
        final long startedAt,
        final boolean jointCompilation
    ) throws ReflectiveOperationException {
        Object groovyClassLoader = null;
        try {
            final Class<?> configurationType = Class.forName(
                "org.codehaus.groovy.control.CompilerConfiguration", true, targetClassLoader);
            final Object configuration = configurationType.getConstructor().newInstance();
            configurationType.getMethod("setTargetDirectory", java.io.File.class)
                .invoke(configuration, outputDirectory.toFile());
            configurationType.getMethod("setClasspath", String.class).invoke(configuration, groovyPaths.local());
            configurationType.getMethod("setParameters", boolean.class)
                .invoke(configuration, profile.groovyParameters());
            configurationType.getMethod("setDebug", boolean.class)
                .invoke(configuration, profile.groovyDebug());
            configurationType.getMethod("setTargetBytecode", String.class)
                .invoke(configuration, Integer.toString(profile.release()));
            if (profile.groovyIndy() != null) {
                configurationType.getMethod("setOptimizationOptions", Map.class)
                    .invoke(configuration, Map.of("indy", profile.groovyIndy()));
            }
            if (jointCompilation) {
                final List<String> flags = new ArrayList<>();
                if (profile.parameters()) {
                    flags.add("parameters");
                }
                if (profile.debug()) {
                    flags.add("g");
                }
                // Explicit stub compilation units win over published classes regardless of timestamps.
                // Disk stubs on sourcepath let javac select a newer stale class from a parent URL.
                configurationType.getMethod("setJointCompilationOptions", Map.class)
                    .invoke(configuration, Map.of(
                        "memStub", true,
                        "flags", flags.toArray(String[]::new)));
            }

            final Class<?> groovyClassLoaderType = Class.forName(
                "groovy.lang.GroovyClassLoader", true, targetClassLoader);
            groovyClassLoader = groovyClassLoaderType
                .getConstructor(ClassLoader.class, configurationType)
                .newInstance(compileParent, configuration);
            if (!groovyPaths.full().equals(groovyPaths.local())) {
                configurationType.getMethod("setClasspath", String.class).invoke(configuration, groovyPaths.full());
            }
            final Class<?> compilationUnitType;
            final Object compilationUnit;
            if (jointCompilation) {
                compilationUnitType = Class.forName(
                    "org.codehaus.groovy.tools.javac.JavaAwareCompilationUnit", true, targetClassLoader);
                compilationUnit = compilationUnitType
                    .getConstructor(configurationType, groovyClassLoaderType)
                    .newInstance(configuration, groovyClassLoader);
                final java.io.File[] files = sourceFiles.stream()
                    .map(Path::toFile).toArray(java.io.File[]::new);
                compilationUnitType.getMethod("addSources", java.io.File[].class)
                    .invoke(compilationUnit, (Object) files);
            } else {
                compilationUnitType = Class.forName(
                    "org.codehaus.groovy.control.CompilationUnit", true, targetClassLoader);
                compilationUnit = compilationUnitType
                    .getConstructor(configurationType, CodeSource.class, groovyClassLoaderType)
                    .newInstance(configuration, null, groovyClassLoader);
                for (final Path sourceFile : sourceFiles) {
                    compilationUnitType.getMethod("addSource", java.io.File.class)
                        .invoke(compilationUnit, sourceFile.toFile());
                }
            }
            attachGrailsInjectionIfAvailable(
                compilationUnitType, compilationUnit, targetClassLoader, grailsState);
            grailsState.runWithCleanInjectors(
                () -> compilationUnitType.getMethod("compile").invoke(compilationUnit));
            final Collection<?> generatedClasses = (Collection<?>) compilationUnitType
                .getMethod("getClasses").invoke(compilationUnit);
            final Map<String, byte[]> generatedBytes = new LinkedHashMap<>();
            for (final Object generatedClass : generatedClasses) {
                final Class<?> generatedClassType = generatedClass.getClass();
                final String name = (String) generatedClassType.getMethod("getName").invoke(generatedClass);
                final byte[] bytes = (byte[]) generatedClassType.getMethod("getBytes").invoke(generatedClass);
                generatedBytes.put(name, bytes);
            }
            final Map<Path, Set<String>> sourceOwnership = groovySourceOwnership(
                compilationUnitType, compilationUnit, generatedBytes.keySet());
            return new CompilationResult(true, generatedBytes, sourceOwnership, profile.diagnostics(), elapsed(startedAt));
        } finally {
            if (groovyClassLoader instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (final Exception ignored) {
                    // The compilation result remains authoritative; a transient loader close failure is non-fatal.
                }
            }
        }
    }

    /**
     * Attaches Grails' source-aware injector when that class is present on the target loader.
     *
     * <p>When {@code GlobalGrailsClassInjectorTransformation} is on the loader, it already injects
     * artefacts and traits once. Attaching this operation as well duplicates TagLib methods such
     * as {@code $getTagLibNamespace()}. {@code GormTransformer} still gates on
     * {@code grails-app/domain} URLs. Missing Grails types are not a Groovy-compiler outage.</p>
     */
    private static void attachGrailsInjectionIfAvailable(
        final Class<?> compilationUnitType,
        final Object compilationUnit,
        final ClassLoader targetClassLoader,
        final GrailsCompilerState grailsState
    ) throws ReflectiveOperationException {
        final Class<?> operationType = grailsState.operationType();
        if (operationType == null) {
            return;
        }
        try {
            Class.forName(
                GrailsCompilerState.GLOBAL_TRANSFORM_CLASS_NAME,
                true,
                targetClassLoader);
            return;
        } catch (final ClassNotFoundException | NoClassDefFoundError ignored) {
            // Fall through to the explicit injector when the global transform is absent.
        }
        final Class<?> phasesType = Class.forName(
            "org.codehaus.groovy.control.Phases", true, targetClassLoader);
        final int canonicalization = phasesType.getField("CANONICALIZATION").getInt(null);
        final Class<?> primaryOperationType = Class.forName(
            "org.codehaus.groovy.control.CompilationUnit$IPrimaryClassNodeOperation", true, targetClassLoader);
        compilationUnitType.getMethod("addPhaseOperation", primaryOperationType, int.class)
            .invoke(compilationUnit, operationType.getConstructor().newInstance(), canonicalization);
    }

    /**
     * Closes the warm file manager. Repeated calls are harmless.
     */
    @Override
    public void close() {
        final Thread warmer;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            warmer = prewarmThread;
        }
        if (warmer != null) {
            try {
                // Let a running scan release its directory and archive handles before callers delete them.
                warmer.join(30_000);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            if (fileManager != null) {
                try {
                    fileManager.close();
                } catch (final IOException exception) {
                    throw new UncheckedIOException("Unable to close the incremental compiler file manager", exception);
                }
            }
        }
    }

    private String classpath(final CompilationPaths paths) {
        return paths.outputDirectory() + pathSeparator
            + paths.classPathDirectory() + pathSeparator
            + String.join(pathSeparator, paths.targetClassPath()) + pathSeparator + runtimeClassPath;
    }

    /**
     * Starts the published-class scan on a daemon thread so the first reload does not pay for it.
     * A reload that arrives first waits for the same in-flight scan rather than repeating it. The first
     * compile to use the result rescans if the scan failed or the published class files changed since. The target loader is deliberately not touched here
     * because resolving a dynamic loader is a snapshot with side effects owned by the reload itself.
     *
     * @param classPathDirectory previously published application classes
     */
    void prewarm(final Path classPathDirectory) {
        final Path directory = classPathDirectory.toAbsolutePath().normalize();
        synchronized (lock) {
            // Registered under the lock so close() either sees this thread or prevents it from starting.
            if (closed) {
                return;
            }
            final CompletableFuture<PublishedCompilationProfile.ClassEvidence> created = new CompletableFuture<>();
            makeRoomForEvidence(directory);
            if (classEvidence.putIfAbsent(directory, created) != null) {
                return;
            }
            unverifiedPrewarms.add(created);
            final Thread warmer = new Thread(() -> scanInto(directory, created), "triumph-reload-profile-prewarm");
            warmer.setDaemon(true);
            prewarmThread = warmer;
            warmer.start();
        }
    }

    void awaitPrewarm() throws InterruptedException {
        final Thread warmer;
        synchronized (lock) {
            warmer = prewarmThread;
        }
        if (warmer != null) {
            warmer.join();
        }
    }

    private PublishedCompilationProfile profile(final CompilationPaths paths, final boolean usesJavac)
        throws IOException {
        // Staging is deliberately excluded: a fresh directory is created for every reload.
        final Path directory = paths.classPathDirectory();
        CompletableFuture<PublishedCompilationProfile.ClassEvidence> evidence = evidenceFor(directory);
        final boolean prewarmed = unverifiedPrewarms.remove(evidence);
        PublishedCompilationProfile.ClassEvidence scanned;
        try {
            scanned = evidence.join();
        } catch (final java.util.concurrent.CompletionException failure) {
            classEvidence.remove(directory, evidence);
            if (!prewarmed) {
                throw unwrap(failure);
            }
            scanned = null;
        }
        if (prewarmed && (scanned == null || !scanned.matches(directory))) {
            // The prewarm failed or overlapped a build publishing classes: scan what is published now.
            classEvidence.remove(directory, evidence);
            evidence = evidenceFor(directory);
            try {
                scanned = evidence.join();
            } catch (final java.util.concurrent.CompletionException failure) {
                classEvidence.remove(directory, evidence);
                throw unwrap(failure);
            }
        }
        if (scanned.isEmpty()) {
            // Nothing is published yet: use the defaults for this compile and look again next time.
            classEvidence.remove(directory, evidence);
        }
        // Pure Groovy has its own AST transform discovery. Only javac uses the processor
        // service check, so defer opening archives until a Java or joint batch needs it.
        if (!usesJavac) {
            return PublishedCompilationProfile.of(scanned, false);
        }
        final String classpath = profileClasspath(paths);
        Boolean processors = processorsByClasspath.get(classpath);
        if (processors == null) {
            processors = PublishedCompilationProfile.hasProcessors(classpath, pathSeparator, processorArchives);
            if (processorsByClasspath.size() >= MAX_CACHED_PROFILES) {
                processorsByClasspath.clear();
            }
            processorsByClasspath.put(classpath, processors);
        }
        return PublishedCompilationProfile.of(scanned, processors);
    }

    private CompletableFuture<PublishedCompilationProfile.ClassEvidence> evidenceFor(final Path directory) {
        final CompletableFuture<PublishedCompilationProfile.ClassEvidence> created = new CompletableFuture<>();
        makeRoomForEvidence(directory);
        final CompletableFuture<PublishedCompilationProfile.ClassEvidence> existing =
            classEvidence.putIfAbsent(directory, created);
        if (existing != null) {
            return existing;
        }
        scanInto(directory, created);
        return created;
    }

    private void makeRoomForEvidence(final Path incoming) {
        if (classEvidence.size() < MAX_CACHED_PROFILES || classEvidence.containsKey(incoming)) {
            return;
        }
        for (final Path cached : List.copyOf(classEvidence.keySet())) {
            if (!cached.equals(incoming)) {
                final CompletableFuture<PublishedCompilationProfile.ClassEvidence> evicted = classEvidence.remove(cached);
                if (evicted != null) {
                    unverifiedPrewarms.remove(evicted);
                }
                return;
            }
        }
    }

    private static IOException unwrap(final java.util.concurrent.CompletionException failure) {
        final Throwable cause = failure.getCause();
        if (cause instanceof IOException io) {
            return io;
        }
        if (cause instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        throw failure;
    }

    private static void scanInto(
        final Path directory,
        final CompletableFuture<PublishedCompilationProfile.ClassEvidence> target
    ) {
        try {
            target.complete(PublishedCompilationProfile.ClassEvidence.scan(directory));
        } catch (final Throwable failure) {
            // Complete on every failure, including Errors: compiles join this future under the compile lock.
            target.completeExceptionally(failure);
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }

    private String profileClasspath(final CompilationPaths paths) {
        return paths.classPathDirectory() + pathSeparator
            + String.join(pathSeparator, paths.targetClassPath()) + pathSeparator + runtimeClassPath;
    }

    private List<String> compilerOptions(final CompilationPaths paths) throws IOException {
        final PublishedCompilationProfile profile = profile(paths, true);
        final List<String> options = new ArrayList<>(List.of(
            "-classpath", classpath(paths),
            "-d", paths.outputDirectory().toString(),
            "-encoding", StandardCharsets.UTF_8.name()));
        // --release routes platform classes through ct.sym on every task, which is measurably slower than
        // the shared runtime image. Pass it only when the published target differs from this JDK.
        if (profile.release() != Runtime.version().feature()) {
            options.add("--release");
            options.add(Integer.toString(profile.release()));
        }
        if (profile.parameters()) {
            options.add("-parameters");
        }
        if (profile.debug()) {
            options.add("-g");
        }
        if (!profile.processors()) {
            options.add("-proc:none");
        }
        return options;
    }

    private Set<Path> cachedSystemLaunchRoots(final ClassLoader loader) {
        Set<Path> cached = systemLaunchRoots;
        if (cached == null) {
            cached = Set.copyOf(launchRoots(loader));
            systemLaunchRoots = cached;
        }
        return cached;
    }

    // Only ordinary, parent-first launch directories are redundant. A path in java.class.path
    // alone is insufficient evidence: the VM may have ignored a missing directory at startup.
    static Set<Path> launchRoots(final ClassLoader loader) {
        try {
            final Set<Path> roots = new LinkedHashSet<>();
            final Enumeration<URL> urls = loader.getResources("");
            while (urls.hasMoreElements()) {
                final URL url = urls.nextElement();
                if ("file".equals(url.getProtocol())) {
                    roots.add(Path.of(url.toURI()).toAbsolutePath().normalize());
                }
            }
            return roots;
        } catch (final IOException | URISyntaxException | RuntimeException unavailable) {
            return Set.of();
        }
    }

    record GroovyClasspath(String full, String local, Set<Path> siblingDirectories) { }

    // Keep the full configuration available to transforms. The disposable loader only
    // needs URLs that its parent cannot already search. The extra sibling loader is
    // below HidingClassLoader, so unchanged siblings remain visible without exposing
    // the previous definition of a class currently being compiled.
    static GroovyClasspath groovyClasspath(
        final String classpath, final Set<String> hiddenNames,
        final Path output, final Path published, final boolean launchLoader, final Set<Path> launchRoots
    ) {
        final Set<Path> excluded = new LinkedHashSet<>();
        final List<String> full = new ArrayList<>();
        final List<String> local = new ArrayList<>();
        final String separator = java.io.File.pathSeparator;
        for (final String entry : classpath.split(java.util.regex.Pattern.quote(separator))) {
            if (entry.isEmpty()) {
                continue;
            }
            final Path path = normalizedPath(entry);
            if (!hiddenNames.isEmpty() && directoryContainsHiddenClass(path, hiddenNames)) {
                excluded.add(path);
                continue;
            }
            full.add(entry);
            if (!launchLoader || path.equals(output)
                || !launchRoots.contains(path) && (!entry.endsWith(".jar") || path.equals(published))) {
                local.add(entry);
            }
        }
        if (launchLoader) {
            excluded.removeAll(launchRoots);
        }
        final String configured = String.join(separator, full);
        return new GroovyClasspath(configured,
            launchLoader ? String.join(separator, local) : configured, excluded);
    }

    private static URL[] classpathUrls(final Set<Path> directories) throws IOException {
        final URL[] urls = new URL[directories.size()];
        int index = 0;
        for (final Path directory : directories) {
            urls[index++] = directory.toUri().toURL();
        }
        return urls;
    }

    private static Path normalizedPath(final String path) {
        return Path.of(path).toAbsolutePath().normalize();
    }

    private static boolean directoryContainsHiddenClass(final Path entry, final Set<String> hiddenNames) {
        if (!Files.isDirectory(entry)) {
            return false;
        }
        for (final String binaryName : hiddenNames) {
            Path classFile = entry;
            final String[] parts = binaryName.split("\\.");
            for (int index = 0; index < parts.length; index++) {
                classFile = classFile.resolve(
                    index == parts.length - 1 ? parts[index] + ".class" : parts[index]);
            }
            if (Files.isRegularFile(classFile)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> groovyBinaryNames(final List<Path> sourceFiles) throws IOException {
        final Set<String> names = new LinkedHashSet<>();
        for (final Path source : sourceFiles) {
            final String binaryName = groovyBinaryName(source);
            if (binaryName != null) {
                names.add(binaryName);
            }
        }
        return names;
    }

    private static String groovyBinaryName(final Path source) throws IOException {
        if (!isGroovySource(source) || !Files.isRegularFile(source)) {
            return null;
        }
        final String fileName = source.getFileName().toString();
        final String simpleName = fileName.substring(0, fileName.length() - ".groovy".length());
        final String packageName = packageName(Files.readString(source, StandardCharsets.UTF_8));
        return packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
    }

    /** Returns the declared package of a Java or Groovy source, or an empty string. */
    static String packageName(final String source) {
        int index = 0;
        while (index < source.length()) {
            index = skipWhitespaceAndComments(source, index);
            if (index >= source.length()) {
                return "";
            }
            if (source.charAt(index) == '@') {
                index = skipAnnotation(source, index);
                continue;
            }
            if (!source.startsWith("package", index)
                || index + "package".length() < source.length()
                && Character.isJavaIdentifierPart(source.codePointAt(index + "package".length()))) {
                return "";
            }
            index = skipWhitespaceAndComments(source, index + "package".length());
            final StringBuilder packageName = new StringBuilder();
            while (index < source.length() && Character.isJavaIdentifierStart(source.codePointAt(index))) {
                final int segmentStart = index;
                index += Character.charCount(source.codePointAt(index));
                while (index < source.length() && Character.isJavaIdentifierPart(source.codePointAt(index))) {
                    index += Character.charCount(source.codePointAt(index));
                }
                packageName.append(source, segmentStart, index);
                index = skipWhitespaceAndComments(source, index);
                if (index >= source.length() || source.charAt(index) != '.') {
                    break;
                }
                packageName.append('.');
                index = skipWhitespaceAndComments(source, index + 1);
            }
            return packageName.toString();
        }
        return "";
    }

    private static int skipWhitespaceAndComments(final String source, int index) {
        while (index < source.length()) {
            while (index < source.length() && Character.isWhitespace(source.charAt(index))) {
                index++;
            }
            final int commentEnd = skipComment(source, index);
            if (commentEnd == index) {
                return index;
            }
            index = commentEnd;
        }
        return index;
    }

    private static int skipComment(final String source, final int index) {
        if (index + 1 >= source.length() || source.charAt(index) != '/') {
            return index;
        }
        if (source.charAt(index + 1) == '/') {
            final int lineEnd = source.indexOf('\n', index + 2);
            return lineEnd < 0 ? source.length() : lineEnd + 1;
        }
        if (source.charAt(index + 1) == '*') {
            final int commentEnd = source.indexOf("*/", index + 2);
            return commentEnd < 0 ? source.length() : commentEnd + 2;
        }
        return index;
    }

    private static int skipAnnotation(final String source, int index) {
        index++;
        while (index < source.length()) {
            if (!Character.isJavaIdentifierStart(source.codePointAt(index))) {
                break;
            }
            index += Character.charCount(source.codePointAt(index));
            while (index < source.length() && Character.isJavaIdentifierPart(source.codePointAt(index))) {
                index += Character.charCount(source.codePointAt(index));
            }
            if (index >= source.length() || source.charAt(index) != '.') {
                break;
            }
            index++;
        }
        index = skipWhitespaceAndComments(source, index);
        return index < source.length() && source.charAt(index) == '('
            ? skipParenthesizedAnnotation(source, index)
            : index;
    }

    private static int skipParenthesizedAnnotation(final String source, int index) {
        int depth = 0;
        boolean previousTokenIsValueLike = false;
        boolean afterMemberAccess = false;
        while (index < source.length()) {
            final char character = source.charAt(index);
            if (character == '\'' || character == '"') {
                index = skipQuotedString(source, index, character);
                previousTokenIsValueLike = true;
                afterMemberAccess = false;
            } else if (character == '$' && index + 1 < source.length() && source.charAt(index + 1) == '/') {
                index = skipDollarSlashyString(source, index);
                previousTokenIsValueLike = true;
                afterMemberAccess = false;
            } else if (character == '/') {
                final int commentEnd = skipComment(source, index);
                if (commentEnd != index) {
                    index = commentEnd;
                } else if (previousTokenIsValueLike) {
                    index++;
                    previousTokenIsValueLike = false;
                    afterMemberAccess = false;
                } else {
                    index = skipSlashyString(source, index);
                    previousTokenIsValueLike = true;
                    afterMemberAccess = false;
                }
            } else if (character == '(') {
                depth++;
                index++;
                previousTokenIsValueLike = false;
                afterMemberAccess = false;
            } else if (character == ')' && --depth == 0) {
                return index + 1;
            } else if (Character.isWhitespace(character)) {
                index++;
            } else if (character == ':' && index + 1 < source.length() && source.charAt(index + 1) == ':') {
                index += 2;
                previousTokenIsValueLike = false;
                afterMemberAccess = true;
            } else if (Character.isJavaIdentifierStart(source.codePointAt(index))) {
                final int wordStart = index;
                while (index < source.length()
                    && Character.isJavaIdentifierPart(source.codePointAt(index))) {
                    index += Character.charCount(source.codePointAt(index));
                }
                previousTokenIsValueLike =
                    afterMemberAccess || !startsExpression(source.substring(wordStart, index));
                afterMemberAccess = false;
            } else {
                final int codePoint = source.codePointAt(index);
                previousTokenIsValueLike = Character.isDigit(codePoint)
                    || character == ')' || character == ']' || character == '}';
                afterMemberAccess = character == '.'
                    || afterMemberAccess && (character == '@' || character == '&');
                index += Character.charCount(codePoint);
            }
        }
        return index;
    }

    /**
     * Reports whether a bare word is a keyword that begins an expression, so a slash directly
     * after it opens a slashy string rather than acting as division.
     *
     * <p>Callers must first rule out member access. Groovy permits these words as property names,
     * so the {@code return} in {@code holder.return / 2} is a value and its slash is division.</p>
     *
     * @param word the identifier just consumed
     * @return {@code true} when a following slash starts a literal
     */
    private static boolean startsExpression(final String word) {
        return switch (word) {
            case "return", "throw", "case", "new", "in", "instanceof", "assert", "yield" -> true;
            default -> false;
        };
    }

    /**
     * Skips a Groovy dollar-slashy string. The literal opens with {@code $/} and closes with the
     * first {@code /$}; inside it {@code $$} and {@code $/} are escapes, and a bare slash is
     * ordinary content rather than a terminator.
     *
     * @param source the source being scanned
     * @param index index of the opening dollar
     * @return the index just past the closing {@code /$}, or the source length when unterminated
     */
    private static int skipDollarSlashyString(final String source, int index) {
        index += 2;
        while (index < source.length()) {
            final char character = source.charAt(index);
            if (character == '$' && index + 1 < source.length()
                && (source.charAt(index + 1) == '$' || source.charAt(index + 1) == '/')) {
                index += 2;
            } else if (character == '/' && index + 1 < source.length() && source.charAt(index + 1) == '$') {
                return index + 2;
            } else {
                index++;
            }
        }
        return index;
    }

    private static int skipSlashyString(final String source, int index) {
        index++;
        while (index < source.length()) {
            if (source.charAt(index) == '\\') {
                index += 2;
            } else if (source.charAt(index) == '/') {
                return index + 1;
            } else {
                index++;
            }
        }
        return index;
    }

    private static int skipQuotedString(final String source, int index, final char quote) {
        final boolean tripleQuoted = index + 2 < source.length()
            && source.charAt(index + 1) == quote && source.charAt(index + 2) == quote;
        index += tripleQuoted ? 3 : 1;
        while (index < source.length()) {
            if (source.charAt(index) == '\\') {
                index += 2;
            } else if (source.charAt(index) == quote
                && (!tripleQuoted || index + 2 < source.length()
                    && source.charAt(index + 1) == quote && source.charAt(index + 2) == quote)) {
                return index + (tripleQuoted ? 3 : 1);
            } else {
                index++;
            }
        }
        return index;
    }

    private static CompilationPaths compilationPaths(
        final Path outputDirectory,
        final Path classPathDirectory,
        final ClassLoader targetClassLoader
    ) {
        final List<String> targetClassPath = new ArrayList<>();
        for (ClassLoader loader = targetClassLoader; loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urlClassLoader) {
                for (final java.net.URL url : urlClassLoader.getURLs()) {
                    if (url.getProtocol().equals("file")) {
                        try {
                            targetClassPath.add(Path.of(url.toURI()).toString());
                        } catch (final URISyntaxException exception) {
                            throw new IllegalArgumentException("Invalid target class loader URL: " + url, exception);
                        }
                    }
                }
            }
        }
        return new CompilationPaths(outputDirectory, classPathDirectory, List.copyOf(targetClassPath));
    }

    private static CompilationResult failure(final String diagnostic, final long startedAt) {
        return new CompilationResult(false, Map.of(), List.of(diagnostic), elapsed(startedAt));
    }

    private static List<String> diagnostics(final DiagnosticCollector<JavaFileObject> collector) {
        return collector.getDiagnostics().stream().map(IncrementalCompiler::formatDiagnostic).toList();
    }

    private static String formatDiagnostic(final Diagnostic<? extends JavaFileObject> diagnostic) {
        final String source = diagnostic.getSource() == null
            ? "<unknown>"
            : Path.of(diagnostic.getSource().toUri()).getFileName().toString();
        return source + ":" + diagnostic.getLineNumber() + ": "
            + diagnostic.getKind().name().toLowerCase(Locale.ROOT) + ": "
            + diagnostic.getMessage(Locale.ROOT);
    }

    /** The one definition of a Groovy source, also on file systems that preserve an extension like GROOVY. */
    static boolean isGroovySource(final Path path) {
        final Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".groovy");
    }

    private static String readableMessage(final Throwable failure) {
        return failure.getMessage() == null ? "Compilation failed." : failure.getMessage();
    }

    private static Duration elapsed(final long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    private static void deleteTree(final Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static Map<Path, Set<String>> groovySourceOwnership(
        final Class<?> compilationUnitType,
        final Object compilationUnit,
        final Set<String> generatedNames
    ) throws ReflectiveOperationException {
        final Object compileUnit = compilationUnitType.getMethod("getAST").invoke(compilationUnit);
        final Collection<?> modules = (Collection<?>) compileUnit.getClass().getMethod("getModules").invoke(compileUnit);
        final Map<Path, Set<String>> ownership = new LinkedHashMap<>();
        for (final Object module : modules) {
            final Object context = module.getClass().getMethod("getContext").invoke(module);
            final String sourceName = (String) context.getClass().getMethod("getName").invoke(context);
            final Path source = Path.of(sourceName).toAbsolutePath().normalize();
            final Collection<?> declaredClasses = (Collection<?>) module.getClass().getMethod("getClasses").invoke(module);
            final Set<String> declaredNames = new LinkedHashSet<>();
            for (final Object declaredClass : declaredClasses) {
                declaredNames.add((String) declaredClass.getClass().getMethod("getName").invoke(declaredClass));
            }
            final Set<String> ownedNames = new LinkedHashSet<>();
            for (final String generatedName : generatedNames) {
                if (declaredNames.stream().anyMatch(name -> ownsGeneratedGroovyName(name, generatedName))) {
                    ownedNames.add(generatedName);
                }
            }
            ownership.put(source, ownedNames);
        }
        return ownership;
    }

    private static boolean ownsGeneratedGroovyName(final String declaredName, final String generatedName) {
        if (generatedName.equals(declaredName) || generatedName.startsWith(declaredName + "$")) {
            return true;
        }
        final String gormImplementation = gormDataServiceImplementationName(declaredName);
        return gormImplementation != null
            && (generatedName.equals(gormImplementation) || generatedName.startsWith(gormImplementation + "$"));
    }

    private static String gormDataServiceImplementationName(final String topLevelName) {
        if (topLevelName == null) {
            return null;
        }
        final int lastDot = topLevelName.lastIndexOf('.');
        final String simpleName = lastDot < 0 ? topLevelName : topLevelName.substring(lastDot + 1);
        if (!simpleName.endsWith("Service")) {
            return null;
        }
        final String packagePrefix = lastDot < 0 ? "" : topLevelName.substring(0, lastDot + 1);
        return packagePrefix + "$" + simpleName + "Implementation";
    }

    private record CompilationPaths(
        Path outputDirectory,
        Path classPathDirectory,
        List<String> targetClassPath
    ) {
    }

    private static final class HidingClassLoader extends ClassLoader {
        private final Set<String> hiddenNames;

        HidingClassLoader(final ClassLoader parent, final Set<String> hiddenNames) {
            super(parent);
            this.hiddenNames = hiddenNames;
        }

        private boolean hidden(final String binaryName) {
            for (final String hiddenName : hiddenNames) {
                if (binaryName.startsWith(hiddenName) && (binaryName.length() == hiddenName.length()
                    || binaryName.charAt(hiddenName.length()) == '$')) {
                    return true;
                }
            }
            return false;
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (hidden(name)) {
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(final String name) {
            if (hiddenResource(name)) {
                return null;
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(final String name) throws IOException {
            if (hiddenResource(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getResources(name);
        }

        private boolean hiddenResource(final String resourceName) {
            if (resourceName == null || !resourceName.endsWith(".class")) {
                return false;
            }
            return hidden(resourceName.substring(0, resourceName.length() - 6).replace('/', '.'));
        }
    }

    private static final class CapturingFileManager
        extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private final Map<String, byte[]> generatedBytes;
        private final Map<Path, Set<String>> sourceOwnership;
        private final Set<Path> sourceFiles;

        CapturingFileManager(
            final StandardJavaFileManager fileManager,
            final Map<String, byte[]> generatedBytes,
            final Map<Path, Set<String>> sourceOwnership,
            final Set<Path> sourceFiles
        ) {
            super(fileManager);
            this.generatedBytes = generatedBytes;
            this.sourceOwnership = sourceOwnership;
            this.sourceFiles = sourceFiles;
        }

        @Override
        public JavaFileObject getJavaFileForOutput(
            final Location location,
            final String className,
            final JavaFileObject.Kind kind,
            final FileObject sibling
        ) throws IOException {
            final JavaFileObject output = super.getJavaFileForOutput(location, className, kind, sibling);
            final Path source = sourcePath(sibling);
            return new CapturingJavaFileObject(output, className, generatedBytes, source, sourceOwnership);
        }

        private Path sourcePath(final FileObject sibling) {
            if (sibling == null || !"file".equalsIgnoreCase(sibling.toUri().getScheme())) {
                return null;
            }
            final Path source = Path.of(sibling.toUri()).toAbsolutePath().normalize();
            return sourceFiles.contains(source) ? source : null;
        }
    }

    private static final class CapturingJavaFileObject extends ForwardingJavaFileObject<JavaFileObject> {
        private final String className;
        private final Map<String, byte[]> generatedBytes;
        private final Path source;
        private final Map<Path, Set<String>> sourceOwnership;

        CapturingJavaFileObject(
            final JavaFileObject output,
            final String className,
            final Map<String, byte[]> generatedBytes,
            final Path source,
            final Map<Path, Set<String>> sourceOwnership
        ) {
            super(output);
            this.className = className;
            this.generatedBytes = generatedBytes;
            this.source = source;
            this.sourceOwnership = sourceOwnership;
        }

        @Override
        public OutputStream openOutputStream() throws IOException {
            final ByteArrayOutputStream captured = new ByteArrayOutputStream();
            return new FilterOutputStream(fileObject.openOutputStream()) {
                @Override
                public void write(final int value) throws IOException {
                    out.write(value);
                    captured.write(value);
                }

                @Override
                public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                    out.write(bytes, offset, length);
                    captured.write(bytes, offset, length);
                }

                @Override
                public void close() throws IOException {
                    super.close();
                    generatedBytes.put(className, captured.toByteArray());
                    if (source != null) {
                        sourceOwnership.get(source).add(className);
                    }
                }
            };
        }
    }
}
