package com.triumphinteractive.reload.verification.proof;

import com.triumphinteractive.reload.core.ClassShapeReader;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import javax.tools.ToolProvider;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

final class IdeaIncrementalCompiler implements AutoCloseable {
    private static final String DRIVER = """
        import org.codehaus.groovy.control.CompilerConfiguration
        import org.codehaus.groovy.control.customizers.ImportCustomizer
        import org.codehaus.groovy.tools.javac.JavaAwareCompilationUnit
        // Baseline and edit share the compiler libraries. Grails' singleton injectors otherwise
        // remember transformed class names and silently skip members on the second compilation.
        Class injection
        try {
            injection = getClass().classLoader.loadClass('org.grails.compiler.injection.GrailsAwareInjectionOperation')
        } catch (ClassNotFoundException plainGroovy) {
            injection = null
        }
        if (injection != null) {
            def injectors = Collections.newSetFromMap(new IdentityHashMap())
            injectors.addAll(injection.getClassInjectors().toList())
            injectors.addAll(injection.getGlobalClassInjectors().toList())
            injectors.each { injector ->
                if (injector.metaClass.respondsTo(injector, 'clearCachedState')) injector.clearCachedState()
            }
        }
        def config = new CompilerConfiguration()
        config.targetDirectory = destination
        config.classpath = compilePath
        config.targetBytecode = settings.getProperty('target')
        config.parameters = settings.getProperty('parameters').toBoolean()
        config.debug = settings.getProperty('debug').toBoolean()
        config.sourceEncoding = settings.getProperty('encoding')
        settings.stringPropertyNames().findAll { it.startsWith('optimization.') }.each {
            config.optimizationOptions[it.substring('optimization.'.length())] = settings.getProperty(it).toBoolean()
        }
        if (settings.getProperty('configurationScript')) {
            def scriptConfig = new CompilerConfiguration()
            scriptConfig.addCompilationCustomizers(new ImportCustomizer().addStaticStars(
                'org.codehaus.groovy.control.customizers.builder.CompilerCustomizationBuilder'))
            new GroovyShell(parent, new Binding([configuration: config]), scriptConfig)
                .evaluate(new File(settings.getProperty('configurationScript')))
        }
        config.jointCompilationOptions = [stubDir: new File(destination, 'stubs'),
            flags: settings.getProperty('javaArgs', '').readLines().collect { it.substring(1) } as String[],
            namedValues: ['source', settings.getProperty('javaTarget'), 'target', settings.getProperty('javaTarget')] as String[]]
        new GroovyClassLoader(parent, config).withCloseable { loader ->
            def unit = new JavaAwareCompilationUnit(config, loader)
            unit.addSources(sources as File[])
            unit.compile()
        }
        """;
    private final Properties settings;
    private final Path output;
    private final Path resources;
    private final List<Path> sources;
    private final URLClassLoader libraries;
    private final Class<?> bindingType;
    private final Class<?> scriptType;
    private Path work;
    private Map<String, byte[]> shadowBytes;
    private Set<String> changedClasses = Set.of();
    private Set<Path> compiledSources = Set.of();

