package com.triumphinteractive.reload.engine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Coordinates access to Grails' loader-scoped AST injector cache during Groovy compilation.
 *
 * <p>Grails caches singleton {@code ClassInjector} instances on
 * {@code GrailsAwareInjectionOperation}. Subclasses of {@code AbstractGrailsArtefactTransformer}
 * record transformed class names in an unsynchronized instance set and skip subsequent compiles of
 * the same class until {@code clearCachedState()} is called. Independent
 * {@link IncrementalCompiler} instances sharing the same Grails defining class therefore serialize
 * on that defining class and clear cached injector state before and after every compile, including
 * failed compiles, without clearing serving-application runtime discovery registries.</p>
 */
final class GrailsCompilerState {
    static final String OPERATION_CLASS_NAME =
        "org.grails.compiler.injection.GrailsAwareInjectionOperation";
    static final String GLOBAL_TRANSFORM_CLASS_NAME =
        "org.grails.compiler.injection.GlobalGrailsClassInjectorTransformation";
    private static final String ABSTRACT_TRANSFORMER_CLASS_NAME =
        "org.grails.compiler.injection.AbstractGrailsArtefactTransformer";
    private static final String DEFAULT_DOMAIN_INJECTOR_CLASS_NAME =
        "org.grails.compiler.injection.DefaultGrailsDomainClassInjector";
    private static final String COMPILATION_UNIT_AWARE_CLASS_NAME =
        "groovy.transform.CompilationUnitAware";
    private static final String COMPILATION_UNIT_CLASS_NAME =
        "org.codehaus.groovy.control.CompilationUnit";
    private static final String CLEAR_CACHED_STATE_METHOD = "clearCachedState";
    private static final String DOMAIN_TO_STRING_CACHE_FIELD = "classesWithInjectedToString";

    private static final GrailsCompilerState NONE = new GrailsCompilerState(null, null, null);

    /**
     * One monitor per defining {@code GrailsAwareInjectionOperation} class so independent compilers
     * and child loaders sharing the same Grails static injector arrays serialize without pinning
     * disposable class loaders.
     */
    private static final ClassValue<Object> LOADER_LOCKS = new ClassValue<>() {
        @Override
        protected Object computeValue(final Class<?> type) {
            return new Object();
        }
    };

    private final Class<?> operationType;
    private final ClassLoader lookupLoader;
    private final Object lock;

    private GrailsCompilerState(
        final Class<?> operationType,
        final ClassLoader lookupLoader,
        final Object lock
    ) {
        this.operationType = operationType;
        this.lookupLoader = lookupLoader;
        this.lock = lock;
    }

    static GrailsCompilerState forLoader(final ClassLoader targetClassLoader) {
        try {
            // Resolve without initializing so lazy injector scanning stays under the loader lock.
            final Class<?> operationType = Class.forName(OPERATION_CLASS_NAME, false, targetClassLoader);
            final ClassLoader definingLoader = operationType.getClassLoader();
            return new GrailsCompilerState(
                operationType,
                definingLoader != null ? definingLoader : targetClassLoader,
                LOADER_LOCKS.get(operationType));
        } catch (final ClassNotFoundException | NoClassDefFoundError unavailable) {
            return NONE;
        }
    }

    Class<?> operationType() {
        return operationType;
    }

    <T> T runSerialized(final CompilationAction<T> action) throws ReflectiveOperationException {
        if (lock == null) {
            return action.run();
        }
        synchronized (lock) {
            return action.run();
        }
    }

