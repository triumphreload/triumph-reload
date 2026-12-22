package com.triumphinteractive.reload.engine;

import java.lang.invoke.VarHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Clears the caches of a Spring reloadable or {@link ResourceBundle}-backed message source.
 *
 * <p>Spring Boot auto-configures a {@code ResourceBundleMessageSource}. It has no public cache
 * control, and the JDK keeps a second cache of the same bundles. A request that already read the old
 * file can store it in either cache after a plain clear. Each clear therefore starts a new generation:
 * a fresh delegating class loader, which is part of the JDK cache key, and fresh per-bundle maps. A
 * late lookup stores its result only in the generation it started in.</p>
 *
 * <p>Spring does not expose replacement of its private final custom-locale cache. On supported
 * classpath runtimes this helper performs that replacement reflectively and publishes it with a
 * full memory fence. A runtime that denies reflective access fails the operation; the Java memory
 * model does not guarantee observation of reflective writes to final fields on every JVM.</p>
 */
public final class SpringMessageSourceCacheEvictor {
    private static final String RELOADABLE_MESSAGE_SOURCE =
        "org.springframework.context.support.ReloadableResourceBundleMessageSource";
    private static final String CUSTOM_LOCALE_PROPERTIES = "customLocaleProperties";
    private static final String BUNDLE_MESSAGE_SOURCE =
        "org.springframework.context.support.ResourceBundleMessageSource";
    private static final String BUNDLE_CLASS_LOADER = "bundleClassLoader";
    private static final String BUNDLES = "cachedResourceBundles";
    private static final String BUNDLE_FORMATS = "cachedBundleMessageFormats";

    private SpringMessageSourceCacheEvictor() {
    }

    /**
     * Clears all known caches while remaining compatible with Spring Framework versions before
     * {@code customLocaleProperties} was introduced.
     *
     * @param messageSource a Spring reloadable or bundle message source, or a compatible test double
     */
    public static void clear(final Object messageSource) {
        final Object source = Objects.requireNonNull(messageSource, "messageSource");
        final Class<?> bundleType = bundleMessageSourceType(source);
        if (bundleType != null) {
            // Read everything first, so an inaccessible member leaves every cache as it was.
            bundleCaches(source, bundleType).startGeneration(source);
            return;
        }
        final Field customLocaleCache = findCustomLocaleCache(source.getClass());
        final Object duringClear = replacementCache(source, customLocaleCache);
        final Object afterClear = replacementCache(source, customLocaleCache);
        installReplacementCache(source, customLocaleCache, duringClear);
        try {
            invokeNoArguments(source, "clearCache");
        } catch (final RuntimeException | Error clearFailure) {
            try {
                installReplacementCache(source, customLocaleCache, afterClear);
            } catch (final RuntimeException | Error replacementFailure) {
                clearFailure.addSuppressed(replacementFailure);
            }
            throw clearFailure;
        }
        installReplacementCache(source, customLocaleCache, afterClear);
    }

    /**
     * Returns whether {@link #clear(Object)} can reach every cache of this message source.
     *
     * <p>This proves both reading and writing the private members, by writing back the current values,
     * so a caller can reject an edit before it publishes anything.</p>
     *
     * @param messageSource a Spring message source
     * @return {@code false} when a required member is missing, overridden, or inaccessible
     */
    public static boolean canClear(final Object messageSource) {
        final Object source = Objects.requireNonNull(messageSource, "messageSource");
        final Class<?> bundleType = bundleMessageSourceType(source);
        try {
            if (bundleType != null) {
                bundleCaches(source, bundleType);
                return true;
            }
            source.getClass().getMethod("clearCache");
            final Field customLocaleCache = findCustomLocaleCache(source.getClass());
            if (customLocaleCache != null) {
                replacementCache(source, customLocaleCache);
                customLocaleCache.set(source, customLocaleCache.get(source));
            }
            return true;
        } catch (final ReflectiveOperationException | RuntimeException inaccessible) {
            return false;
        }
    }

    private record BundleCaches(ClassLoader loader, Field loaderField, Field bundlesField, Map<?, ?> formats) {
        private void startGeneration(final Object source) {
            try {
                // The loader comes first. A lookup that sees the new maps must not find old JDK entries.
                final ClassLoader original = loader instanceof GenerationClassLoader previous
                    ? previous.getParent() : loader;
                if (original != null) {
                    loaderField.set(source, new GenerationClassLoader(original));
                    VarHandle.fullFence();
                }
                if (bundlesField.get(source) instanceof GenerationBundles bundles) {
                    bundles.clear();
                } else {
                    bundlesField.set(source, new GenerationBundles());
                    VarHandle.fullFence();
                }
                // Formats are keyed by bundle identity, so an old entry can never serve a new bundle.
                formats.clear();
                if (original != null) {
                    ResourceBundle.clearCache(original);
                    ResourceBundle.clearCache(loader);
                }
            } catch (final IllegalAccessException exception) {
                throw new IllegalStateException("Cannot replace Spring message bundle caches", exception);
            }
        }
    }

    /** Separates the JDK bundle cache entries of one generation. It finds exactly what its parent finds. */
    private static final class GenerationClassLoader extends ClassLoader {
        private GenerationClassLoader(final ClassLoader original) {
            super(original);
        }

        @Override
        public java.io.InputStream getResourceAsStream(final String name) {
            return getParent().getResourceAsStream(name);
        }
    }

