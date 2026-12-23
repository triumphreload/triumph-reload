package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A disposable application class loader which resolves application classes before its parent.
 *
 * <p>Parent-last loading is required so a rebuilt context sees newly compiled application
 * classes rather than classes with the same names retained by the warm base loader. Third-party
 * classes continue to come from the parent, preserving their stable identity across rebuilds.</p>
 */
public final class ReloadClassLoader extends URLClassLoader {
    private final Set<String> applicationPackagePrefixes;
    private final AtomicBoolean closed = new AtomicBoolean();
    private int holds;
    private boolean closeRequested;

    /**
     * Creates a loader for application output URLs and package prefixes.
     *
     * @param applicationUrls application output directory URLs
     * @param parent the stable base loader
     * @param applicationPackagePrefixes package prefixes that must resolve parent-last
     */
    public ReloadClassLoader(
            final URL[] applicationUrls,
            final ClassLoader parent,
            final Set<String> applicationPackagePrefixes) {
        super(applicationUrls.clone(), Objects.requireNonNull(parent, "parent"));
        this.applicationPackagePrefixes = Set.copyOf(applicationPackagePrefixes);
    }

    /**
     * Creates a loader using a list of application output URLs.
     *
     * @param applicationUrls application output directory URLs
     * @param parent the stable base loader
     * @param applicationPackagePrefixes package prefixes that must resolve parent-last
     */
    public ReloadClassLoader(
            final List<URL> applicationUrls,
            final ClassLoader parent,
            final Set<String> applicationPackagePrefixes) {
        this(applicationUrls.toArray(URL[]::new), parent, applicationPackagePrefixes);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        ensureOpen();
        synchronized (getClassLoadingLock(name)) {
            Class<?> loadedClass = findLoadedClass(name);
            if (loadedClass == null) {
                loadedClass = isApplicationClass(name) ? findApplicationClass(name) : getParent().loadClass(name);
            }
            if (resolve) {
                resolveClass(loadedClass);
            }
            return loadedClass;
        }
    }

    private Class<?> findApplicationClass(final String name) throws ClassNotFoundException {
        try {
            return findClass(name);
        } catch (final ClassNotFoundException notInApplicationOutput) {
            return getParent().loadClass(name);
        }
    }

    private boolean isApplicationClass(final String name) {
        if (applicationPackagePrefixes.stream().anyMatch(name::startsWith)) {
            return true;
        }
        return findResource(name.replace('.', '/') + ".class") != null;
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("ReloadClassLoader cannot be used after close");
        }
    }

    /** Postpones closing until {@link #releaseHold()}, for a context of this loader that still has to close. */
    void hold() {
        synchronized (closed) {
            holds++;
        }
    }

    /** Ends a {@link #hold()}, and closes the loader when that was requested meanwhile. */
    void releaseHold() throws IOException {
        synchronized (closed) {
            holds--;
            if (holds > 0 || !closeRequested) {
                return;
            }
        }
        close();
    }

    /**
     * Closes this disposable loader, or lets the last {@link #releaseHold()} do it. Callers must not use it any more.
     *
     * @throws IOException if an underlying URL resource cannot be closed
     */
    @Override
    public void close() throws IOException {
        synchronized (closed) {
            closeRequested = true;
            if (holds > 0) {
                return;
            }
        }
        if (closed.compareAndSet(false, true)) {
            super.close();
        }
    }
}