    void runWithCleanInjectors(final CompilationStep step) throws ReflectiveOperationException {
        if (operationType == null) {
            step.run();
            return;
        }
        boolean resetBeforeSucceeded = false;
        Throwable primaryFailure = null;
        try {
            resetCachedInjectorState();
            resetBeforeSucceeded = true;
            step.run();
        } catch (final ReflectiveOperationException | RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            if (resetBeforeSucceeded) {
                try {
                    resetCachedInjectorState();
                } catch (final ReflectiveOperationException | RuntimeException | Error cleanupFailure) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(cleanupFailure);
                    } else {
                        throw cleanupFailure;
                    }
                }
            }
        }
    }

    private void resetCachedInjectorState() throws ReflectiveOperationException {
        final Set<Object> injectors = cachedInjectors();
        if (injectors.isEmpty()) {
            return;
        }
        final Class<?> abstractTransformerType = findOptionalClass(ABSTRACT_TRANSFORMER_CLASS_NAME);
        final Method abstractTransformerClearMethod = abstractTransformerType == null
            ? null
            : findAccessibleNoArgMethod(abstractTransformerType, CLEAR_CACHED_STATE_METHOD);
        final Class<?> compilationUnitAwareType = findOptionalClass(COMPILATION_UNIT_AWARE_CLASS_NAME);
        final Method setCompilationUnitMethod = findSetCompilationUnitMethod(compilationUnitAwareType);
        Throwable firstFailure = null;
        for (final Object injector : injectors) {
            try {
                resetInjector(
                    injector,
                    abstractTransformerType,
                    abstractTransformerClearMethod,
                    compilationUnitAwareType,
                    setCompilationUnitMethod);
            } catch (final ReflectiveOperationException | RuntimeException | Error failure) {
                if (firstFailure == null) {
                    firstFailure = failure;
                } else {
                    firstFailure.addSuppressed(failure);
                }
            }
        }
        if (firstFailure instanceof ReflectiveOperationException reflective) {
            throw reflective;
        }
        if (firstFailure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (firstFailure instanceof Error error) {
            throw error;
        }
    }

    private Set<Object> cachedInjectors() throws ReflectiveOperationException {
        final Set<Object> injectors = Collections.newSetFromMap(new IdentityHashMap<>());
        collectInjectors("getClassInjectors", true, injectors);
        collectInjectors("getGlobalClassInjectors", false, injectors);
        return injectors;
    }

    private void collectInjectors(
        final String methodName,
        final boolean required,
        final Set<Object> target
    ) throws ReflectiveOperationException {
        final Method accessor;
        try {
            accessor = operationType.getMethod(methodName);
        } catch (final NoSuchMethodException missing) {
            if (required) {
                throw missing;
            }
            return;
        }
        if (!Modifier.isStatic(accessor.getModifiers())) {
            if (required) {
                throw new NoSuchMethodException(operationType.getName() + "." + methodName + "() is not static");
            }
            return;
        }
        final Object raw = accessor.invoke(null);
        if (raw == null) {
            return;
        }
        if (raw instanceof Object[] array) {
            for (final Object injector : array) {
                if (injector != null) {
                    target.add(injector);
                }
            }
        } else if (raw instanceof Iterable<?> iterable) {
            for (final Object injector : iterable) {
                if (injector != null) {
                    target.add(injector);
                }
            }
        }
    }

    private static void resetInjector(
        final Object injector,
        final Class<?> abstractTransformerType,
        final Method abstractTransformerClearMethod,
        final Class<?> compilationUnitAwareType,
        final Method setCompilationUnitMethod
    ) throws ReflectiveOperationException {
        if (abstractTransformerType != null && abstractTransformerType.isInstance(injector)) {
            if (abstractTransformerClearMethod == null) {
                throw new NoSuchMethodException(
                    abstractTransformerType.getName() + "." + CLEAR_CACHED_STATE_METHOD + "()");
            }
            abstractTransformerClearMethod.invoke(injector);
        } else {
            final Method customClear = findAccessibleNoArgMethod(injector.getClass(), CLEAR_CACHED_STATE_METHOD);
            if (customClear != null) {
                customClear.invoke(injector);
            }
        }
        clearDomainToStringCache(injector);
        clearCompilationUnit(injector, compilationUnitAwareType, setCompilationUnitMethod);
    }

    private static void clearDomainToStringCache(final Object injector) {
        for (Class<?> type = injector.getClass(); type != null; type = type.getSuperclass()) {
            if (!DEFAULT_DOMAIN_INJECTOR_CLASS_NAME.equals(type.getName())) {
                continue;
            }
            try {
                final Field field = type.getDeclaredField(DOMAIN_TO_STRING_CACHE_FIELD);
                field.setAccessible(true);
                if (field.get(injector) instanceof Collection<?> cached) {
                    cached.clear();
                }
            } catch (final ReflectiveOperationException | RuntimeException ignored) {
                // Best-effort cleanup of DefaultGrailsDomainClassInjector's AST ClassNode cache.
            }
            return;
        }
    }

    private static void clearCompilationUnit(
        final Object injector,
        final Class<?> compilationUnitAwareType,
        final Method setCompilationUnitMethod
    ) {
        if (compilationUnitAwareType == null || setCompilationUnitMethod == null
            || !compilationUnitAwareType.isInstance(injector)) {
            return;
        }
        try {
            setCompilationUnitMethod.invoke(injector, new Object[] { null });
        } catch (final ReflectiveOperationException | RuntimeException ignored) {
            // Best-effort release of finished CompilationUnit references held by cached injectors.
        }
    }

    private Class<?> findOptionalClass(final String className) {
        try {
            return Class.forName(className, false, lookupLoader);
        } catch (final ClassNotFoundException | NoClassDefFoundError unavailable) {
            return null;
        }
    }

    private Method findSetCompilationUnitMethod(final Class<?> compilationUnitAwareType) {
        if (compilationUnitAwareType == null) {
            return null;
        }
        final Class<?> compilationUnitType = findOptionalClass(COMPILATION_UNIT_CLASS_NAME);
        if (compilationUnitType == null) {
            return null;
        }
        try {
            final Method method = compilationUnitAwareType.getMethod("setCompilationUnit", compilationUnitType);
            return Modifier.isStatic(method.getModifiers()) ? null : method;
        } catch (final NoSuchMethodException missing) {
            return null;
        }
    }

    private static Method findAccessibleNoArgMethod(final Class<?> type, final String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (Modifier.isPublic(current.getModifiers())) {
                final Method method = findPublicInstanceNoArgMethod(current, name);
                if (method != null) {
                    return method;
                }
            }
            for (final Class<?> iface : current.getInterfaces()) {
                final Method fromInterface = findAccessibleInterfaceNoArgMethod(iface, name);
                if (fromInterface != null) {
                    return fromInterface;
                }
            }
        }
        return null;
    }

    private static Method findAccessibleInterfaceNoArgMethod(final Class<?> iface, final String name) {
        if (Modifier.isPublic(iface.getModifiers())) {
            final Method method = findPublicInstanceNoArgMethod(iface, name);
            if (method != null) {
                return method;
            }
        }
        for (final Class<?> parent : iface.getInterfaces()) {
            final Method fromParent = findAccessibleInterfaceNoArgMethod(parent, name);
            if (fromParent != null) {
                return fromParent;
            }
        }
        return null;
    }

    private static Method findPublicInstanceNoArgMethod(final Class<?> type, final String name) {
        try {
            final Method method = type.getDeclaredMethod(name);
            return Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                ? method
                : null;
        } catch (final NoSuchMethodException missing) {
            return null;
        }
    }

    @FunctionalInterface
    interface CompilationAction<T> {
        T run() throws ReflectiveOperationException;
    }

    @FunctionalInterface
    interface CompilationStep {
        void run() throws ReflectiveOperationException;
    }
}
