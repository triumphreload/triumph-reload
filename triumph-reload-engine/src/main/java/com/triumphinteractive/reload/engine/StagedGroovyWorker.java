package com.triumphinteractive.reload.engine;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

/**
 * Persistent full-tiering Groovy compiler worker for staged Groovy compiles on the launch
 * classpath and proven Triumph replacement classloaders. In {@code auto} mode, activates only
 * when every AST transform, annotation processor, extension module, and Grails factory on the
 * target loader is certified by {@link GormTransformCertificate}.
 */
final class StagedGroovyWorker implements AutoCloseable {
    private static final int MAGIC = 0x54525731;
    private static final int MAX_COUNT = 65536;
    private static final int MAX_BYTES = 128 * 1024 * 1024;
    private static final System.Logger LOGGER = System.getLogger(StagedGroovyWorker.class.getName());
    private static final boolean GROOVY_COMPILER_PRESENT = isGroovyCompilerPresent();
    private static final String GRAILS_RELOAD_LOADER =
        "com.triumphinteractive.reload.grails.GrailsReloadClassLoader";
    private static final String GRAILS_RESTART_LOADER =
        "com.triumphinteractive.reload.grails.GrailsReloadClassLoader$RestartClassLoader";
    private static final String GRAILS_HIDING_PARENT =
        "com.triumphinteractive.reload.grails.GrailsReloadClassLoader$HidingParent";
    private static final String SPRING_RELOAD_LOADER =
        "com.triumphinteractive.reload.spring.ReloadClassLoader";
    private record JarClassIndex(long size, long lastModifiedMillis, long creationMillis,
                                 Set<String> packages, Set<String> defaultClasses,
                                 List<String> manifestClassPath) { }

