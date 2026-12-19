package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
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
        super(List.copyOf(Objects.requireNonNull(applicationUrls, "applicationUrls")).toArray(URL[]::new),
            new HidingParent(parent, applicationPackagePrefixes));
        dependencies = parent;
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
        return new RestartClassLoader(applicationUrls, parent, applicationPackagePrefixes);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                // The wrapper still protects callers traversing getParent(). We already made
                // its package decision, so avoid a second lock and lookup for every dependency.
                loaded = isApplicationClass(name) ? findClass(name) : dependencies.loadClass(name);
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    @Override
    public Enumeration<URL> getResources(final String name) throws IOException {
        final Map<String, URL> resources = new LinkedHashMap<>();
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
            final ClassLoader parent,
            final Set<String> applicationPackagePrefixes
        ) {
            super(applicationUrls, parent, applicationPackagePrefixes);
        }
    }

    private static final class HidingParent extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        private final Set<String> applicationPackagePrefixes;

        private HidingParent(final ClassLoader parent, final Set<String> applicationPackagePrefixes) {
            super(Objects.requireNonNull(parent, "parent"));
            this.applicationPackagePrefixes = Objects.requireNonNull(
                applicationPackagePrefixes, "applicationPackagePrefixes").stream()
                .map(GrailsReloadClassLoader::normalizePackagePrefix)
                .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (hiddenApplicationClass(applicationPackagePrefixes, name)) {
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
            return hiddenApplicationClass(
                applicationPackagePrefixes,
                resourceName.substring(0, resourceName.length() - 6).replace('/', '.'));
        }
    }
}
