package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** Immutable source-watching and compilation configuration for a reload engine. */
public record EngineConfig(
    List<Path> sourceRoots,
    Path outputDirectory,
    Duration pollInterval,
    Duration quietPeriod,
    ClassLoader targetClassLoader,
    EnhancedRedefinitionPolicy enhancedRedefinitionPolicy
) {
    private static final EnhancedRedefinitionPolicy DENY_ALL_POLICY = request -> false;

    /** Creates and validates an engine configuration. */
    public EngineConfig {
        sourceRoots = List.copyOf(Objects.requireNonNull(sourceRoots, "sourceRoots"));
        if (sourceRoots.isEmpty()) {
            throw new IllegalArgumentException("sourceRoots must not be empty");
        }
        if (sourceRoots.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("sourceRoots must not contain null");
        }
        Objects.requireNonNull(outputDirectory, "outputDirectory");
        pollInterval = requirePositive(pollInterval, "pollInterval");
        quietPeriod = requirePositive(quietPeriod, "quietPeriod");
        Objects.requireNonNull(targetClassLoader, "targetClassLoader");
        Objects.requireNonNull(enhancedRedefinitionPolicy, "enhancedRedefinitionPolicy");
    }

    /** Source-compatible constructor that denies enhanced redefinition. */
    public EngineConfig(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Duration pollInterval,
        final Duration quietPeriod,
        final ClassLoader targetClassLoader
    ) {
        this(sourceRoots, outputDirectory, pollInterval, quietPeriod, targetClassLoader, DENY_ALL_POLICY);
    }

    /** Creates a configuration with development-friendly source-watching defaults. */
    public static EngineConfig of(final List<Path> sourceRoots, final Path outputDirectory) {
        return new EngineConfig(
            sourceRoots, outputDirectory, Duration.ofMillis(300), Duration.ofMillis(75),
            ReloadEngine.class.getClassLoader(), DENY_ALL_POLICY);
    }

    /** Creates a configuration whose target loader can follow a rebuilt application context. */
    public static EngineConfig of(
        final List<Path> sourceRoots,
        final Path outputDirectory,
        final Duration pollInterval,
        final Duration quietPeriod,
        final Supplier<ClassLoader> targetClassLoaderSupplier
    ) {
        return new EngineConfig(sourceRoots, outputDirectory, pollInterval, quietPeriod,
            new SupplierBackedClassLoader(targetClassLoaderSupplier), DENY_ALL_POLICY);
    }

    /** Returns a copy whose target loader is resolved dynamically for each reload transaction. */
    public EngineConfig withTargetClassLoaderSupplier(final Supplier<ClassLoader> supplier) {
        return new EngineConfig(sourceRoots, outputDirectory, pollInterval, quietPeriod,
            new SupplierBackedClassLoader(supplier), enhancedRedefinitionPolicy);
    }

    /** Returns a copy using the supplied enhanced-redefinition policy. */
    public EngineConfig withEnhancedRedefinitionPolicy(final EnhancedRedefinitionPolicy policy) {
        return new EngineConfig(sourceRoots, outputDirectory, pollInterval, quietPeriod,
            targetClassLoader, Objects.requireNonNull(policy, "policy"));
    }

    ClassLoader resolveTargetClassLoader() {
        return targetClassLoader instanceof SupplierBackedClassLoader dynamic
            ? dynamic.delegate()
            : targetClassLoader;
    }

    private static Duration requirePositive(final Duration duration, final String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return duration;
    }

    private static final class SupplierBackedClassLoader extends ClassLoader {
        private final Supplier<ClassLoader> supplier;

        private SupplierBackedClassLoader(final Supplier<ClassLoader> supplier) {
            super(null);
            this.supplier = Objects.requireNonNull(supplier, "supplier");
        }

        private ClassLoader delegate() {
            return Objects.requireNonNull(supplier.get(), "targetClassLoaderSupplier returned null");
        }

        @Override
        public Class<?> loadClass(final String name) throws ClassNotFoundException {
            return delegate().loadClass(name);
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            return delegate().loadClass(name);
        }

        @Override
        public URL getResource(final String name) {
            return delegate().getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(final String name) throws IOException {
            return delegate().getResources(name);
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof SupplierBackedClassLoader that && supplier == that.supplier;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(supplier);
        }

        @Override
        public String toString() {
            return "dynamic target class loader";
        }
    }
}
