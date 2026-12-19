package com.triumphinteractive.reload.spring;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.BridgeMethodResolver;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.annotation.AbstractNamedValueMethodArgumentResolver;
import org.springframework.web.method.support.HandlerMethodArgumentResolverComposite;
import org.springframework.web.servlet.handler.AbstractHandlerMethodMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import com.triumphinteractive.reload.engine.PostRedefinitionHandler;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

/** Refreshes standard Spring MVC metadata without replacing plain controller singletons. */
public final class SpringMvcRefreshHandler implements PostRedefinitionHandler {
    private final Supplier<? extends ConfigurableApplicationContext> contextSupplier;
    private final Function<Class<?>, Object> metadataReader;
    private Map<Class<?>, Object> metadataBeforeRedefinition;
    static Runnable beforeMappingDiscovery = () -> { };

    public SpringMvcRefreshHandler(final Supplier<? extends ConfigurableApplicationContext> contextSupplier) {
        this(contextSupplier, SpringMvcRefreshHandler::mvcMetadata);
    }

    SpringMvcRefreshHandler(final Supplier<? extends ConfigurableApplicationContext> contextSupplier,
                            final Function<Class<?>, Object> metadataReader) {
        this.contextSupplier = Objects.requireNonNull(contextSupplier, "contextSupplier");
        this.metadataReader = Objects.requireNonNull(metadataReader, "metadataReader");
    }

    /** Reflection-visible metadata that feeds MVC mapping detection and argument resolution. */
    static Object mvcMetadata(final Class<?> type) {
        final List<String> methods = new ArrayList<>();
        for (final Method method : type.getDeclaredMethods()) {
            final Annotation[][] parameters = method.getParameterAnnotations();
            if (method.getDeclaredAnnotations().length == 0
                && Arrays.stream(parameters).allMatch(annotations -> annotations.length == 0)) {
                continue;
            }
            methods.add(method.toGenericString() + Arrays.toString(method.getDeclaredAnnotations())
                + Arrays.deepToString(parameters)
                + Arrays.stream(method.getParameters()).map(Parameter::getName).toList());
        }
        Collections.sort(methods);
        return methods;
    }

    /** Non-MVC applications keep their no-op post-redefinition callback. */
    public static PostRedefinitionHandler optional(
        final Supplier<? extends ConfigurableApplicationContext> contextSupplier
    ) {
        return ClassUtils.isPresent("org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping",
            SpringMvcRefreshHandler.class.getClassLoader()) ? new SpringMvcRefreshHandler(contextSupplier)
            : changed -> PostRedefinitionOutcome.success(Duration.ZERO, "No Spring MVC runtime present.");
    }

    static boolean supports(final ConfigurableApplicationContext context) {
        try {
            final var mappings = context.getBeansOfType(RequestMappingHandlerMapping.class, false, false);
            final var adapters = context.getBeansOfType(RequestMappingHandlerAdapter.class, false, false);
            if (mappings.size() != 1 || adapters.size() != 1) {
                return false;
            }
            for (final var mapping : mappings.values()) {
                if (mapping.getClass() != RequestMappingHandlerMapping.class) {
                    return false;
                }
                registryLock(mapping);
            }
            for (final var adapter : adapters.values()) {
                if (adapter.getClass() != RequestMappingHandlerAdapter.class
                    || adapter.getCustomArgumentResolvers() != null && !adapter.getCustomArgumentResolvers().isEmpty()) {
                    return false;
                }
                adapterCaches(adapter);
            }
            return true;
        } catch (final RuntimeException | LinkageError failure) {
            return false;
        }
    }

    @Override
    public RedefinitionScope beforeRedefinition(final List<Path> changedSources) {
        metadataBeforeRedefinition = null;
        final var context = Objects.requireNonNull(contextSupplier.get(), "active context");
        final Map<String, Class<?>> controllers = changedControllers(context, changedSources);
        if (controllers.isEmpty()) {
            return () -> { };
        }
        try {
            final Map<Class<?>, Object> metadata = new HashMap<>();
            controllers.values().forEach(type -> metadata.put(type, metadataReader.apply(type)));
            metadataBeforeRedefinition = metadata;
        } catch (final RuntimeException | LinkageError unreadable) {
            metadataBeforeRedefinition = null;
        }
        // Unchanged MVC metadata needs no lookup fence; changed metadata fails closed afterwards.
        if (!supports(context)) {
            return () -> { };
        }
        final List<ReentrantReadWriteLock.WriteLock> locks = new ArrayList<>();
        try {
            for (final var mapping : context.getBeansOfType(RequestMappingHandlerMapping.class, false, false).values()) {
                final var lock = registryLock(mapping).writeLock();
                lock.lock();
                locks.add(lock);
            }
            return () -> unlock(locks);
        } catch (final RuntimeException | LinkageError failure) {
            unlock(locks);
            throw failure;
        }
    }