    private static final ConcurrentHashMap<Path, JarClassIndex> JAR_CLASS_INDEX_CACHE = new ConcurrentHashMap<>();
    private static final int MAX_LAUNCH_AUDIT_CACHE_ENTRIES = 16;
    private static final Map<LaunchAuditKey, LaunchClasspathAudit> LAUNCH_AUDIT_CACHE =
        new LinkedHashMap<>(MAX_LAUNCH_AUDIT_CACHE_ENTRIES + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<LaunchAuditKey, LaunchClasspathAudit> eldest) {
                return size() > MAX_LAUNCH_AUDIT_CACHE_ENTRIES;
            }
        };
    private final String mode;
    private final Predicate<ClassLoader> autoCertificate;
    private final Object lifecycle = new Object();
    private volatile boolean closed;
    private volatile boolean disabled;
    private Connection connection;

    private static final List<String> DYNAMIC_PROPERTIES = List.of(
        "grails.env",
        "base.dir",
        "file.encoding",
        "user.language",
        "user.country",
        "protectSqlInjectionAttacks",
        "grails.compile.artefacts.closures.convert",
        "grails.compile.artefacts.controllers.static",
        "grails.compile.artefacts.services.static",
        "grails.compile.artefacts.taglibs.static",
        "grails.taglib.warnDeprecatedClosures",
        "grails.gorm.defaultIdType",
        "grails.autoconfigure.exclude.liquibase",
        "grails.isolated.build",
        "grails.version",
        "grails.beans.dsl.dumpdir",
        "groovy.target.indy",
        "groovy.target.bytecode",
        "groovy.source.encoding",
        "groovy.default.scriptExtension",
        "groovy.forin.per.iteration.capture",
        "groovy.target.closure.pack",
        "groovy.target.closure.pack.report",
        "groovy.target.lambda.hoist",
        "groovy.parameters",
        "groovy.preview.features",
        "groovy.attach.groovydoc",
        "groovy.attach.runtime.groovydoc",
        "groovy.compiler.strictNames",
        "groovy.classtag.preemption.disable",
        "groovy.disabled.global.ast.transformations",
        "groovy.resolve.default.package.first",
        "groovy.resolve.default.package.sources",
        "groovy.runtime.package.check",
        "groovy.parser.error.recovery",
        "groovy.parallel.parse",
        "groovy.mem.stub",
        "groovy.frame.computation.max.bytes",
        "groovy.frame.computation.max.operations",
        "groovy.log.classgen",
        "groovy.log.classgen.stacktrace.max.depth",
        "groovy.asttest.enable"
    );

    // Properties read once in Groovy compiler class static initializers (<clinit>) or singleton
    // caches (such as ExtensionMethodCache). If mutated from the JVM's launch-time -D values,
    // a freshly spawned worker would observe different values than already-initialized in-process
    // compiler classes; fall back to in-process compilation instead.
    private static final List<String> STATIC_INIT_PROPERTIES = List.of(
        "groovy.extension.disable",
        "groovy.indy.setproperty",
        "groovy.val.enabled",
        "groovy.enable.parameterized.type.cache",
        "groovy.antlr4.sll.threshold",
        "groovy.antlr4.profile",
        "groovy.antlr4.clear.lexer.dfa.cache",
        "groovy.stc.debug"
    );

    private static final List<String> FORWARDED_PROPERTIES = java.util.stream.Stream
        .concat(DYNAMIC_PROPERTIES.stream(), STATIC_INIT_PROPERTIES.stream())
        .toList();

    private static final Map<String, String> LAUNCH_STATIC_PROPERTIES = parseLaunchStaticProperties();
    private static volatile boolean staticCompilerPropertyDivergedObserved;
    private volatile boolean unlaunchableReported;

    private static Map<String, String> parseLaunchStaticProperties() {
        final Set<String> tracked = Set.copyOf(STATIC_INIT_PROPERTIES);
        final Map<String, String> parsed = new LinkedHashMap<>();
        for (final String arg : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!arg.startsWith("-D")) {
                continue;
            }
            final int eq = arg.indexOf('=');
            final String key = eq >= 0 ? arg.substring(2, eq) : arg.substring(2);
            if (tracked.contains(key)) {
                parsed.put(key, eq >= 0 ? arg.substring(eq + 1) : "");
            }
        }
        return Collections.unmodifiableMap(parsed);
    }

    private record Connection(Process process, DataInputStream responses, DataOutputStream requests, Path root,
                              Path arguments, Map<String, String> properties) { }

    record ClasspathEntry(Path original, Path baseUrlPath, Path real) {
        ClasspathEntry(final Path baseUrlPath, final Path real) {
            this(baseUrlPath, baseUrlPath, real);
        }
    }

    private record JarStamp(Path original, Path baseUrlPath, Path real, long size, long lastModifiedMillis,
                            long creationMillis, boolean hasSymlinkInPath, boolean hasManifestClassPath) { }

    private record ParsedClasspath(List<ClasspathEntry> entries, List<Path> missingPaths) { }

    private record LaunchAuditKey(String rawClasspath, Path publishedReal) { }

    private record LaunchClasspathAudit(
        boolean invalid,
        Set<Path> launchRealSet,
        List<ClasspathEntry> aliasIdentities,
        List<ClasspathEntry> launchDirectories,
        List<JarStamp> jarStamps,
        Set<String> jarPackages,
        Set<String> jarDefaultClasses,
        List<Path> missingPaths
    ) {
        static final LaunchClasspathAudit INVALID = new LaunchClasspathAudit(
            true, Set.of(), List.of(), List.of(), List.of(), Set.of(), Set.of(), List.of());

        boolean isStillValid(final Path publishedReal) {
            if (invalid) {
                return false;
            }
            for (final Path missing : missingPaths) {
                if (Files.exists(missing)) {
                    return false;
                }
            }
            for (final ClasspathEntry alias : aliasIdentities) {
                try {
                    if (!alias.original().toRealPath().equals(alias.real())) {
                        return false;
                    }
                } catch (final IOException unavailable) {
                    return false;
                }
            }
            for (final ClasspathEntry dir : launchDirectories) {
                try {
                    if (!Files.isDirectory(dir.original())
                        || !dir.original().toRealPath().equals(dir.real())
                        || dir.real().equals(publishedReal)) {
                        return false;
                    }
                } catch (final IOException unavailable) {
                    return false;
                }
            }
            for (final JarStamp jar : jarStamps) {
                try {
                    if (jar.hasManifestClassPath()
                        && !jar.original().toFile().getCanonicalFile().toPath().equals(jar.baseUrlPath())) {
                        return false;
                    }
                    final BasicFileAttributes attrs = Files.readAttributes(
                        jar.original(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (jar.hasSymlinkInPath()) {
                        if (!jar.original().toRealPath().equals(jar.real())) {
                            return false;
                        }
                        final BasicFileAttributes targetAttrs = Files.readAttributes(
                            jar.real(), BasicFileAttributes.class);
                        if (!targetAttrs.isRegularFile()
                            || targetAttrs.size() != jar.size()
                            || targetAttrs.lastModifiedTime().toMillis() != jar.lastModifiedMillis()
                            || targetAttrs.creationTime().toMillis() != jar.creationMillis()) {
                            return false;
                        }
                    } else {
                        if (!attrs.isRegularFile()
                            || attrs.size() != jar.size()
                            || attrs.lastModifiedTime().toMillis() != jar.lastModifiedMillis()
                            || attrs.creationTime().toMillis() != jar.creationMillis()) {
                            return false;
                        }
                    }
                } catch (final IOException unavailable) {
                    return false;
                }
            }
            return true;
        }
    }

    StagedGroovyWorker(final String mode) {
        this(mode, loader -> GormTransformCertificate.capture(loader).certified());
    }

    StagedGroovyWorker(final String mode, final Predicate<ClassLoader> autoCertificate) {
        this.mode = normalizeMode(mode);
        this.autoCertificate = autoCertificate;
    }

    static String resolveConfiguredMode() {
        final String primary = System.getProperty("triumph.reload.groovyWorker");
        if (primary != null && !primary.isBlank()) {
            return normalizeMode(primary);
        }
        final String legacy = System.getProperty("triumph.reload.experimentalGroovyWorker");
        if (legacy != null && !legacy.isBlank()) {
            return normalizeMode(legacy);
        }
        return "auto";
    }

    private static String normalizeMode(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "off";
        }
        final String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("auto".equals(normalized) || "enabled".equals(normalized)
            || "verify".equals(normalized) || "off".equals(normalized)) {
            return normalized;
        }
        LOGGER.log(System.Logger.Level.WARNING,
            "Unknown triumph.reload.groovyWorker mode '" + raw + "'; disabling Groovy worker.");
        return "off";
    }

    private static boolean isGroovyCompilerPresent() {
        try {
            Class.forName("org.codehaus.groovy.control.CompilationUnit", false,
                StagedGroovyWorker.class.getClassLoader());
            return true;
        } catch (final ClassNotFoundException | LinkageError unavailable) {
            return false;
        }
    }

    CompilationResult compile(final IncrementalCompiler local, final List<Path> sources, final Path output,
                              final Path published, final ClassLoader loader, final String purpose) throws IOException {
        if (closed) {
            throw new IOException("Compiler worker closed");
        }
        if (staticCompilerPropertiesDiverged()) {
            retire();
            return local.compile(sources, output, published, loader);
        }
        if (disabled || !eligibleForThis(sources, published, output, loader)) {
            return local.compile(sources, output, published, loader);
        }
        return compileRemoteInternal(local, sources, output, published, loader, purpose, "auto".equals(mode));
    }

    CompilationResult compileRemote(final IncrementalCompiler local, final List<Path> sources, final Path output,
                                    final Path published, final ClassLoader loader, final String purpose)
        throws IOException {
        return compileRemoteInternal(local, sources, output, published, loader, purpose, false);
    }

    private CompilationResult compileRemoteInternal(final IncrementalCompiler local, final List<Path> sources,
                                                    final Path output, final Path published, final ClassLoader loader,
                                                    final String purpose, final boolean allowRespawnRetry)
        throws IOException {
        if (staticCompilerPropertiesDiverged()) {
            retire();
            throw new IOException("Groovy static-initialized compiler property changed for " + purpose);
        }
        if (closed || disabled || !eligibleForThis(sources, published, output, loader)) {
            throw new IOException("Groovy worker unavailable for " + purpose);
        }
        final List<Path> normalized = sources.stream().map(path -> path.toAbsolutePath().normalize()).toList();
        synchronized (this) {
            if (closed || disabled) {
                throw new IOException("Groovy worker unavailable for " + purpose);
            }
            final boolean hadConnection = handle() != null;
            try {
                return executeRemoteLocked(local, normalized, output, published, loader, purpose);
            } catch (final IOException firstFailure) {
                if (!allowRespawnRetry || !hadConnection || closed || disabled
                    || Thread.currentThread().isInterrupted()) {
                    throw firstFailure;
                }
                LOGGER.log(System.Logger.Level.WARNING,
                    "Groovy worker disconnected during " + purpose + "; respawning fresh worker once.", firstFailure);
                return executeRemoteLocked(local, normalized, output, published, loader, purpose);
            }
        }
    }

    private CompilationResult executeRemoteLocked(final IncrementalCompiler local, final List<Path> normalized,
                                                  final Path output, final Path published, final ClassLoader loader,
                                                  final String purpose) throws IOException {
        final long start = System.nanoTime();
        FutureTask<CompilationResult> call = null;
        try {
            final Connection active = connect(published.toRealPath());
            call = new FutureTask<>(() -> exchange(active, normalized, output, start));
            Thread.ofVirtual().name("triumph-groovy-io").start(call);
            final CompilationResult remote = call.get(45, TimeUnit.SECONDS);
            if ("verify".equals(mode)) {
                verify(local, normalized, published, loader, remote);
            }
            LOGGER.log(System.Logger.Level.INFO, "Groovy worker pid=" + active.process().pid()
                + " mode=" + mode + " purpose=" + purpose + " sources=" + normalized.size()
                + " success=" + remote.success());
            return remote;
        } catch (IOException | ExecutionException | InterruptedException | TimeoutException | RuntimeException failure) {
            if (call != null) {
                call.cancel(true);
            }
            // Do not retry a partially written batch on the broken pipe.
            retire();
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (!closed) {
                LOGGER.log(System.Logger.Level.WARNING, "Groovy worker rejected: " + failure);
            }
            throw new IOException("Groovy worker failed", failure);
        }
    }

    boolean isConfigured() {
        return !closed && !disabled && isActiveMode(mode);
    }

    boolean enabledFor(final ClassLoader loader, final Path published) {
        return !closed && !disabled && !staticCompilerPropertiesDiverged()
            && workerLoader(mode, loader, published, autoCertificate)
            && launchable(published);
    }

    private boolean eligibleForThis(final List<Path> sources, final Path published, final Path output,
                                    final ClassLoader loader) {
        return eligible(mode, sources, published, output, loader, autoCertificate) && launchable(published);
    }

    private static boolean isActiveMode(final String mode) {
        if ("verify".equals(mode) || "enabled".equals(mode)) {
            return true;
        }
        return "auto".equals(mode) && GROOVY_COMPILER_PRESENT;
    }

    private static boolean isAppClassLoader(final ClassLoader loader) {
        return loader != null
            && loader == ClassLoader.getSystemClassLoader()
            && "jdk.internal.loader.ClassLoaders$AppClassLoader".equals(loader.getClass().getName());
    }

    private static boolean isSupportedReplacementLoader(final ClassLoader loader, final Path published) {
        if (!(loader instanceof URLClassLoader urlLoader) || published == null) {
            return false;
        }
        final String name = loader.getClass().getName();
        if (!GRAILS_RELOAD_LOADER.equals(name)
            && !GRAILS_RESTART_LOADER.equals(name)
            && !SPRING_RELOAD_LOADER.equals(name)) {
            return false;
        }
        ClassLoader parent = loader.getParent();
        if (parent != null && GRAILS_HIDING_PARENT.equals(parent.getClass().getName())) {
            parent = parent.getParent();
        }
        if (!isAppClassLoader(parent)) {
            return false;
        }
        final Path publishedReal;
        try {
            publishedReal = published.toRealPath();
        } catch (final IOException unavailable) {
            return false;
        }
        final LaunchClasspathAudit audit = cachedLaunchAudit(publishedReal);
        if (audit.invalid()) {
            // Wildcard, empty, unreadable, or published-reintroducing classpath cannot be audited.
            return false;
        }
        final Set<String> hiddenPrefixes = extractHiddenPrefixes(loader, name);
        if (hiddenPrefixes == null) {
            return false;
        }
        final Set<Path> launchRealSet = audit.launchRealSet();
        boolean includesPublished = false;
        for (final URL url : urlLoader.getURLs()) {
            if (!"file".equalsIgnoreCase(url.getProtocol())) {
                return false;
            }
            final Path entry;
            try {
                entry = Path.of(url.toURI()).toRealPath();
            } catch (final Exception invalid) {
                return false;
            }
            if (!Files.isDirectory(entry)) {
                return false;
            }
            if (entry.equals(publishedReal)) {
                includesPublished = true;
            } else if (!launchRealSet.contains(entry) || containsAnyClassFile(entry)) {
                return false;
            }
        }
        return includesPublished
            && !hasCompetingClasses(publishedReal, audit, hiddenPrefixes);
    }

    private static Set<String> extractHiddenPrefixes(final ClassLoader loader, final String className) {
        if (SPRING_RELOAD_LOADER.equals(className)) {
            // Spring's ReloadClassLoader falls back to its parent when a class is absent from
            // applicationUrls, so it does not hide non-published parent classes.
            return Set.of();
        }
        try {
            final Object raw = loader.getClass().getMethod("applicationPackagePrefixes").invoke(loader);
            if (!(raw instanceof Set<?> set)) {
                return null;
            }
            final Set<String> prefixes = new LinkedHashSet<>();
            for (final Object item : set) {
                if (!(item instanceof String value)) {
                    return null;
                }
                int end = value.length();
                while (end > 0 && value.charAt(end - 1) == '.') {
                    end--;
                }
                if (end == 0) {
                    return null;
                }
                prefixes.add(value.substring(0, end).replace('.', '/'));
            }
            return Collections.unmodifiableSet(prefixes);
        } catch (final ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean matchesHiddenPrefix(final Set<String> hiddenPrefixes, final String packagePath,
                                               final String classFileName) {
        if (hiddenPrefixes.isEmpty()) {
            return false;
        }
        if (packagePath == null) {
            final String simple = classFileName.substring(0, classFileName.length() - 6);
            return hiddenPrefixes.contains(simple);
        }
        for (final String prefix : hiddenPrefixes) {
            if (packagePath.equals(prefix)
                || packagePath.startsWith(prefix + "/")
                || prefix.startsWith(packagePath + "/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAnyClassFile(final Path directory) {
        final boolean[] found = new boolean[1];
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                    if (!dir.equals(directory) && attrs.isSymbolicLink()) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink()
                        || (attrs.isRegularFile() && file.getFileName().toString().endsWith(".class"))) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(final Path file, final IOException exc) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
            });
            return found[0];
        } catch (final IOException unreadable) {
            return true;
        }
    }

    static boolean hasCompetingLaunchClasspathClasses(final Path publishedReal,
                                                      final List<ClasspathEntry> launchEntries,
                                                      final Set<String> hiddenPrefixes) {
        final LaunchClasspathAudit audit = auditLaunchEntries(publishedReal, launchEntries, List.of());
        return hasCompetingClasses(publishedReal, audit, hiddenPrefixes);
    }

    private static LaunchClasspathAudit cachedLaunchAudit(final Path publishedReal) {
        final String rawClasspath = System.getProperty("java.class.path", "");
        final LaunchAuditKey key = new LaunchAuditKey(rawClasspath, publishedReal);
        final LaunchClasspathAudit cached;
        synchronized (LAUNCH_AUDIT_CACHE) {
            cached = LAUNCH_AUDIT_CACHE.get(key);
        }
        if (cached != null && cached.isStillValid(publishedReal)) {
            return cached;
        }
        final ParsedClasspath parsed = parseLaunchClasspathDetailed(rawClasspath);
        final LaunchClasspathAudit computed = parsed == null
            ? LaunchClasspathAudit.INVALID
            : auditLaunchEntries(publishedReal, parsed.entries(), parsed.missingPaths());
        synchronized (LAUNCH_AUDIT_CACHE) {
            if (computed.invalid()) {
                LAUNCH_AUDIT_CACHE.remove(key);
            } else {
                LAUNCH_AUDIT_CACHE.put(key, computed);
            }
        }
        return computed;
    }

    private static LaunchClasspathAudit auditLaunchEntries(final Path publishedReal,
                                                           final List<ClasspathEntry> launchEntries,
                                                           final List<Path> initialMissing) {
        if (launchEntries == null) {
            return LaunchClasspathAudit.INVALID;
        }
        final Set<Path> launchRealSet = new LinkedHashSet<>();
        final List<ClasspathEntry> aliasIdentities = new ArrayList<>();
        final List<ClasspathEntry> launchDirectories = new ArrayList<>();
        final List<JarStamp> jarStamps = new ArrayList<>();
        final Set<String> jarPackages = new LinkedHashSet<>();
        final Set<String> jarDefaultClasses = new LinkedHashSet<>();
        final List<Path> missingPaths = new ArrayList<>(initialMissing);
        final Deque<ClasspathEntry> queue = new ArrayDeque<>();
        final Set<Path> visitedBaseUrl = new LinkedHashSet<>();
        for (final ClasspathEntry entry : launchEntries) {
            launchRealSet.add(entry.real());
            if (entry.real().equals(publishedReal)) {
                aliasIdentities.add(entry);
            } else if (visitedBaseUrl.add(entry.baseUrlPath())) {
                queue.add(entry);
            } else {
                // Retain duplicate canonical entries (e.g., clean.jar followed by alias.jar -> clean.jar)
                // so retargeting the alias invalidates the cached audit without re-traversing manifests.
                aliasIdentities.add(entry);
            }
        }
        while (!queue.isEmpty()) {
            final ClasspathEntry entry = queue.removeFirst();
            final Path entryReal = entry.real();
            if (Files.isDirectory(entryReal)) {
                launchDirectories.add(entry);
            } else {
                final JarClassIndex index = indexJarClasses(entryReal);
                if (index == null) {
                    // Fail closed if a non-directory classpath entry cannot be audited.
                    return LaunchClasspathAudit.INVALID;
                }
                final boolean hasSymlinkInPath = !entry.original().equals(entryReal)
                    || Files.isSymbolicLink(entry.original());
                jarStamps.add(new JarStamp(entry.original(), entry.baseUrlPath(), entryReal, index.size(),
                    index.lastModifiedMillis(), index.creationMillis(), hasSymlinkInPath,
                    !index.manifestClassPath().isEmpty()));
                jarPackages.addAll(index.packages());
                jarDefaultClasses.addAll(index.defaultClasses());
                // Audit JAR Manifest Class-Path entries recursively against the JDK base URL
                // (canonicalized for direct launch entries, non-canonical for manifest hops).
                if (!index.manifestClassPath().isEmpty()) {
                    final Path jarDir = entry.baseUrlPath().getParent();
                    if (jarDir == null) {
                        return LaunchClasspathAudit.INVALID;
                    }
                    final URI baseUri = jarDir.toUri();
                    for (final String token : index.manifestClassPath()) {
                        final Path candidate;
                        final Path candidateReal;
                        try {
                            final URI targetUri = baseUri.resolve(token);
                            if (!"file".equalsIgnoreCase(targetUri.getScheme())) {
                                return LaunchClasspathAudit.INVALID;
                            }
                            candidate = Path.of(targetUri).toAbsolutePath().normalize();
                            if (!Files.exists(candidate)) {
                                missingPaths.add(candidate);
                                continue;
                            }
                            candidateReal = candidate.toRealPath();
                        } catch (final Exception invalid) {
                            return LaunchClasspathAudit.INVALID;
                        }
                        if (candidateReal.equals(publishedReal)) {
                            return LaunchClasspathAudit.INVALID;
                        }
                        if (visitedBaseUrl.add(candidate)) {
                            if (visitedBaseUrl.size() > 4096) {
                                return LaunchClasspathAudit.INVALID;
                            }
                            queue.add(new ClasspathEntry(candidate, candidate, candidateReal));
                        }
                    }
                }
            }
        }
        return new LaunchClasspathAudit(false, Collections.unmodifiableSet(launchRealSet),
            List.copyOf(aliasIdentities), List.copyOf(launchDirectories), List.copyOf(jarStamps),
            Collections.unmodifiableSet(jarPackages), Collections.unmodifiableSet(jarDefaultClasses),
            List.copyOf(missingPaths));
    }

    private static boolean hasCompetingClasses(final Path publishedReal, final LaunchClasspathAudit audit,
                                               final Set<String> hiddenPrefixes) {
        if (audit.invalid()) {
            return true;
        }
        final Set<String> publishedPackages = new LinkedHashSet<>();
        final Set<String> publishedDefaultClasses = new LinkedHashSet<>();
        final boolean[] failed = new boolean[1];
        try {
            Files.walkFileTree(publishedReal, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                    if (!dir.equals(publishedReal) && attrs.isSymbolicLink()) {
                        failed[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink()) {
                        failed[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isRegularFile() && file.getFileName().toString().endsWith(".class")) {
                        final Path relative = publishedReal.relativize(file);
                        if (relative.getParent() == null) {
                            publishedDefaultClasses.add(relative.getFileName().toString());
                        } else {
                            publishedPackages.add(relative.getParent().toString().replace('\\', '/'));
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(final Path file, final IOException exc) {
                    failed[0] = true;
                    return FileVisitResult.TERMINATE;
                }
            });
            if (failed[0]) {
                return true;
            }
        } catch (final IOException unreadable) {
            return true;
        }
        final boolean hasCompetingTargets = !publishedPackages.isEmpty()
            || !publishedDefaultClasses.isEmpty()
            || !hiddenPrefixes.isEmpty();
        if (!hasCompetingTargets) {
            return false;
        }
        for (final String pkg : publishedPackages) {
            if (audit.jarPackages().contains(pkg)) {
                return true;
            }
        }
        for (final String cls : publishedDefaultClasses) {
            if (audit.jarDefaultClasses().contains(cls)) {
                return true;
            }
        }
        if (!hiddenPrefixes.isEmpty()) {
            for (final String pkg : audit.jarPackages()) {
                if (matchesHiddenPrefix(hiddenPrefixes, pkg, "")) {
                    return true;
                }
            }
            for (final String cls : audit.jarDefaultClasses()) {
                if (matchesHiddenPrefix(hiddenPrefixes, null, cls)) {
                    return true;
                }
            }
        }
        for (final ClasspathEntry dirEntry : audit.launchDirectories()) {
            final Path dir = dirEntry.real();
            final boolean[] conflict = new boolean[1];
            try {
                Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(final Path sub, final BasicFileAttributes attrs) {
                        if (!sub.equals(dir) && attrs.isSymbolicLink()) {
                            conflict[0] = true;
                            return FileVisitResult.TERMINATE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                        if (attrs.isSymbolicLink()) {
                            conflict[0] = true;
                            return FileVisitResult.TERMINATE;
                        }
                        if (!attrs.isRegularFile() || !file.getFileName().toString().endsWith(".class")) {
                            return FileVisitResult.CONTINUE;
                        }
                        final Path relative = dir.relativize(file);
                        final String fileName = relative.getFileName().toString();
                        final boolean hit;
                        if (relative.getParent() == null) {
                            hit = publishedDefaultClasses.contains(fileName)
                                || matchesHiddenPrefix(hiddenPrefixes, null, fileName);
                        } else {
                            final String pkg = relative.getParent().toString().replace('\\', '/');
                            hit = publishedPackages.contains(pkg)
                                || matchesHiddenPrefix(hiddenPrefixes, pkg, fileName);
                        }
                        if (hit) {
                            conflict[0] = true;
                            return FileVisitResult.TERMINATE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(final Path file, final IOException exc) {
                        conflict[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                });
                if (conflict[0]) {
                    return true;
                }
            } catch (final IOException unreadable) {
                return true;
            }
        }
        return false;
    }

    private static JarClassIndex indexJarClasses(final Path jarPath) {
        try {
            final BasicFileAttributes attrs = Files.readAttributes(jarPath, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return null;
            }
            final long size = attrs.size();
            final long mtime = attrs.lastModifiedTime().toMillis();
            final long ctime = attrs.creationTime().toMillis();
            final JarClassIndex cached = JAR_CLASS_INDEX_CACHE.get(jarPath);
            if (cached != null && cached.size() == size && cached.lastModifiedMillis() == mtime
                && cached.creationMillis() == ctime) {
                return cached;
            }
            final Set<String> packages = new LinkedHashSet<>();
            final Set<String> defaultClasses = new LinkedHashSet<>();
            final List<String> manifestClassPath = new ArrayList<>();
            try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
                final Manifest manifest = jar.getManifest();
                if (manifest != null) {
                    final String rawClassPath = manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
                    if (rawClassPath != null && !rawClassPath.isBlank()) {
                        for (final String token : rawClassPath.trim().split("\\s+")) {
                            if (!token.isEmpty()) {
                                manifestClassPath.add(token);
                            }
                        }
                    }
                }
                final var entries = jar.entries();
                while (entries.hasMoreElements()) {
                    final JarEntry jarEntry = entries.nextElement();
                    if (jarEntry.isDirectory()) {
                        continue;
                    }
                    final String name = jarEntry.getName();
                    if (!name.endsWith(".class") || "module-info.class".equals(name)) {
                        continue;
                    }
                    final int slash = name.lastIndexOf('/');
                    if (slash < 0) {
                        defaultClasses.add(name);
                    } else {
                        String pkg = name.substring(0, slash);
                        if (pkg.startsWith("META-INF/versions/")) {
                            final int nextSlash = pkg.indexOf('/', "META-INF/versions/".length());
                            if (nextSlash < 0) {
                                defaultClasses.add(name.substring(slash + 1));
                                continue;
                            }
                            pkg = pkg.substring(nextSlash + 1);
                        }
                        packages.add(pkg);
                    }
                }
            }
            final JarClassIndex computed = new JarClassIndex(size, mtime, ctime,
                Collections.unmodifiableSet(packages), Collections.unmodifiableSet(defaultClasses),
                List.copyOf(manifestClassPath));
            JAR_CLASS_INDEX_CACHE.put(jarPath, computed);
            return computed;
        } catch (final IOException | RuntimeException unreadable) {
            return null;
        }
    }

    static List<ClasspathEntry> parseLaunchClasspath(final String cp) {
        final ParsedClasspath parsed = parseLaunchClasspathDetailed(cp);
        return parsed == null ? null : parsed.entries();
    }

    private static ParsedClasspath parseLaunchClasspathDetailed(final String cp) {
        if (cp == null || cp.isEmpty()) {
            // An empty classpath resolves to the current working directory in the JDK.
            return null;
        }
        final List<ClasspathEntry> paths = new ArrayList<>();
        final List<Path> missing = new ArrayList<>();
        for (final String raw : cp.split(Pattern.quote(File.pathSeparator), -1)) {
            if (raw.isEmpty() || raw.endsWith("*")) {
                return null;
            }
            try {
                final Path p = Path.of(raw);
                if (Files.exists(p)) {
                    // Match JDK URLClassPath.toFileURL exactly: File.getCanonicalFile() determines
                    // the base URL for direct java.class.path entries, original preserves the
                    // un-normalized absolute path (retaining symlink/../ segments) for retarget
                    // revalidation, and toRealPath() provides canonical identity against publishedReal.
                    final Path original = p.toAbsolutePath();
                    final Path canonical = p.toFile().getCanonicalFile().toPath();
                    final Path real = p.toRealPath();
                    paths.add(new ClasspathEntry(original, canonical, real));
                } else {
                    missing.add(p.toAbsolutePath());
                }
            } catch (final Exception invalid) {
                return null;
            }
        }
        return new ParsedClasspath(Collections.unmodifiableList(paths), List.copyOf(missing));
    }

    private static boolean isSafeAppClassLoader(final ClassLoader loader, final Path published) {
        if (!isAppClassLoader(loader)) {
            return false;
        }
        if (published == null || !Files.exists(published)) {
            return true;
        }
        try {
            final Path publishedReal = published.toRealPath();
            return !hasCompetingClasses(publishedReal, cachedLaunchAudit(publishedReal), Set.of());
        } catch (final IOException unavailable) {
            return false;
        }
    }

    private static boolean workerLoader(final String mode, final ClassLoader loader, final Path published,
                                        final Predicate<ClassLoader> autoCertificate) {
        if (!isActiveMode(mode) || loader == null) {
            return false;
        }
        if (!isSafeAppClassLoader(loader, published) && !isSupportedReplacementLoader(loader, published)) {
            return false;
        }
        if ("auto".equals(mode)) {
            // Revalidate transform certification freshly so mutable output descriptors cannot
            // silently introduce unverified transforms after initial certification.
            return autoCertificate != null && autoCertificate.test(loader);
        }
        return true;
    }

    static boolean eligible(final String mode, final List<Path> sources, final Path published,
                            final Path output, final ClassLoader loader) {
        return eligible(mode, sources, published, output, loader,
            target -> GormTransformCertificate.capture(target).certified());
    }

    static boolean eligible(final String mode, final List<Path> sources, final Path published,
                            final Path output, final ClassLoader loader,
                            final Predicate<ClassLoader> autoCertificate) {
        return workerLoader(mode, loader, published, autoCertificate)
            && sources != null && output != null && published != null
            && !sources.isEmpty() && sources.stream().allMatch(path -> path != null
                && path.toString().endsWith(".groovy"))
            && !published.toAbsolutePath().normalize().equals(output.toAbsolutePath().normalize());
    }

    private static void verify(final IncrementalCompiler local, final List<Path> sources, final Path published,
                               final ClassLoader loader, final CompilationResult remote) throws IOException {
        final Path control = Files.createTempDirectory("triumph-groovy-control-");
        try {
            final CompilationResult reference = local.compile(sources, control, published, loader);
            final Map<String, byte[]> expected = reference.classBytes();
            final Map<String, byte[]> actual = remote.classBytes();
            if (reference.success() != remote.success() || !reference.sourceOwnership().equals(remote.sourceOwnership())
                || !expected.keySet().equals(actual.keySet())) {
                throw new IOException("Worker status, generated family or source ownership differs");
            }
            for (final var entry : expected.entrySet()) {
                if (!Arrays.equals(entry.getValue(), actual.get(entry.getKey()))) {
                    throw new IOException("Worker bytes differ for " + entry.getKey());
                }
            }
        } finally {
            try (var paths = Files.walk(control)) {
                for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    static Map<String, String> snapshotCompilerProperties() {
        final Map<String, String> snapshot = new LinkedHashMap<>();
        for (final String key : FORWARDED_PROPERTIES) {
            final String value = System.getProperty(key);
            if (value != null) {
                snapshot.put(key, value);
            }
        }
        return Collections.unmodifiableMap(snapshot);
    }

    static Map<String, String> snapshotStaticCompilerProperties() {
        final Map<String, String> snapshot = new LinkedHashMap<>();
        for (final String key : STATIC_INIT_PROPERTIES) {
            final String value = System.getProperty(key);
            if (value != null) {
                snapshot.put(key, value);
            }
        }
        return Collections.unmodifiableMap(snapshot);
    }

    static boolean staticCompilerPropertiesDiverged() {
        if (staticCompilerPropertyDivergedObserved) {
            return true;
        }
        if (!LAUNCH_STATIC_PROPERTIES.equals(snapshotStaticCompilerProperties())) {
            staticCompilerPropertyDivergedObserved = true;
            return true;
        }
        return false;
    }

    private Connection connect(final Path published) throws IOException {
        synchronized (lifecycle) {
            if (closed || disabled) {
                throw new IOException("Compiler worker closed or disabled");
            }
            if (staticCompilerPropertiesDiverged()) {
                retire();
                throw new IOException("Static-initialized Groovy compiler property changed");
            }
            final Map<String, String> currentProperties = snapshotCompilerProperties();
            if (connection != null && !connection.properties().equals(currentProperties)) {
                retire();
            }
            if (connection == null) {
                connection = launch(published, currentProperties);
            } else if (!published.equals(connection.root())) {
                throw new IOException("Compiler worker classpath changed");
            }
            return connection;
        }
    }

    private static Connection launch(final Path published, final Map<String, String> properties) throws IOException {
        // Never let the persistent system loader cache application classes. IncrementalCompiler
        // adds published as a sibling of the disposable per-compilation loader on every request.
        final String rawClasspath = System.getProperty("java.class.path", "");
        if (rawClasspath.isEmpty()) {
            throw new IOException("Compiler worker requires a non-empty launch classpath");
        }
        final List<String> dependencies = new ArrayList<>();
        for (final String entry : rawClasspath.split(Pattern.quote(File.pathSeparator), -1)) {
            if (entry.isEmpty() || entry.endsWith("*")) {
                throw new IOException("Compiler worker cannot isolate empty or wildcard classpath entry");
            }
            if (!(Files.isDirectory(Path.of(entry)) && Files.isSameFile(Path.of(entry), published))) {
                dependencies.add(entry);
            }
        }
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java").toString());
        command.add("-Xmx768m");
        for (final var entry : properties.entrySet()) {
            command.add("-D" + entry.getKey() + "=" + entry.getValue());
        }
        // The Windows launcher has a command-line limit that a Grails classpath approaches.
        final String classpath = String.join(File.pathSeparator, dependencies);
        final Path arguments = Files.createTempFile("triumph-groovy-", ".args");
        try {
            final Charset charset = launcherCharset();
            command.addAll(List.of("@" + arguments, StagedGroovyWorker.class.getName(),
                published.toString()));
            for (final String argument : command) {
                encode(argument, charset);
            }
            Files.write(arguments, classpathArguments(classpath, charset));
            final Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            return new Connection(process, new DataInputStream(new BufferedInputStream(process.getInputStream())),
                new DataOutputStream(new BufferedOutputStream(process.getOutputStream())), published, arguments, properties);
        } catch (IOException | RuntimeException failure) {
            deleteArguments(arguments);
            throw failure;
        }
    }

    /**
     * Returns the charset the {@code java} launcher uses to decode its arguments and argument files.
     *
     * <p>The launcher decodes both with the platform's native charset, on Windows the ANSI code page.
     * {@code file.encoding} is UTF-8 there and does not describe it.</p>
     */
    static Charset launcherCharset() {
        for (final String property : List.of("sun.jnu.encoding", "native.encoding")) {
            final String name = System.getProperty(property);
            try {
                if (name != null && Charset.isSupported(name)) {
                    return Charset.forName(name);
                }
            } catch (final IllegalArgumentException unusable) {
                // Try the next property.
            }
        }
        return Charset.defaultCharset();
    }

    /**
     * Encodes a launcher argument that the launcher decodes back to the same text.
     *
     * <p>An encoder that reports unmappable characters is not enough. Some code pages map two characters
     * to one byte: windows-31j encodes the yen sign as a backslash, so the launcher would receive another
     * path without any error.</p>
     */
    private static byte[] encode(final String argument, final Charset charset) throws CharacterCodingException {
        final ByteBuffer encoded = charset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(argument));
        final byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        if (!charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().equals(argument)) {
            throw new CharacterCodingException();
        }
        return bytes;
    }

    /**
     * Encodes a quoted {@code -cp} option for a launcher argument file.
     *
     * <p>The launcher unescapes the file byte by byte before decoding it. Escaping the encoded bytes
     * therefore also protects double-byte characters whose second byte is a backslash.</p>
     *
     * @throws CharacterCodingException if the charset cannot represent the classpath
     */
    static byte[] classpathArguments(final String classpath, final Charset charset) throws CharacterCodingException {
        final ByteArrayOutputStream file = new ByteArrayOutputStream(classpath.length() + 64);
        file.writeBytes(encode("-cp \"", charset));
        for (final byte value : encode(classpath, charset)) {
            if (value == '\\' || value == '"') {
                file.write('\\');
            }
            file.write(value);
        }
        file.writeBytes(encode("\"\n", charset));
        return file.toByteArray();
    }

    /** Returns whether the launcher can receive every path and property a worker process needs. */
    static boolean launchable(final Path published, final Charset charset) {
        final List<String> values = new ArrayList<>(snapshotCompilerProperties().values());
        values.add(System.getProperty("java.class.path", ""));
        values.add(System.getProperty("java.home", ""));
        values.add(System.getProperty("java.io.tmpdir", ""));
        values.add(published.toAbsolutePath().toString());
        try {
            // The worker is launched with the resolved path, which a link can take out of the charset.
            values.add(published.toRealPath().toString());
        } catch (final IOException unresolved) {
            // The launch resolves the path again and reports the failure.
        }
        return values.stream().allMatch(value -> isLossless(value, charset));
    }

    private static boolean isLossless(final String value, final Charset charset) {
        try {
            encode(value, charset);
            return true;
        } catch (final CharacterCodingException lossy) {
            return false;
        }
    }

    private boolean launchable(final Path published) {
        final boolean launchable = launchable(published, launcherCharset());
        if (!launchable && !unlaunchableReported) {
            unlaunchableReported = true;
            LOGGER.log(System.Logger.Level.INFO, "Groovy worker disabled: the " + launcherCharset()
                + " launcher charset cannot represent a classpath entry, path, or property. "
                + "Compiling Groovy in the application process.");
        }
        return launchable;
    }

    private static void deleteArguments(final Path arguments) {
        try {
            Files.deleteIfExists(arguments);
        } catch (IOException failure) {
            arguments.toFile().deleteOnExit();
        }
    }

    private static CompilationResult exchange(final Connection active, final List<Path> sources,
                                               final Path output, final long start) throws IOException {
        final var requests = active.requests();
        final var responses = active.responses();
        requests.writeInt(MAGIC);
        requests.writeUTF(output.toAbsolutePath().normalize().toString());
        requests.writeInt(sources.size());
        for (final Path source : sources) {
            requests.writeUTF(source.toAbsolutePath().normalize().toString());
        }
        requests.flush();
        if (responses.readInt() != MAGIC || responses.readLong() != active.process().pid()) {
            throw new IOException("Unexpected compiler worker response");
        }
        deleteArguments(active.arguments());
        final boolean success = responses.readBoolean();
        final List<String> diagnostics = new ArrayList<>();
        for (int i = count(responses); i > 0; i--) {
            diagnostics.add(responses.readUTF());
        }
        final Map<String, byte[]> classes = new LinkedHashMap<>();
        int remaining = MAX_BYTES;
        for (int i = count(responses); i > 0; i--) {
            final String name = responses.readUTF();
            final int length = responses.readInt();
            if (length < 1 || length > remaining || classes.containsKey(name)) {
                throw new IOException("Invalid worker class frame");
            }
            remaining -= length;
            final byte[] bytes = new byte[length];
            responses.readFully(bytes);
            classes.put(name, bytes);
        }
        final Map<Path, Set<String>> ownership = new LinkedHashMap<>();
        for (int i = count(responses); i > 0; i--) {
            final Path source = Path.of(responses.readUTF());
            final Set<String> names = new LinkedHashSet<>();
            for (int j = count(responses); j > 0; j--) {
                final String name = responses.readUTF();
                if (!classes.containsKey(name) || !names.add(name)) {
                    throw new IOException("Invalid worker ownership");
                }
            }
            if (!sources.contains(source) || ownership.put(source, names) != null) {
                throw new IOException("Unknown worker source");
            }
        }
        return new CompilationResult(success, classes, ownership, diagnostics, Duration.ofNanos(System.nanoTime() - start));
    }

    ProcessHandle handle() {
        synchronized (lifecycle) {
            return connection == null ? null : connection.process().toHandle();
        }
    }

    private static int count(final DataInputStream stream) throws IOException {
        final int items = stream.readInt();
        if (items < 0 || items > MAX_COUNT) {
            throw new IOException("Invalid worker item count");
        }
        return items;
    }

    /** Permanently disables the worker for future compiles (routing them in-process) without closing the engine. */
    void disable() {
        synchronized (lifecycle) {
            disabled = true;
        }
        retire();
    }

    @Override
    public void close() {
        synchronized (lifecycle) {
            closed = true;
            disabled = true;
        }
        retire();
    }

    void retire() {
        synchronized (lifecycle) {
            if (connection == null) {
                return;
            }
            final Connection active = connection;
            connection = null;
            boolean interrupted = false;
            try {
                active.process().destroyForcibly();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (active.process().isAlive()) {
                    final long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        LOGGER.log(System.Logger.Level.WARNING, "Groovy worker did not exit: " + active.process().pid());
                        return;
                    }
                    try {
                        active.process().waitFor(left, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException cancelled) {
                        interrupted = true;
                    }
                }
            } finally {
                deleteArguments(active.arguments());
                for (final java.io.Closeable pipe : List.<java.io.Closeable>of(active.requests(), active.responses())) {
                    try {
                        pipe.close();
                    } catch (IOException ignored) {
                        // Process destruction can also close the pipe.
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // Groovy 4, 5, and 6 cache decompiled stubs by URI even when the underlying class file changes.
    // This runs only inside our single-threaded worker, never against the serving application's
    // Groovy caches. Keep immutable dependency JARs warm and reject unknown cache layouts.
    private static void clearDirectoryStubs() throws IOException {
        try {
            final var type = Class.forName("org.codehaus.groovy.ast.decompiled.AsmDecompiler");
            final var field = type.getDeclaredField("stubCache");
            if (!field.trySetAccessible() || !(field.get(null) instanceof Map<?, ?> stubs)) {
                throw new IOException("Unsupported Groovy decompiler cache");
            }
            stubs.keySet().removeIf(key -> !(key instanceof java.net.URI uri)
                || !("jar".equals(uri.getScheme()) || "jrt".equals(uri.getScheme())));
        } catch (ReflectiveOperationException failure) {
            throw new IOException("Cannot invalidate the Groovy decompiler cache", failure);
        }
    }

    public static void main(final String[] args) throws IOException {
        final Path published = Path.of(args[0]);
        // Reserve stdout for framed responses, including when an AST transform prints diagnostics.
        final PrintStream pipe = System.out;
        System.setOut(System.err);
        try (var requests = new DataInputStream(new BufferedInputStream(System.in));
             var responses = new DataOutputStream(new BufferedOutputStream(pipe));
             var compiler = new IncrementalCompiler()) {
            while (true) {
                try {
                    if (requests.readInt() != MAGIC) {
                        throw new IOException("Invalid compiler request");
                    }
                } catch (EOFException closed) {
                    return;
                }
                final Path output = Path.of(requests.readUTF());
                final List<Path> sources = new ArrayList<>();
                for (int i = count(requests); i > 0; i--) {
                    sources.add(Path.of(requests.readUTF()));
                }
                clearDirectoryStubs();
                final CompilationResult result = compiler.compile(
                    sources, output, published, ClassLoader.getSystemClassLoader());
                responses.writeInt(MAGIC);
                responses.writeLong(ProcessHandle.current().pid());
                responses.writeBoolean(result.success());
                responses.writeInt(result.diagnostics().size());
                for (final String text : result.diagnostics()) {
                    responses.writeUTF(text.substring(0, Math.min(20000, text.length())));
                }
                final Map<String, byte[]> classes = result.classBytes();
                responses.writeInt(classes.size());
                for (final var entry : classes.entrySet()) {
                    responses.writeUTF(entry.getKey());
                    responses.writeInt(entry.getValue().length);
                    responses.write(entry.getValue());
                }
                responses.writeInt(result.sourceOwnership().size());
                for (final var entry : result.sourceOwnership().entrySet()) {
                    responses.writeUTF(entry.getKey().toString());
                    responses.writeInt(entry.getValue().size());
                    for (final String name : entry.getValue()) {
                        responses.writeUTF(name);
                    }
                }
                responses.flush();
            }
        }
    }
}
