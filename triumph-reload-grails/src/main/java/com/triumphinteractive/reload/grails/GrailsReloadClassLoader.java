package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Disposable parent-last loader for freshly compiled Grails application classes.
 *
 * <p>A dependency may use the package of the application, for example a plugin jar with
 * {@code com.acme.lib.Shared} next to {@code com.acme.Application}. Such a class comes from the warm parent,
 * but only when its location is outside the application output directories. A deleted application class
 * therefore stays absent.</p>
 *
 * <p>The warm parent is wrapped so already-defined application classes cannot be resolved
 * through {@code getParent()}. GORM Hibernate uses the thread context loader only when its
 * simple name is {@code RestartClassLoader}, otherwise it uses the framework loader that still
 * defines the previous domain {@code Class}. Replacement loaders are therefore that nested type.</p>
 */
public class GrailsReloadClassLoader extends URLClassLoader {
    static {
        ClassLoader.registerAsParallelCapable();
    }

    private final Set<String> applicationPackagePrefixes;
    private final ClassLoader dependencies;
    private final HidingParent visibleParent;
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Creates an application loader over the warm dependency loader.
     *
     * @param applicationUrls application output locations
     * @param parent warm dependency loader
     * @param applicationPackagePrefixes packages resolved parent-last
     */
    public GrailsReloadClassLoader(
        final List<URL> applicationUrls,
        final ClassLoader parent,
        final Set<String> applicationPackagePrefixes
    ) {
        this(applicationUrls, new HidingParent(parent, applicationPackagePrefixes,
            ApplicationOutputs.of(applicationUrls)), applicationPackagePrefixes);
    }

    private GrailsReloadClassLoader(
        final List<URL> applicationUrls,
        final HidingParent visibleParent,
        final Set<String> applicationPackagePrefixes
    ) {
        super(List.copyOf(Objects.requireNonNull(applicationUrls, "applicationUrls")).toArray(URL[]::new),
            visibleParent);
        this.visibleParent = visibleParent;
        dependencies = visibleParent.getParent();
        this.applicationPackagePrefixes = Objects.requireNonNull(
            applicationPackagePrefixes, "applicationPackagePrefixes").stream()
            .map(GrailsReloadClassLoader::normalizePackagePrefix)
            .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Creates the replacement loader GORM Hibernate will accept as its configured class loader.
     */
    public static GrailsReloadClassLoader forReplacement(
        final List<URL> applicationUrls,
        final ClassLoader parent,
        final Set<String> applicationPackagePrefixes
    ) {
        return new RestartClassLoader(applicationUrls,
            new HidingParent(parent, applicationPackagePrefixes, ApplicationOutputs.of(applicationUrls)),
            applicationPackagePrefixes);
    }

    /**
     * Creates the replacement loader for an application with outputs that this loader does not read, such as
     * a directory that no build has created yet.
     *
     * @param applicationUrls application output locations to read
     * @param parent warm dependency loader
     * @param applicationPackagePrefixes packages resolved parent-last
     * @param applicationOutputs every output directory of the application; the parent never supplies a class
     *     from one of them
     */
    static GrailsReloadClassLoader forReplacement(
        final List<URL> applicationUrls,
        final ClassLoader parent,
        final Set<String> applicationPackagePrefixes,
        final Collection<Path> applicationOutputs
    ) {
        return new RestartClassLoader(applicationUrls,
            new HidingParent(parent, applicationPackagePrefixes, new ApplicationOutputs(applicationOutputs)),
            applicationPackagePrefixes);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                // The wrapper still protects callers traversing getParent(). We already made
                // its package decision, so avoid a second lock and lookup for every dependency.
                loaded = isApplicationClass(name) ? loadApplicationClass(name) : dependencies.loadClass(name);
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    private Class<?> loadApplicationClass(final String name) throws ClassNotFoundException {
        try {
            return findClass(name);
        } catch (final ClassNotFoundException missing) {
            if (findResource(classResource(name)) != null) {
                // The application owns the class but it could not be read, so no other copy may replace it.
                throw missing;
            }
            final Class<?> external = visibleParent.loadExternalClass(name);
            if (external == null) {
                throw missing;
            }
            return external;
        }
    }

    @Override
    public URL getResource(final String name) {
        if (hiddenClassResource(applicationPackagePrefixes, name)) {
            // The same order as loadClass, so that metadata readers see the class that is loaded.
            final URL own = findResource(name);
            if (own != null) {
                return own;
            }
        }
        return super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(final String name) throws IOException {
        final Map<String, URL> resources = new LinkedHashMap<>();
        if (hiddenClassResource(applicationPackagePrefixes, name)) {
            final Enumeration<URL> own = findResources(name);
            while (own.hasMoreElements()) {
                final URL resource = own.nextElement();
                resources.putIfAbsent(resource.toExternalForm(), resource);
            }
        }
        final Enumeration<URL> candidates = super.getResources(name);
        while (candidates.hasMoreElements()) {
            final URL resource = candidates.nextElement();
            resources.putIfAbsent(resource.toExternalForm(), resource);
        }
        return Collections.enumeration(resources.values());
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            super.close();
        }
    }

    boolean isClosed() {
        return closed.get();
    }

    /**
     * Returns the normalized package prefixes hidden from the warm parent loader.
     */
    public Set<String> applicationPackagePrefixes() {
        return applicationPackagePrefixes;
    }

    private boolean isApplicationClass(final String name) {
        return hiddenApplicationClass(applicationPackagePrefixes, name);
    }

    private static boolean hiddenApplicationClass(final Set<String> applicationPackagePrefixes, final String name) {
        for (final String prefix : applicationPackagePrefixes) {
            if (name.startsWith(prefix)
                && (name.length() == prefix.length() || name.charAt(prefix.length()) == '.')) {
                return true;
            }
        }
        return false;
    }

    private static boolean hiddenClassResource(final Set<String> applicationPackagePrefixes, final String resourceName) {
        return resourceName != null && resourceName.endsWith(".class") && hiddenApplicationClass(
            applicationPackagePrefixes,
            resourceName.substring(0, resourceName.length() - ".class".length()).replace('/', '.'));
    }

    private static String classResource(final String className) {
        return className.replace('.', '/') + ".class";
    }

    private static String normalizePackagePrefix(final String prefix) {
        final String value = Objects.requireNonNull(prefix, "application package prefix");
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '.') {
            end--;
        }
        if (end == 0) {
            throw new IllegalArgumentException("Application package prefix must not be empty");
        }
        return value.substring(0, end);
    }

    /**
     * GORM {@code HibernateMappingContextConfiguration} copies TCCL into Hibernate
     * {@code AvailableSettings.CLASSLOADERS} only when {@code getSimpleName()} is this name.
     */
    static final class RestartClassLoader extends GrailsReloadClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        private RestartClassLoader(
            final List<URL> applicationUrls,
            final HidingParent visibleParent,
            final Set<String> applicationPackagePrefixes
        ) {
            super(applicationUrls, visibleParent, applicationPackagePrefixes);
        }
    }