    private static void unlock(final List<ReentrantReadWriteLock.WriteLock> locks) {
        for (int index = locks.size() - 1; index >= 0; index--) {
            locks.get(index).unlock();
        }
    }

    private static Map<String, Class<?>> changedControllers(final ConfigurableApplicationContext context,
                                                           final List<Path> changedSources) {
        final Map<String, Class<?>> controllers = new LinkedHashMap<>();
        for (final String name : context.getBeanFactory().getSingletonNames()) {
            final Object singleton = context.getBeanFactory().getSingleton(name);
            if (singleton != null && !AopUtils.isAopProxy(singleton)
                && singleton.getClass().getDeclaredAnnotation(RestController.class) != null
                && changedSources.stream().anyMatch(path -> path.getFileName().toString()
                    .equals(singleton.getClass().getSimpleName() + ".java"))) {
                controllers.put(name, singleton.getClass());
            }
        }
        return controllers;
    }

    @Override
    public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
        final long started = System.nanoTime();
        final Map<Class<?>, Object> metadataBefore = metadataBeforeRedefinition;
        metadataBeforeRedefinition = null;
        try {
            final var context = Objects.requireNonNull(contextSupplier.get(), "active context");
            final Map<String, Class<?>> controllers = changedControllers(context, changedSources);
            if (controllers.isEmpty()) {
                return PostRedefinitionOutcome.success(Duration.ZERO, "No changed plain MVC controllers.");
            }
            if (metadataUnchanged(metadataBefore, controllers)) {
                ReflectionUtils.clearCache();
                AnnotationUtils.clearCache();
                ResolvableType.clearCache();
                return PostRedefinitionOutcome.success(Duration.ofNanos(System.nanoTime() - started),
                    "Spring MVC metadata unchanged for " + controllers.keySet());
            }
            if (!supports(context)) {
                throw new IllegalStateException("Unsupported Spring MVC mapping or adapter runtime");
            }
            final var mappings = List.copyOf(context.getBeansOfType(RequestMappingHandlerMapping.class).values());
            final List<ReentrantReadWriteLock.WriteLock> locks = new ArrayList<>();
            try {
                // The same reentrant write locks protect Spring's request lookup. Requests cannot
                // observe the intermediate empty or partially registered controller mapping set.
                for (final var mapping : mappings) {
                    final var lock = registryLock(mapping).writeLock();
                    lock.lock();
                    locks.add(lock);
                }
                ReflectionUtils.clearCache();
                AnnotationUtils.clearCache();
                ResolvableType.clearCache();
                for (final var adapter : context.getBeansOfType(RequestMappingHandlerAdapter.class).values()) {
                    for (final Map<?, ?> cache : adapterCaches(adapter)) {
                        cache.keySet().removeIf(key -> controllers.containsValue(key)
                            || key instanceof MethodParameter parameter
                                && controllers.containsValue(parameter.getDeclaringClass()));
                    }
                }
                for (final var mapping : mappings) {
                    replaceMappings(mapping, controllers);
                }
            } finally {
                unlock(locks);
            }
            return PostRedefinitionOutcome.success(Duration.ofNanos(System.nanoTime() - started),
                "Refreshed Spring MVC mappings and argument metadata for " + controllers.keySet());
        } catch (final RuntimeException | LinkageError failure) {
            // The engine treats this failure as terminal after enhanced JVM mutation. Never
            // pretend that restoring a mapping snapshot restores removed methods or field state.
            return PostRedefinitionOutcome.failure(Duration.ofNanos(System.nanoTime() - started), failure.toString());
        }
    }

    private boolean metadataUnchanged(final Map<Class<?>, Object> before, final Map<String, Class<?>> controllers) {
        if (before == null) {
            return false;
        }
        try {
            return controllers.values().stream().allMatch(type ->
                before.containsKey(type) && Objects.equals(before.get(type), metadataReader.apply(type)));
        } catch (final RuntimeException | LinkageError unreadable) {
            return false;
        }
    }

    private static void replaceMappings(final RequestMappingHandlerMapping mapping,
                                        final Map<String, Class<?>> controllers) {
        final Map<RequestMappingInfo, HandlerMethod> old = new LinkedHashMap<>();
        mapping.getHandlerMethods().forEach((info, handler) -> {
            if (controllers.containsKey(handler.getBean()) || controllers.containsValue(handler.getBeanType())) {
                old.put(info, handler);
            }
        });
        old.keySet().forEach(mapping::unregisterMapping);
        try {
            beforeMappingDiscovery.run();
            controllers.keySet().forEach(name -> registerFreshMappings(mapping, name));
        } catch (final RuntimeException | LinkageError failure) {
            mapping.getHandlerMethods().forEach((info, handler) -> {
                if (controllers.containsKey(handler.getBean()) || controllers.containsValue(handler.getBeanType())) {
                    mapping.unregisterMapping(info);
                }
            });
            old.forEach((info, handler) -> mapping.registerMapping(info, handler.getBean(), handler.getMethod()));
            throw failure;
        }
    }

    private static void registerFreshMappings(final RequestMappingHandlerMapping mapping, final String beanName) {
        final Class<?> handlerType = mapping.getApplicationContext().getType(beanName);
        if (handlerType == null) {
            return;
        }
        final Class<?> userType = ClassUtils.getUserClass(handlerType);
        final Method lookup = mappingForMethod();
        selectFreshMethods(userType, method -> invokeMapping(lookup, mapping, method, userType))
            .forEach((method, info) -> mapping.registerMapping(info, beanName, invocable(method, userType)));
    }

    private static Method mappingForMethod() {
        try {
            final Method method = AbstractHandlerMethodMapping.class.getDeclaredMethod(
                "getMappingForMethod", Method.class, Class.class);
            ReflectionUtils.makeAccessible(method);
            return method;
        } catch (final NoSuchMethodException failure) {
            throw new IllegalStateException("Cannot resolve Spring MVC mapping discovery", failure);
        }
    }

    private static RequestMappingInfo invokeMapping(final Method lookup, final RequestMappingHandlerMapping mapping,
                                                    final Method method, final Class<?> userType) {
        try {
            return (RequestMappingInfo) lookup.invoke(mapping, method, userType);
        } catch (final InvocationTargetException failure) {
            final Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        } catch (final IllegalAccessException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Map<Method, RequestMappingInfo> selectFreshMethods(final Class<?> userType,
        final Function<Method, RequestMappingInfo> lookup) {
        final Map<Method, RequestMappingInfo> found = new LinkedHashMap<>();
        final Set<Class<?>> handlerTypes = new LinkedHashSet<>();
        Class<?> specific = null;
        if (!java.lang.reflect.Proxy.isProxyClass(userType)) {
            specific = ClassUtils.getUserClass(userType);
            handlerTypes.add(specific);
        }
        handlerTypes.addAll(ClassUtils.getAllInterfacesForClassAsSet(userType));
        for (final Class<?> handlerType : handlerTypes) {
            final Class<?> target = specific != null ? specific : handlerType;
            walkFreshMethods(handlerType, method -> {
                final Method specificMethod = mostSpecific(method, target);
                final Method resolved = BridgeMethodResolver.findBridgedMethod(specificMethod);
                if (resolved.isBridge() || found.containsKey(resolved)) {
                    return;
                }
                final RequestMappingInfo direct = lookup.apply(resolved);
                final RequestMappingInfo info = direct != null || resolved == specificMethod
                    ? direct : lookup.apply(specificMethod);
                if (info != null) {
                    found.put(resolved, info);
                }
            });
        }
        return found;
    }

    private static void walkFreshMethods(final Class<?> type, final Consumer<Method> consumer) {
        if (type == Object.class) {
            return;
        }
        for (final Method method : freshDeclaredMethods(type)) {
            if (method.isBridge() || method.isSynthetic() || method.getDeclaringClass() == Object.class) {
                continue;
            }
            consumer.accept(method);
        }
        final Class<?> superclass = type.getSuperclass();
        if (superclass != null && superclass != Object.class) {
            walkFreshMethods(superclass, consumer);
        } else if (type.isInterface()) {
            for (final Class<?> superInterface : type.getInterfaces()) {
                walkFreshMethods(superInterface, consumer);
            }
        }
    }

    private static Method[] freshDeclaredMethods(final Class<?> type) {
        final Method[] declared = type.getDeclaredMethods();
        final List<Method> defaults = new ArrayList<>();
        for (final Class<?> iface : type.getInterfaces()) {
            for (final Method method : iface.getMethods()) {
                if (method.isDefault()) {
                    defaults.add(method);
                }
            }
        }
        if (defaults.isEmpty()) {
            return declared;
        }
        final Method[] combined = new Method[declared.length + defaults.size()];
        System.arraycopy(declared, 0, combined, 0, declared.length);
        for (int index = 0; index < defaults.size(); index++) {
            combined[declared.length + index] = defaults.get(index);
        }
        return combined;
    }

    private static Method mostSpecific(final Method method, final Class<?> target) {
        if (target == method.getDeclaringClass() || !overridable(method, target)) {
            return method;
        }
        try {
            if (Modifier.isPublic(method.getModifiers())) {
                return target.getMethod(method.getName(), method.getParameterTypes());
            }
            final Method found = findDeclared(target, method.getName(), method.getParameterTypes());
            return found != null ? found : method;
        } catch (final NoSuchMethodException | SecurityException missing) {
            return method;
        }
    }

    private static Method invocable(final Method method, final Class<?> userType) {
        if (method.getDeclaringClass().isAssignableFrom(userType)) {
            return method;
        }
        if (Modifier.isPublic(method.getModifiers())) {
            try {
                return userType.getMethod(method.getName(), method.getParameterTypes());
            } catch (final NoSuchMethodException failure) {
                throw new IllegalStateException("Handler method is not invocable: " + method, failure);
            }
        }
        final Method found = findDeclared(userType, method.getName(), method.getParameterTypes());
        if (found == null) {
            throw new IllegalStateException("Handler method is not invocable: " + method);
        }
        return found;
    }

    private static Method findDeclared(final Class<?> type, final String name, final Class<?>[] parameters) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            for (final Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(name) && Arrays.equals(method.getParameterTypes(), parameters)) {
                    return method;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static boolean overridable(final Method method, final Class<?> target) {
        if (Modifier.isPrivate(method.getModifiers())) {
            return false;
        }
        if (Modifier.isPublic(method.getModifiers()) || Modifier.isProtected(method.getModifiers())) {
            return true;
        }
        return method.getDeclaringClass().getPackageName().equals(target.getPackageName());
    }

    private static ReentrantReadWriteLock registryLock(final RequestMappingHandlerMapping mapping) {
        final Object registry = field(AbstractHandlerMethodMapping.class, "mappingRegistry", mapping);
        return (ReentrantReadWriteLock) field(registry.getClass(), "readWriteLock", registry);
    }

    private static List<Map<?, ?>> adapterCaches(final RequestMappingHandlerAdapter adapter) {
        final List<Map<?, ?>> caches = new ArrayList<>();
        for (final String name : List.of("sessionAttributesHandlerCache", "initBinderCache", "modelAttributeCache")) {
            caches.add((Map<?, ?>) field(RequestMappingHandlerAdapter.class, name, adapter));
        }
        for (final String name : List.of("argumentResolvers", "initBinderArgumentResolvers")) {
            final Object composite = field(RequestMappingHandlerAdapter.class, name, adapter);
            if (composite != null) {
                caches.add((Map<?, ?>) field(HandlerMethodArgumentResolverComposite.class,
                    "argumentResolverCache", composite));
            }
        }
        if (adapter.getArgumentResolvers() != null) {
            for (final var resolver : adapter.getArgumentResolvers()) {
                if (resolver instanceof AbstractNamedValueMethodArgumentResolver) {
                    caches.add((Map<?, ?>) field(AbstractNamedValueMethodArgumentResolver.class,
                        "namedValueInfoCache", resolver));
                }
            }
        }
        return caches;
    }

    private static Object field(final Class<?> owner, final String name, final Object target) {
        final Field field = Objects.requireNonNull(ReflectionUtils.findField(owner, name), owner.getName() + "." + name);
        ReflectionUtils.makeAccessible(field);
        return Objects.requireNonNull(ReflectionUtils.getField(field, target), name);
    }
}
