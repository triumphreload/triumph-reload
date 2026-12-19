package com.triumphinteractive.reload.spring;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.FactoryBeanRegistrySupport;

/** Clears Thymeleaf, FreeMarker, Mustache, and Pebble template caches when those engines are present. */
final class TemplateCacheEvictor {
    private TemplateCacheEvictor() {
    }

    static List<Object> targets(final ConfigurableListableBeanFactory beanFactory) {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<Object> targets = new ArrayList<>();
        for (final String name : beanFactory.getSingletonNames()) {
            final Object bean = beanFactory.getSingleton(name);
            if (bean != null && seen.add(bean) && ownsTemplateCache(bean)) {
                targets.add(bean);
            }
            // A FactoryBean's product (for example FreeMarker's Configuration) is cached outside the singletons.
            final Object product = bean instanceof FactoryBean<?> ? cachedProduct(beanFactory, name) : null;
            if (product != null && seen.add(product) && ownsTemplateCache(product)) {
                targets.add(product);
            }
        }
        return targets;
    }

    /** The already created singleton product of a FactoryBean, without creating one. */
    private static Object cachedProduct(final ConfigurableListableBeanFactory beanFactory, final String name) {
        if (!(beanFactory instanceof FactoryBeanRegistrySupport registry)) {
            return null;
        }
        try {
            final Method getter = FactoryBeanRegistrySupport.class
                .getDeclaredMethod("getCachedObjectForFactoryBean", String.class);
            getter.setAccessible(true);
            return getter.invoke(registry, name);
        } catch (final ReflectiveOperationException | RuntimeException failure) {
            throw new IllegalStateException("Cannot inspect the product of FactoryBean '" + name + "'", failure);
        }
    }

    static void clear(final Object bean) {
        boolean cleared = false;
        if (hasMethod(bean, "clearTemplateCache")) {
            invoke(bean, "clearTemplateCache");
            cleared = true;
        }
        final Object configuration = configuration(bean);
        if (configuration != null && hasMethod(configuration, "clearTemplateCache")) {
            invoke(configuration, "clearTemplateCache");
            cleared = true;
        }
        if (isViewResolver(bean) && hasMethod(bean, "clearCache")) {
            invoke(bean, "clearCache");
            cleared = true;
        }
        final Object pebbleCache = pebbleCache(bean);
        if (pebbleCache != null && hasMethod(pebbleCache, "invalidateAll")) {
            invoke(pebbleCache, "invalidateAll");
            cleared = true;
        }
        if (!cleared) {
            throw new IllegalStateException("Cannot clear template cache on " + bean.getClass().getName());
        }
    }

    private static boolean ownsTemplateCache(final Object bean) {
        if (hasMethod(bean, "clearTemplateCache") || configuration(bean) != null) {
            return true;
        }
        if (isViewResolver(bean) && hasMethod(bean, "clearCache")) {
            return true;
        }
        final Object pebbleCache = pebbleCache(bean);
        return pebbleCache != null && hasMethod(pebbleCache, "invalidateAll");
    }

    private static boolean isViewResolver(final Object bean) {
        return isInstance(bean, "org.springframework.web.servlet.view.AbstractCachingViewResolver");
    }

    private static boolean isInstance(final Object bean, final String type) {
        try {
            return Class.forName(type, false, bean.getClass().getClassLoader()).isInstance(bean);
        } catch (final ClassNotFoundException absent) {
            return false;
        }
    }

    /** Only FreeMarker holders are asked for a configuration; other beans' getters may have side effects. */
    private static Object configuration(final Object bean) {
        for (final String type : List.of("org.springframework.web.servlet.view.freemarker.FreeMarkerConfig",
            "org.springframework.web.reactive.result.view.freemarker.FreeMarkerConfig")) {
            if (!isInstance(bean, type)) {
                continue;
            }
            try {
                // Invoke the public contract, even when a non-public subclass overrides the accessor.
                final Method getter = Class.forName(type, false, bean.getClass().getClassLoader())
                    .getMethod("getConfiguration");
                final Object configuration = getter.invoke(bean);
                return configuration != null && hasMethod(configuration, "clearTemplateCache") ? configuration : null;
            } catch (final ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot inspect FreeMarker configuration on " + bean.getClass().getName(),
                    failure);
            }
        }
        return null;
    }

    private static Object pebbleCache(final Object bean) {
        if (!bean.getClass().getName().toLowerCase(Locale.ROOT).contains("pebble")) {
            return null;
        }
        try {
            return bean.getClass().getMethod("getTemplateCache").invoke(bean);
        } catch (final NoSuchMethodException ignored) {
            return null;
        } catch (final IllegalAccessException | InvocationTargetException failure) {
            throw new IllegalStateException("Cannot inspect Pebble template cache on " + bean.getClass().getName(), failure);
        }
    }

    private static boolean hasMethod(final Object bean, final String name) {
        try {
            bean.getClass().getMethod(name);
            return true;
        } catch (final NoSuchMethodException ignored) {
            return false;
        }
    }

    private static void invoke(final Object bean, final String name) {
        try {
            final Method method = bean.getClass().getMethod(name);
            method.invoke(bean);
        } catch (final NoSuchMethodException | IllegalAccessException | InvocationTargetException failure) {
            throw new IllegalStateException("Cannot clear template cache on " + bean.getClass().getName(), failure);
        }
    }
}
