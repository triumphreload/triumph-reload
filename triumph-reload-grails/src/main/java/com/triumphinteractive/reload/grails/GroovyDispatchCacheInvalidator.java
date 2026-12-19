package com.triumphinteractive.reload.grails;

import groovy.lang.GroovyObject;
import groovy.lang.Closure;
import groovy.lang.GroovySystem;
import groovy.lang.MetaClassImpl;
import java.lang.ref.SoftReference;
import java.lang.reflect.Modifier;
import java.util.List;
import org.codehaus.groovy.reflection.CachedClass;
import org.codehaus.groovy.reflection.ClassInfo;
import org.codehaus.groovy.runtime.metaclass.ClosureMetaClass;
import org.codehaus.groovy.util.LazyReference;
import org.codehaus.groovy.vmplugin.v8.IndyInterface;
import org.springframework.util.ReflectionUtils;

final class GroovyDispatchCacheInvalidator {
    private GroovyDispatchCacheInvalidator() { }

    static boolean canInvalidate(final List<Class<?>> types, final Iterable<?> instances) {
        // Clearing a plugin's metaclass discards its dynamic methods. Only a rebuild can reinstall them.
        for (final ClassInfo info : ClassInfo.getAllClassInfo()) {
            final Class<?> cachedType = info.getTheClass();
            if (cachedType != null && types.stream().anyMatch(type -> type.isAssignableFrom(cachedType))
                && !defaultMetaClass(cachedType)) {
                return false;
            }
        }
        for (final Class<?> type : types) {
            if (!defaultMetaClass(type)) {
                return false;
            }
        }
        for (final Object instance : instances) {
            if (instance instanceof GroovyObject groovy && groovy.getMetaClass().getClass() != MetaClassImpl.class) {
                return false;
            }
        }
        return true;
    }

    private static boolean defaultMetaClass(final Class<?> type) {
        final Class<?> metaClassType = GroovySystem.getMetaClassRegistry().getMetaClass(type).getClass();
        return metaClassType == MetaClassImpl.class
            || Closure.class.isAssignableFrom(type) && metaClassType == ClosureMetaClass.class;
    }

    static void invalidate(final List<Class<?>> types, final Iterable<?> instances) {
        ReflectionUtils.clearCache();
        for (final ClassInfo info : ClassInfo.getAllClassInfo()) {
            final Class<?> cachedType = info.getTheClass();
            if (cachedType != null && types.stream().anyMatch(type -> type.isAssignableFrom(cachedType))) {
                clearMembers(info.getCachedClass());
                clearClassicCallSites(cachedType);
                info.setStrongMetaClass(null);
                info.setWeakMetaClass(null);
                info.incVersion();
                GroovySystem.getMetaClassRegistry().removeMetaClass(cachedType);
            }
        }
        for (final Object instance : instances) {
            if (instance instanceof GroovyObject groovy) {
                groovy.setMetaClass(null);
            }
        }
        CallSiteInvalidator.invalidate();
    }

    private static void clearMembers(final CachedClass cached) {
        // Keep ClassInfo identity: generated $staticClassInfo and subclass caches retain this CachedClass.
        for (final String name : List.of("fields", "methods", "constructors")) {
            try {
                final var field = CachedClass.class.getDeclaredField(name);
                field.setAccessible(true);
                ((LazyReference<?>) field.get(cached)).clear();
            } catch (final ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot invalidate Groovy member cache " + name, failure);
            }
        }
    }

    private static void clearClassicCallSites(final Class<?> type) {
        for (final var field : type.getDeclaredFields()) {
            if (field.getName().equals("$callSiteArray") && Modifier.isStatic(field.getModifiers())
                && SoftReference.class.isAssignableFrom(field.getType())) {
                try {
                    field.setAccessible(true);
                    field.set(null, null);
                } catch (final IllegalAccessException failure) {
                    throw new IllegalStateException("Cannot invalidate Groovy call-site array", failure);
                }
            }
        }
    }

    private static final class CallSiteInvalidator extends IndyInterface {
        private static void invalidate() {
            invalidateSwitchPoints();
        }
    }
}