    IdeaIncrementalCompiler(final Properties settings, final Path output, final Path resources) throws Exception {
        this.settings = settings;
        this.output = output;
        this.resources = resources;
        sources = lines(settings, "sources").stream().map(Path::of).toList();
        final LinkedHashSet<Path> paths = new LinkedHashSet<>();
        for (final String key : List.of("compilerClasspath", "classpath")) {
            for (final String entry : settings.getProperty(key).split(Pattern.quote(File.pathSeparator))) {
                final Path path = Path.of(entry);
                if (Files.isRegularFile(path)) {
                    paths.add(path);
                }
            }
        }
        libraries = new URLClassLoader(urls(paths), ClassLoader.getPlatformClassLoader());
        try {
            bindingType = libraries.loadClass("groovy.lang.Binding");
            final Class<?> shellType = libraries.loadClass("groovy.lang.GroovyShell");
            final Object shell = shellType.getConstructor(ClassLoader.class).newInstance(libraries);
            final Object script = shellType.getMethod("parse", String.class).invoke(shell, DRIVER);
            scriptType = script.getClass();
        } catch (Exception | Error failure) {
            try {
                libraries.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    static IdeaIncrementalCompiler open(final Path file, final Path output, final Path resources) throws Exception {
        final Properties settings = new Properties();
        try (var stream = Files.newInputStream(file)) {
            settings.load(stream);
        }
        return new IdeaIncrementalCompiler(settings, output, resources);
    }

    Set<String> changedClasses() {
        return changedClasses;
    }

    Set<Path> compiledSources() {
        return compiledSources;
    }

    int totalSources() {
        return sources.size();
    }

    String publish(final List<Path> changed) throws Exception {
        changedClasses = Set.of();
        compiledSources = Set.of();
        final List<Path> classSources = changed.stream().filter(IdeaIncrementalCompiler::classSource).toList();
        if (!classSources.isEmpty()) {
            compile(classSources);
        }
        for (final Path source : changed.stream().filter(path -> !classSource(path)).toList()) {
            final Path target = resourceTarget(source);
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return classSources.isEmpty() ? "resource-copied" : "compiled";
    }

    private void compile(final List<Path> changed) throws Exception {
        final Map<String, byte[]> baseline = classes(output);
        final Map<String, Path> ownership = ownership(baseline);
        if (work == null) {
            work = Files.createTempDirectory("comparison-incremental-");
        }
        final Path shadow = work.resolve("classpath");
        final Path stage = work.resolve("output");
        final Set<Path> compiled = new LinkedHashSet<>();
        try {
            // Reuse the private compiler classpath only after a successful batch and only
            // when the real output still matches it. Failure invalidates it until rebuilt.
            final Map<String, byte[]> previous = shadowBytes;
            shadowBytes = null;
            if (previous == null || previous.size() != baseline.size() || baseline.entrySet().stream()
                .anyMatch(entry -> !Arrays.equals(entry.getValue(), previous.get(entry.getKey())))) {
                deleteTree(shadow);
                writeClasses(shadow, baseline);
            }
            final Map<String, byte[]> current = new LinkedHashMap<>(baseline);
            Set<Path> pending = new LinkedHashSet<>(ownership.size() == baseline.size() ? changed : sources);
            while (!pending.isEmpty()) {
                final Set<Path> batch = pending;
                final boolean fullCompilation = batch.containsAll(sources);
                compiled.addAll(batch);
                final Set<String> owned = fullCompilation ? new LinkedHashSet<>(current.keySet())
                    : ownership.entrySet().stream().filter(entry -> batch.contains(entry.getValue()))
                    .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
                for (final String name : owned) {
                    Files.deleteIfExists(classFile(shadow, name));
                }
                deleteTree(stage);
                Files.createDirectories(stage);
                compileBatch(List.copyOf(batch), stage, shadow);
                final Map<String, byte[]> generated = classes(stage);
                final Map<String, Path> generatedOwnership = ownership(generated);
                final Set<String> shapeChanges = new LinkedHashSet<>();
                boolean constantsChanged = false;
                final Set<String> candidates = new LinkedHashSet<>(owned);
                candidates.addAll(generated.keySet());
                for (final String name : candidates) {
                    final byte[] before = current.get(name);
                    final byte[] after = generated.get(name);
                    if (before == null || after == null || !apiShape(before).equals(apiShape(after))) {
                        shapeChanges.add(name);
                    }
                    constantsChanged |= !constants(before, ownership.get(name))
                        .equals(constants(after, generatedOwnership.get(name)));
                }
                pending = fullCompilation ? Set.of()
                    : constantsChanged || generatedOwnership.size() != generated.size()
                        ? new LinkedHashSet<>(sources) : dependents(shapeChanges, current, ownership);
                owned.forEach(current::remove);
                current.putAll(generated);
                owned.forEach(ownership::remove);
                ownership.putAll(generatedOwnership);
                writeClasses(shadow, generated);
            }
            final Set<String> changedNames = new LinkedHashSet<>();
            for (final var entry : current.entrySet()) {
                if (!Arrays.equals(baseline.get(entry.getKey()), entry.getValue())) {
                    changedNames.add(entry.getKey());
                }
            }
            for (final String name : baseline.keySet()) {
                if (!current.containsKey(name)) {
                    Files.deleteIfExists(classFile(output, name));
                }
            }
            final Map<String, byte[]> publication = new LinkedHashMap<>();
            changedNames.forEach(name -> publication.put(name, current.get(name)));
            writeClasses(output, publication);
            shadowBytes = current;
            changedClasses = Set.copyOf(changedNames);
            compiledSources = Set.copyOf(compiled);
            System.out.println("incremental compiled " + compiled.size() + " of " + sources.size()
                + " sources; changed class files=" + changedNames.size());
        } finally {
            deleteTree(stage);
        }
    }

    private void compileBatch(final List<Path> batch, final Path stage, final Path shadow) throws Exception {
        final String classpath = shadow + File.pathSeparator + settings.getProperty("classpath");
        final Map<String, String> previousProperties = new LinkedHashMap<>();
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        try (var parent = new URLClassLoader(urls(List.of(shadow)), libraries)) {
            settings.stringPropertyNames().stream().filter(key -> key.startsWith("system.")).forEach(key -> {
                final String name = key.substring("system.".length());
                previousProperties.put(name, System.getProperty(name));
                System.setProperty(name, settings.getProperty(key));
            });
            Thread.currentThread().setContextClassLoader(parent);
            if (batch.stream().noneMatch(path -> path.toString().endsWith(".groovy"))) {
                final var compiler = ToolProvider.getSystemJavaCompiler();
                try (var manager = compiler.getStandardFileManager(null, null, null)) {
                    final List<String> options = new ArrayList<>();
                    options.addAll(List.of("-classpath", classpath, "-d", stage.toString(),
                        "-sourcepath", "", "-encoding", settings.getProperty("javaEncoding", "UTF-8")));
                    final String debugLevel = settings.getProperty("javaDebugLevel", "");
                    options.add(Boolean.parseBoolean(settings.getProperty("javaDebug", "true"))
                        ? debugLevel.isBlank() ? "-g" : "-g:" + debugLevel : "-g:none");
                    final String release = settings.getProperty("javaRelease", "");
                    if (release.isBlank()) {
                        options.addAll(List.of("-source", settings.getProperty("javaSource", settings.getProperty("javaTarget")),
                            "-target", settings.getProperty("javaTarget")));
                    } else {
                        options.addAll(List.of("--release", release));
                    }
                    options.addAll(lines(settings, "javaArgs"));
                    if (!compiler.getTask(null, manager, null, options, null,
                        manager.getJavaFileObjectsFromPaths(batch)).call()) {
                        throw new IOException("javac failed");
                    }
                }
            } else {
                final Object binding = bindingType.getConstructor(Map.class).newInstance(Map.of(
                    "settings", settings, "destination", stage.toFile(), "compilePath", classpath,
                    "sources", batch.stream().map(Path::toFile).toList(), "parent", parent));
                final Object script = scriptType.getConstructor(bindingType).newInstance(binding);
                try {
                    scriptType.getMethod("run").invoke(script);
                } catch (InvocationTargetException failure) {
                    throw new IOException("Groovy compilation failed: " + failure.getCause(), failure.getCause());
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previousLoader);
            previousProperties.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
    }

    static Set<Path> dependents(final Set<String> changed, final Map<String, byte[]> classes,
                                final Map<String, Path> ownership) throws IOException {
        final Set<String> affectedTypes = new LinkedHashSet<>(changed);
        boolean expanded;
        do {
            expanded = false;
            for (final var entry : classes.entrySet()) {
                final ClassReader reader = new ClassReader(entry.getValue());
                if (reader.getSuperName() != null && affectedTypes.contains(reader.getSuperName().replace('/', '.'))
                    || Arrays.stream(reader.getInterfaces()).anyMatch(name -> affectedTypes.contains(name.replace('/', '.')))) {
                    expanded |= affectedTypes.add(entry.getKey());
                }
            }
        } while (expanded);
        final Set<Path> result = new LinkedHashSet<>();
        for (final var entry : classes.entrySet()) {
            final Set<String> externalChanges = affectedTypes.stream()
                .filter(name -> !java.util.Objects.equals(ownership.get(name), ownership.get(entry.getKey())))
                .collect(java.util.stream.Collectors.toSet());
            if (ownership.containsKey(entry.getKey()) && references(entry.getValue(), externalChanges)) {
                result.add(ownership.get(entry.getKey()));
            }
        }
        return result;
    }

    static com.triumphinteractive.reload.core.ClassShape apiShape(final byte[] bytes) {
        final var shape = ClassShapeReader.read(bytes);
        return new com.triumphinteractive.reload.core.ClassShape(shape.internalName(), shape.superName(),
            shape.interfaces(), shape.accessFlags(),
            shape.fields().stream().filter(field -> (field.accessFlags() & Opcodes.ACC_PRIVATE) == 0).toList(),
            shape.methods().stream().filter(method -> (method.accessFlags() & Opcodes.ACC_PRIVATE) == 0).toList(),
            shape.classAnnotations(), shape.nestHost(), shape.nestMembers(), shape.permittedSubclasses(),
            shape.recordComponents(), shape.declarationMetadata());
    }

    private static Map<String, Object> constants(final byte[] bytes, final Path source) {
        final Map<String, Object> result = new LinkedHashMap<>();
        if (bytes != null) {
            final ClassReader reader = new ClassReader(bytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                private boolean generatedClosure;

                @Override
                public void visitOuterClass(final String owner, final String name, final String descriptor) {
                    generatedClosure = source != null && source.toString().endsWith(".groovy")
                        && name != null && reader.getClassName().startsWith(owner + "$_")
                        && (reader.getAccess() & Opcodes.ACC_FINAL) != 0
                        && "groovy/lang/Closure".equals(reader.getSuperName())
                        && Arrays.asList(reader.getInterfaces()).contains("org/codehaus/groovy/runtime/GeneratedClosure");
                }

                @Override
                public FieldVisitor visitField(final int access, final String name, final String descriptor,
                                               final String signature, final Object value) {
                    // Inserting a closure can renumber its siblings. Their private serialization IDs
                    // are compiler metadata, never constants inlined by an external source. Keep the
                    // classes themselves in normal ownership, API comparison and publication.
                    if (generatedClosure && access == (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)
                        && name.equals("serialVersionUID") && descriptor.equals("J")) {
                        return null;
                    }
                    if ((access & Opcodes.ACC_FINAL) != 0 && value != null) {
                        result.put(name + ":" + descriptor, value);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        return result;
    }

    private static boolean references(final byte[] bytes, final Set<String> names) throws IOException {
        final ClassReader reader = new ClassReader(bytes);
        for (int index = 1; index < reader.getItemCount(); index++) {
            final int offset = reader.getItem(index);
            if (offset > 0 && bytes[offset - 1] == 1) {
                final String value = new DataInputStream(new ByteArrayInputStream(bytes, offset, bytes.length - offset)).readUTF();
                for (final String name : names) {
                    final String internal = name.replace('.', '/');
                    if (value.equals(name) || value.equals(internal)
                        || value.contains("L" + internal + ";") || value.contains("L" + internal + "<")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private Map<String, Path> ownership(final Map<String, byte[]> classes) {
        final Map<String, Path> result = new LinkedHashMap<>();
        classes.forEach((name, bytes) -> new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitSource(final String source, final String debug) {
                final String relative = name.substring(0, Math.max(0, name.lastIndexOf('.') + 1)).replace('.', '/') + source;
                final List<Path> owners = sources.stream().filter(path -> path.toString().replace('\\', '/').endsWith("/" + relative)).toList();
                if (owners.size() == 1) {
                    result.put(name, owners.getFirst());
                }
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES));
        for (final String name : classes.keySet()) {
            if (!result.containsKey(name)) {
                final Set<String> relatives = new LinkedHashSet<>();
                relatives.add(name.replace('.', '/'));
                for (int nested = name.indexOf('$', name.lastIndexOf('.') + 1); nested >= 0;
                     nested = name.indexOf('$', nested + 1)) {
                    relatives.add(name.substring(0, nested).replace('.', '/'));
                }
                final List<Path> owners = sources.stream().filter(path -> {
                    final String normalized = path.toString().replace('\\', '/');
                    return relatives.stream().anyMatch(relative -> normalized.endsWith("/" + relative + ".java")
                        || normalized.endsWith("/" + relative + ".groovy"));
                }).toList();
                if (owners.size() == 1) {
                    result.put(name, owners.getFirst());
                }
            }
        }
        return result;
    }

    private Path resourceTarget(final Path source) {
        final Path views = Path.of(settings.getProperty("views"));
        if (source.startsWith(views)) {
            return resources.resolve("grails-app/views").resolve(views.relativize(source));
        }
        for (final String root : lines(settings, "resourceRoots")) {
            if (source.startsWith(Path.of(root))) {
                return resources.resolve(Path.of(root).relativize(source));
            }
        }
        throw new IllegalArgumentException("No resource root for " + source);
    }

    private static boolean classSource(final Path path) {
        return path.toString().endsWith(".groovy") || path.toString().endsWith(".java");
    }

    private static List<String> lines(final Properties settings, final String key) {
        return settings.getProperty(key, "").lines().filter(line -> !line.isBlank()).toList();
    }

    private static URL[] urls(final Iterable<Path> paths) throws IOException {
        final List<URL> urls = new ArrayList<>();
        for (final Path path : paths) {
            urls.add(path.toUri().toURL());
        }
        return urls.toArray(URL[]::new);
    }

    static Map<String, byte[]> classes(final Path directory) throws IOException {
        final Map<String, byte[]> result = new LinkedHashMap<>();
        if (Files.isDirectory(directory)) {
            try (var files = Files.walk(directory)) {
                for (final Path file : files.filter(path -> path.toString().endsWith(".class")).sorted().toList()) {
                    final byte[] bytes = Files.readAllBytes(file);
                    result.put(new ClassReader(bytes).getClassName().replace('/', '.'), bytes);
                }
            }
        }
        return result;
    }

    private static Path classFile(final Path directory, final String name) {
        return directory.resolve(name.replace('.', '/') + ".class");
    }

    private static void writeClasses(final Path directory, final Map<String, byte[]> classes) throws IOException {
        Files.createDirectories(directory);
        for (final var entry : classes.entrySet()) {
            final Path file = classFile(directory, entry.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue());
        }
    }

    private static void deleteTree(final Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (var paths = Files.walk(directory)) {
                for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    @Override
    public void close() throws IOException {
        try {
            libraries.close();
        } finally {
            if (work != null) {
                deleteTree(work);
            }
        }
    }
}
