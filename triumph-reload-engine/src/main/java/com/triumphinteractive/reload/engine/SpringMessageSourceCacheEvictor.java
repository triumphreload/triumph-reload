package com.triumphinteractive.reload.engine;

import java.lang.invoke.VarHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.function.Function;

/**
 * Clears the public and non-JVM-locale caches of a Spring reloadable message source.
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

    private SpringMessageSourceCacheEvictor() {
    }

    /**
     * Clears all known caches while remaining compatible with Spring Framework versions before
     * {@code customLocaleProperties} was introduced.
     *
     * @param messageSource a Spring reloadable message source or compatible test double
     */
    public static void clear(final Object messageSource) {
        final Object source = Objects.requireNonNull(messageSource, "messageSource");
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