    /** Shows the warm parent without the classes that come from an output directory of the application. */
    private static final class HidingParent extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        private final Set<String> applicationPackagePrefixes;
        private final ApplicationOutputs applicationOutputs;

        private HidingParent(
            final ClassLoader parent,
            final Set<String> applicationPackagePrefixes,
            final ApplicationOutputs applicationOutputs
        ) {
            super(Objects.requireNonNull(parent, "parent"));
            this.applicationOutputs = applicationOutputs;
            this.applicationPackagePrefixes = Objects.requireNonNull(
                applicationPackagePrefixes, "applicationPackagePrefixes").stream()
                .map(GrailsReloadClassLoader::normalizePackagePrefix)
                .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (hiddenApplicationClass(applicationPackagePrefixes, name)) {
                final Class<?> external = loadExternalClass(name);
                if (external == null) {
                    throw new ClassNotFoundException(name);
                }
                return external;
            }
            return super.loadClass(name, resolve);
        }

        /** Returns a class of a dependency that shares the application package, or null. */
        private Class<?> loadExternalClass(final String name) {
            if (!applicationOutputs.isExternal(getParent().getResource(classResource(name)))) {
                return null;
            }
            final Class<?> loaded;
            try {
                loaded = getParent().loadClass(name);
            } catch (final ClassNotFoundException missing) {
                return null;
            }
            // The parent may have loaded the class from the application output before its file was deleted. A
            // class that does not say where it came from may be exactly that one, so only a known origin counts.
            final CodeSource source = loaded.getProtectionDomain().getCodeSource();
            return source != null && applicationOutputs.isExternal(source.getLocation()) ? loaded : null;
        }

        @Override
        public URL getResource(final String name) {
            final URL resource = super.getResource(name);
            return hiddenClassResource(applicationPackagePrefixes, name) && !applicationOutputs.isExternal(resource)
                ? null : resource;
        }

        @Override
        public Enumeration<URL> getResources(final String name) throws IOException {
            if (!hiddenClassResource(applicationPackagePrefixes, name)) {
                return super.getResources(name);
            }
            final List<URL> external = new ArrayList<>();
            for (final URL resource : Collections.list(super.getResources(name))) {
                if (applicationOutputs.isExternal(resource)) {
                    external.add(resource);
                }
            }
            return Collections.enumeration(external);
        }
    }
}