    /**
     * Spring's cache of bundles by base name and locale.
     *
     * <p>Spring looks a base name up before loading a bundle and stores the bundle in the map that it
     * found. This class always returns a map, so the store goes to the generation of the lookup, which
     * {@link #clear()} detaches. Only a lookup that began in Spring's original map found nothing and
     * calls {@link #computeIfAbsent}. Its bundle may be old, so it is not kept.</p>
     */
    private static final class GenerationBundles extends ConcurrentHashMap<String, Map<Locale, ResourceBundle>> {
        private static final long serialVersionUID = 1L;

        @Override
        public Map<Locale, ResourceBundle> get(final Object baseName) {
            return super.computeIfAbsent((String) baseName, ignored -> new ConcurrentHashMap<>());
        }

        @Override
        public Map<Locale, ResourceBundle> computeIfAbsent(final String baseName,
            final Function<? super String, ? extends Map<Locale, ResourceBundle>> create) {
            return create.apply(baseName);
        }
    }

    private static Class<?> bundleMessageSourceType(final Object source) {
        Class<?> type = source.getClass();
        while (type != null && !BUNDLE_MESSAGE_SOURCE.equals(type.getName())) {
            type = type.getSuperclass();
        }
        return type;
    }

    private static BundleCaches bundleCaches(final Object source, final Class<?> type) {
        try {
            for (Class<?> subclass = source.getClass(); subclass != type; subclass = subclass.getSuperclass()) {
                for (final Method method : subclass.getDeclaredMethods()) {
                    if (method.getName().equals("getBundleClassLoader") && method.getParameterCount() == 0) {
                        throw new IllegalStateException(subclass.getName() + " chooses its own bundle class loader");
                    }
                }
            }
            final Method loader = type.getDeclaredMethod("getBundleClassLoader");
            if (!loader.trySetAccessible()) {
                throw new IllegalStateException("Cannot access the Spring message bundle class loader");
            }
            final Field loaderField = writableField(source, type, BUNDLE_CLASS_LOADER);
            final Field bundles = writableField(source, type, BUNDLES);
            final Field formats = writableField(source, type, BUNDLE_FORMATS);
            if (!(bundles.get(source) instanceof Map<?, ?>) || !(formats.get(source) instanceof Map<?, ?> formatCache)) {
                throw new IllegalStateException("Unexpected Spring message bundle cache type");
            }
            return new BundleCaches((ClassLoader) loader.invoke(source), loaderField, bundles, formatCache);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot read Spring message bundle caches", exception);
        }
    }

    /** Opens a private member and proves that it can be written, without changing its value. */
    private static Field writableField(final Object source, final Class<?> type, final String name)
        throws ReflectiveOperationException {
        final Field field = type.getDeclaredField(name);
        if (!field.trySetAccessible()) {
            throw new IllegalStateException("Cannot access Spring message bundle member " + name);
        }
        field.set(source, field.get(source));
        return field;
    }

    private static Field findCustomLocaleCache(final Class<?> sourceType) {
        for (Class<?> type = sourceType; type != null; type = type.getSuperclass()) {
            if (!RELOADABLE_MESSAGE_SOURCE.equals(type.getName())) {
                continue;
            }
            try {
                return type.getDeclaredField(CUSTOM_LOCALE_PROPERTIES);
            } catch (final NoSuchFieldException absentBeforeSpringFramework709) {
                return null;
            }
        }
        return null;
    }

    private static Object replacementCache(final Object messageSource, final Field cacheField) {
        if (cacheField == null) {
            return null;
        }
        if (!cacheField.trySetAccessible()) {
            throw new IllegalStateException("Cannot access Spring message-source custom locale cache");
        }
        try {
            final Object cache = cacheField.get(messageSource);
            if (cache == null) {
                throw new IllegalStateException("Spring message-source custom locale cache is null");
            }
            final Object capacity = invokeNoArguments(cache, "capacity");
            final Field generatorField = cache.getClass().getDeclaredField("generator");
            if (!generatorField.trySetAccessible()) {
                throw new IllegalStateException("Cannot access Spring custom-locale cache generator");
            }
            final Object generator = generatorField.get(cache);
            final Constructor<?> constructor = cache.getClass().getConstructor(int.class, Function.class);
            return constructor.newInstance(capacity, generator);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot read Spring message-source custom locale cache", exception);
        }
    }

    private static void installReplacementCache(
        final Object messageSource,
        final Field cacheField,
        final Object replacement
    ) {
        if (cacheField == null) {
            return;
        }
        try {
            cacheField.set(messageSource, replacement);
            VarHandle.fullFence();
        } catch (final IllegalAccessException exception) {
            throw new IllegalStateException("Cannot replace Spring message-source custom locale cache", exception);
        }
    }

    private static Object invokeNoArguments(final Object target, final String methodName) {
        final Method method;
        try {
            method = target.getClass().getMethod(methodName);
        } catch (final NoSuchMethodException exception) {
            throw new IllegalStateException(
                target.getClass().getName() + " has no public " + methodName + "() method", exception);
        }
        if (!method.trySetAccessible()) {
            throw new IllegalStateException("Cannot access " + target.getClass().getName() + '.' + methodName + "()");
        }
        try {
            return method.invoke(target);
        } catch (final IllegalAccessException exception) {
            throw new IllegalStateException(
                "Cannot invoke " + target.getClass().getName() + '.' + methodName + "()", exception);
        } catch (final InvocationTargetException exception) {
            final Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(
                target.getClass().getName() + '.' + methodName + "() failed", cause);
        }
    }
}
