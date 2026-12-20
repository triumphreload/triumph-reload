package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.agent.DefinedClassBytes;
import com.triumphinteractive.reload.agent.RedefinitionService;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.MutablePropertyValues;
import org.springframework.beans.PropertyValue;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanDefinitionHolder;
import org.springframework.beans.factory.config.BeanReference;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.ConstructorArgumentValues;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.config.TypedStringValue;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.AbstractBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.FactoryBeanRegistrySupport;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.expression.Expression;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

final class ControllerRefreshEvidence {
    private static final int DEPENDENCY_BOUND = 64;
    private static final int REF_OTHER = 0;
    private static final int REF_THIS = 1;
    private static final int REF_UNKNOWN = 2;
    private static final int REF_PRIMITIVE = 3;
    private static final int REF_NULL = 4;
    private static final int REF_STRING = 5;
    private static final int PRODUCT_RELATED = 1;
    private static final int PRODUCT_UNRELATED = 2;
    private static final int PRODUCT_UNPROVED = 3;
    private static final String UNRESOLVED = "\0";
    private static final String UNPROVED_CONFIGURED_LIFECYCLE = "\0unproved-lifecycle";
    private static final String BEAN_POST_PROCESSOR =
        "org/springframework/beans/factory/config/BeanPostProcessor";
    private static final String INSTANTIATION_AWARE_PROCESSOR =
        "org/springframework/beans/factory/config/InstantiationAwareBeanPostProcessor";
    private static final String SMART_INSTANTIATION_AWARE_PROCESSOR =
        "org/springframework/beans/factory/config/SmartInstantiationAwareBeanPostProcessor";
    private static final String BEFORE_INIT_DESCRIPTOR =
        "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;";
    private static final String BEFORE_INSTANTIATION_DESCRIPTOR =
        "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;";
    private static final String AFTER_INSTANTIATION_DESCRIPTOR = "(Ljava/lang/Object;Ljava/lang/String;)Z";
    private static final String PROPERTIES_DESCRIPTOR =
        "(Lorg/springframework/beans/PropertyValues;Ljava/lang/Object;Ljava/lang/String;)"
            + "Lorg/springframework/beans/PropertyValues;";
    private static final String CANDIDATE_CONSTRUCTORS_DESCRIPTOR =
        "(Ljava/lang/Class;Ljava/lang/String;)[Ljava/lang/reflect/Constructor;";
    private static final String BEAN_TYPE_DESCRIPTOR =
        "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Class;";
    private static final String MERGED_BEAN_DEFINITION_PROCESSOR =
        "org/springframework/beans/factory/support/MergedBeanDefinitionPostProcessor";
    private static final String MERGED_DEFINITION_DESCRIPTOR =
        "(Lorg/springframework/beans/factory/support/RootBeanDefinition;Ljava/lang/Class;Ljava/lang/String;)V";
    private static final int NOT_BEAN = 0;
    private static final int BEAN = 1;
    private static final int MAYBE_BEAN = 2;
    private static final int NOT_INSTANCE = 3;
    private static final int IS_INSTANCE = 4;
    private static final int COMPONENT_SHIFT = 3;
    private static final int SAFE_COMPONENT = 1;
    private static final int FLOW_LOCALS = 32;
    private static final int FLOW_STACK = 24;
    static String processorReject;
    private static final String[] UNREADABLE_METHOD_NAMES = {UNPROVED_CONFIGURED_LIFECYCLE};
    private static final Set<String> METADATA_GETTERS = Set.of("getDefaultAction", "getNamespace", "getScope");
    private static final Map<String, byte[]> COMPANION_SNAPSHOTS = Collections.synchronizedMap(new LinkedHashMap<>());
    private static final Map<String, byte[]> SUPERCLASS_SNAPSHOTS = Collections.synchronizedMap(new LinkedHashMap<>());
    private static final Map<String, byte[]> INTERFACE_SNAPSHOTS = Collections.synchronizedMap(new LinkedHashMap<>());

    private ControllerRefreshEvidence() {
    }

    static boolean metadataChanged(final Class<?> type, final byte[] previousBytes) {
        if (type == null) {
            return false;
        }
        final ClassBody current = readHierarchy(type);
        if (current == null || current.unreadable) {
            return true;
        }
        if (previousBytes == null) {
            for (final String name : METADATA_GETTERS) {
                if (current.getter(name) != null) {
                    return true;
                }
            }
            return false;
        }
        final ClassBody previous = read(previousBytes, type.getClassLoader());
        if (previous == null || previous.unreadable) {
            return true;
        }
        for (final String name : METADATA_GETTERS) {
            if (getterChanged(type, current, previous, name)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> provedMetadataDependencies(final ClassBody body) {
        final Set<String> names = new LinkedHashSet<>();
        if (body == null || body.unreadable) {
            return names;
        }
        for (final String getter : METADATA_GETTERS) {
            if (body.getter(getter) == null || body.unprovable(getter)) {
                continue;
            }
            final boolean[] unprovable = {false};
            final List<String> dependencies = expand(body.callees(getter), body.callees, unprovable);
            if (unprovable[0] || systemPropertyDependency(body, getter, dependencies)) {
                continue;
            }
            names.addAll(dependencies);
        }
        return names;
    }

    static boolean plainJavaInitializerChanged(
        final Class<?> type,
        final byte[] previousBytes,
        final Set<String> configuredLifecycle
    ) {
        if (type == null || previousBytes == null) {
            return true;
        }
        if (configuredLifecycle != null && configuredLifecycle.contains(UNPROVED_CONFIGURED_LIFECYCLE)) {
            return true;
        }
        final byte[] currentBytes = currentBytes(type);
        if (currentBytes == null) {
            return true;
        }
        final String expectedInternal = type.getName().replace('.', '/');
        if (!constructorDeclarationsEqual(previousBytes, currentBytes, expectedInternal)) {
            return true;
        }
        if (!plainJavaStaticStateUnchanged(previousBytes, currentBytes, expectedInternal)) {
            return true;
        }
        if (!initializerChanged(type, previousBytes, configuredLifecycle)) {
            return false;
        }
        return !plainJavaNonEscapingConstructorUnchanged(type, previousBytes, currentBytes,
            configuredLifecycle == null ? Set.of() : configuredLifecycle);
    }

    static boolean plainJavaExternalCaptureUnproved(
        final Class<?> type,
        final byte[] previousBytes,
        final BeanDefinitionRegistry registry
    ) {
        if (type == null || previousBytes == null || registry == null) {
            return true;
        }
        final byte[] currentBytes = currentBytes(type);
        if (currentBytes == null) {
            return true;
        }
        final String expectedInternal = type.getName().replace('.', '/');
        final Map<String, PlainJavaMethodFingerprint> previousMethods =
            readPlainJavaMethodFingerprints(previousBytes, expectedInternal);
        final Map<String, PlainJavaMethodFingerprint> currentMethods =
            readPlainJavaMethodFingerprints(currentBytes, expectedInternal);
        if (previousMethods == null || currentMethods == null) {
            return true;
        }
        final Set<String> allKeys = new LinkedHashSet<>();
        allKeys.addAll(previousMethods.keySet());
        allKeys.addAll(currentMethods.keySet());
        final Set<String> changedMethodNames = new LinkedHashSet<>();
        for (final String key : allKeys) {
            final PlainJavaMethodFingerprint before = previousMethods.get(key);
            final PlainJavaMethodFingerprint now = currentMethods.get(key);
            if (before != null && now != null && before.equals(now)) {
                continue;
            }
            final int split = key.indexOf('\0');
            if (split <= 0) {
                return true;
            }
            final String name = key.substring(0, split);
            final String descriptor = key.substring(split + 1);
            if (frameworkCallback(type, name, descriptor)) {
                return true;
            }
            changedMethodNames.add(name);
        }
        if (plainJavaBeanDefinitionExpressionUnproved(registry, type)) {
            return true;
        }
        if (plainJavaApplicationFactoriesCapture(type, registry)) {
            return true;
        }
        if (plainJavaOtherApplicationBeansMayCapture(type, registry)) {
            return true;
        }
        if (changedMethodNames.isEmpty()) {
            return false;
        }
        return plainJavaProcessorsCapture(type, changedMethodNames, registry);
    }

    private static boolean hasNonDefaultBeanExpressionResolver(final ConfigurableListableBeanFactory beans) {
        if (!(beans instanceof AbstractBeanFactory factory)) {
            return true;
        }
        final org.springframework.beans.factory.config.BeanExpressionResolver resolver =
            factory.getBeanExpressionResolver();
        if (resolver == null) {
            return false;
        }
        if (resolver.getClass()
            != org.springframework.context.expression.StandardBeanExpressionResolver.class) {
            return true;
        }
        try {
            final java.lang.reflect.Field prefixField =
                org.springframework.context.expression.StandardBeanExpressionResolver.class
                    .getDeclaredField("expressionPrefix");
            prefixField.setAccessible(true);
            final java.lang.reflect.Field suffixField =
                org.springframework.context.expression.StandardBeanExpressionResolver.class
                    .getDeclaredField("expressionSuffix");
            suffixField.setAccessible(true);
            return !"#{" .equals(prefixField.get(resolver)) || !"}".equals(suffixField.get(resolver));
        } catch (final ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return true;
        }
    }

    private static boolean plainJavaBeanDefinitionExpressionUnproved(
        final BeanDefinitionRegistry registry,
        final Class<?> type
    ) {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current != null) {
            if (!(current instanceof BeanDefinitionRegistry definitions)
                || !(current instanceof ConfigurableListableBeanFactory beans)
                || !seen.add(current)
                || examined >= 8) {
                return true;
            }
            examined++;
            if (hasNonDefaultBeanExpressionResolver(beans)) {
                return true;
            }
            final String[] names;
            try {
                names = definitions.getBeanDefinitionNames();
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (names == null) {
                return true;
            }
            final Set<Object> valueSeen = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<Object> embeddedSeen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (final String beanName : names) {
                if (beanName == null) {
                    continue;
                }
                final BeanDefinition definition;
                try {
                    definition = definitions.getBeanDefinition(beanName);
                } catch (final RuntimeException | LinkageError exception) {
                    return true;
                }
                if (definition != null
                    && (definitionValuesUnproved(definition, valueSeen)
                        || definitionEmbeddedValuesResolveToSpel(beans, definition, embeddedSeen,
                            definitionClassIsExcluded(definitions, definition)))
                    && !frameworkPropertyOnlySpelDefinition(beans, definition, type)) {
                    return true;
                }
            }
            if (applicationBeansHaveSpelValueAnnotations(definitions, beans, type.getClassLoader())) {
                return true;
            }
            current = current instanceof HierarchicalBeanFactory hierarchy
                ? hierarchy.getParentBeanFactory() : null;
        }
        return false;
    }

    private static boolean applicationBeansHaveSpelValueAnnotations(
        final BeanDefinitionRegistry definitions,
        final ConfigurableListableBeanFactory beans,
        final ClassLoader loader
    ) {
        final Set<Class<?>> checkedClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        final String[] singletonNames;
        try {
            singletonNames = beans.getSingletonNames();
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
        if (singletonNames == null) {
            return true;
        }
        for (final String name : singletonNames) {
            if (name == null) {
                continue;
            }
            final Object singleton;
            try {
                singleton = beans.getSingleton(name);
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (singleton == null) {
                continue;
            }
            final Class<?> userClass = org.springframework.util.ClassUtils.getUserClass(
                AopUtils.getTargetClass(singleton));
            if (excludedRuntimeOrLibraryClass(userClass) || !checkedClasses.add(userClass)) {
                continue;
            }
            if (loadedClassHasSpelValueAnnotation(beans, userClass)) {
                return true;
            }
        }
        final List<NamedBeanDefinition> allDefinitions = collectDefinitionsWithNested(definitions);
        if (allDefinitions == null) {
            return true;
        }
        for (final NamedBeanDefinition entry : allDefinitions) {
            final ResolvedFactoryDef factoryDef = resolveInheritedFactoryDef(definitions, entry.definition());
            if (factoryDef == null) {
                return true;
            }
            final String resolvedClass = factoryDef.className();
            if (classHasSpelValueAnnotation(beans, resolvedClass, factoryDef.beanClass(), loader, checkedClasses)) {
                return true;
            }
            if (presentText(factoryDef.factoryMethodName())
                && !definitionClassIsExcluded(definitions, entry.definition())) {
                final Set<String> productClasses = factoryMethodProductReturnClasses(
                    definitions, beans, factoryDef, loader);
                if (productClasses == null) {
                    return true;
                }
                for (final String productClass : productClasses) {
                    if (classHasSpelValueAnnotation(beans, productClass, null, loader, checkedClasses)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean classHasSpelValueAnnotation(
        final ConfigurableListableBeanFactory beans,
        final String className,
        final Class<?> beanClass,
        final ClassLoader loader,
        final Set<Class<?>> checkedClasses
    ) {
        if (!presentText(className) || excludedRuntimeOrLibraryName(className)
            || (beanClass != null && checkedClasses.contains(beanClass))) {
            return false;
        }
        try {
            // Resolve aliases on the injection point itself, without initializing or creating the bean.
            // The subsequent bytecode checks must see the same class as the owning bean factory.
            final Class<?> visible = Class.forName(className, false, loader);
            final Class<?> actual = beanClass != null ? beanClass
                : Class.forName(className, false, beans.getBeanClassLoader());
            return actual != visible || (checkedClasses.add(actual) && loadedClassHasSpelValueAnnotation(beans, actual));
        } catch (final ClassNotFoundException | RuntimeException | LinkageError exception) {
            return true;
        }
    }

    private record NamedBeanDefinition(String beanName, BeanDefinition definition) {
    }

    private static List<NamedBeanDefinition> collectDefinitionsWithNested(final BeanDefinitionRegistry definitions) {
        final String[] beanNames;
        try {
            beanNames = definitions.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
        if (beanNames == null) {
            return null;
        }
        final List<NamedBeanDefinition> collected = new ArrayList<>();
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final String beanName : beanNames) {
            if (beanName == null) {
                continue;
            }
            final BeanDefinition definition;
            try {
                definition = definitions.getBeanDefinition(beanName);
                if (definition == null) {
                    continue;
                }
                if (!definition.isAbstract()) {
                    collected.add(new NamedBeanDefinition(beanName, definition));
                }
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (!collectNestedDefinitionsFromDefinition(definition, collected, seen)) {
                return null;
            }
        }
        return collected;
    }

    private static boolean collectNestedDefinitionsFromDefinition(
        final BeanDefinition definition,
        final List<NamedBeanDefinition> out,
        final Set<Object> seen
    ) {
        if (!seen.add(definition)) {
            return true;
        }
        try {
            final MutablePropertyValues properties = definition.getPropertyValues();
            if (properties != null) {
                for (final PropertyValue property : properties.getPropertyValueList()) {
                    if (property != null && !collectNestedDefinitionsFromValue(property.getValue(), out, seen)) {
                        return false;
                    }
                }
            }
            final ConstructorArgumentValues arguments = definition.getConstructorArgumentValues();
            if (arguments != null && !arguments.isEmpty()) {
                final List<ConstructorArgumentValues.ValueHolder> holders =
                    new ArrayList<>(arguments.getGenericArgumentValues());
                holders.addAll(arguments.getIndexedArgumentValues().values());
                for (final ConstructorArgumentValues.ValueHolder holder : holders) {
                    if (holder != null && !collectNestedDefinitionsFromValue(holder.getValue(), out, seen)) {
                        return false;
                    }
                }
            }
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        return true;
    }

    private static boolean collectNestedDefinitionsFromValue(
        final Object value,
        final List<NamedBeanDefinition> out,
        final Set<Object> seen
    ) {
        if (value == null || value instanceof BeanReference || value instanceof String
            || value instanceof TypedStringValue || value instanceof Expression) {
            return true;
        }
        if (value instanceof BeanDefinition nested) {
            try {
                if (!nested.isAbstract()) {
                    out.add(new NamedBeanDefinition(null, nested));
                }
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            return collectNestedDefinitionsFromDefinition(nested, out, seen);
        }
        if (value instanceof BeanDefinitionHolder holder) {
            final BeanDefinition nested = holder.getBeanDefinition();
            if (nested != null) {
                try {
                    if (!nested.isAbstract()) {
                        out.add(new NamedBeanDefinition(null, nested));
                    }
                } catch (final RuntimeException | LinkageError exception) {
                    return false;
                }
                return collectNestedDefinitionsFromDefinition(nested, out, seen);
            }
            return true;
        }
        if (value instanceof PropertyValue property) {
            return collectNestedDefinitionsFromValue(property.getValue(), out, seen);
        }
        if (value instanceof ConstructorArgumentValues.ValueHolder holder) {
            return collectNestedDefinitionsFromValue(holder.getValue(), out, seen);
        }
        if (value instanceof Map<?, ?> map) {
            if (!seen.add(map)) {
                return true;
            }
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                if (!collectNestedDefinitionsFromValue(entry.getKey(), out, seen)
                    || !collectNestedDefinitionsFromValue(entry.getValue(), out, seen)) {
                    return false;
                }
            }
            return true;
        }
        if (value instanceof Iterable<?> items) {
            if (!seen.add(value)) {
                return true;
            }
            for (final Object item : items) {
                if (!collectNestedDefinitionsFromValue(item, out, seen)) {
                    return false;
                }
            }
            return true;
        }
        if (value.getClass().isArray()) {
            if (!seen.add(value)) {
                return true;
            }
            final int length = Array.getLength(value);
            for (int index = 0; index < length; index++) {
                if (!collectNestedDefinitionsFromValue(Array.get(value, index), out, seen)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String resolveInheritedBeanClassName(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root
    ) {
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            final boolean[] failed = {false};
            final String localClass = readBeanClassName(current, failed);
            if (failed[0]) {
                return null;
            }
            if (presentText(localClass)) {
                return localClass;
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (!presentText(parentName) || !seenParents.add(parentName)) {
                return null;
            }
            current = registeredDefinition(registry, parentName);
        }
        return null;
    }

    private static boolean loadedClassHasSpelValueAnnotation(
        final ConfigurableListableBeanFactory beans,
        final Class<?> start
    ) {
        final ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(start);
        while (!pending.isEmpty()) {
            final Class<?> current = pending.removeFirst();
            if (excludedName(current.getName()) || !seen.add(current)) {
                continue;
            }
            if (seen.size() > 32) {
                return true;
            }
            try {
                for (final java.lang.reflect.Field field : current.getDeclaredFields()) {
                    if (annotatedElementHasSpelValue(beans, field)) {
                        return true;
                    }
                }
                for (final java.lang.reflect.Constructor<?> ctor : current.getDeclaredConstructors()) {
                    if (annotatedElementHasSpelValue(beans, ctor)) {
                        return true;
                    }
                    for (final java.lang.reflect.Parameter param : ctor.getParameters()) {
                        if (annotatedElementHasSpelValue(beans, param)) {
                            return true;
                        }
                    }
                }
                for (final java.lang.reflect.Method method : current.getDeclaredMethods()) {
                    if (annotatedElementHasSpelValue(beans, method)) {
                        return true;
                    }
                    for (final java.lang.reflect.Parameter param : method.getParameters()) {
                        if (annotatedElementHasSpelValue(beans, param)) {
                            return true;
                        }
                    }
                }
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (current.getSuperclass() != null) {
                pending.add(current.getSuperclass());
            }
            Collections.addAll(pending, current.getInterfaces());
        }
        return false;
    }

    private static boolean annotatedElementHasSpelValue(
        final ConfigurableListableBeanFactory beans,
        final java.lang.reflect.AnnotatedElement element
    ) {
        return MergedAnnotations.from(element).stream(org.springframework.beans.factory.annotation.Value.class)
            .anyMatch(value -> textContainsDirectOrResolvedSpel(beans, value.getString("value")));
    }

    private static boolean textContainsDirectOrResolvedSpel(
        final ConfigurableListableBeanFactory beans,
        final String raw,
        final boolean allowUnresolvablePlaceholder
    ) {
        if (raw == null) {
            return false;
        }
        if (spelText(raw)) {
            return true;
        }
        if (raw.contains("${")) {
            final Object envObj = liveSingletonInHierarchy(beans, "environment");
            if (envObj instanceof org.springframework.core.env.Environment env) {
                try {
                    final String envResolved = env.resolvePlaceholders(raw);
                    if (envResolved != null && spelText(envResolved)) {
                        return true;
                    }
                } catch (final RuntimeException | LinkageError exception) {
                    return true;
                }
            }
        }
        // Spring applies embedded value resolvers to literal @Value tokens as well as placeholders.
        if (raw.contains("${") || (!allowUnresolvablePlaceholder && beans.hasEmbeddedValueResolver())) {
            try {
                final String resolved = beans.resolveEmbeddedValue(raw);
                if (resolved != null && spelText(resolved)) {
                    return true;
                }
            } catch (final IllegalArgumentException unresolvable) {
                if (!allowUnresolvablePlaceholder) {
                    return true;
                }
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
        }
        return false;
    }

    private static boolean textContainsDirectOrResolvedSpel(
        final ConfigurableListableBeanFactory beans,
        final String raw
    ) {
        return textContainsDirectOrResolvedSpel(beans, raw, false);
    }

    private static boolean definitionEmbeddedValuesResolveToSpel(
        final ConfigurableListableBeanFactory beans,
        final BeanDefinition definition,
        final Set<Object> seen,
        final boolean frameworkDefinition
    ) {
        if (!seen.add(definition)) {
            return false;
        }
        try {
            final MutablePropertyValues properties = definition.getPropertyValues();
            if (properties != null) {
                for (final PropertyValue property : properties.getPropertyValueList()) {
                    if (property != null
                        && valueResolvesToSpel(beans, property.getValue(), seen, frameworkDefinition)) {
                        return true;
                    }
                }
            }
            final ConstructorArgumentValues arguments = definition.getConstructorArgumentValues();
            if (arguments != null && !arguments.isEmpty()) {
                final List<ConstructorArgumentValues.ValueHolder> holders =
                    new ArrayList<>(arguments.getGenericArgumentValues());
                holders.addAll(arguments.getIndexedArgumentValues().values());
                for (final ConstructorArgumentValues.ValueHolder holder : holders) {
                    if (holder != null
                        && valueResolvesToSpel(beans, holder.getValue(), seen, frameworkDefinition)) {
                        return true;
                    }
                }
            }
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
        return false;
    }

    private static boolean valueResolvesToSpel(
        final ConfigurableListableBeanFactory beans,
        final Object value,
        final Set<Object> seen,
        final boolean frameworkDefinition
    ) {
        if (value == null) {
            return false;
        }
        if (value instanceof BeanReference reference) {
            return textContainsDirectOrResolvedSpel(beans, reference.getBeanName(), frameworkDefinition);
        }
        if (value instanceof Expression) {
            return true;
        }
        if (value instanceof String text) {
            return textContainsDirectOrResolvedSpel(beans, text, frameworkDefinition);
        }
        if (value instanceof TypedStringValue typed) {
            return textContainsDirectOrResolvedSpel(beans, typed.getValue(), frameworkDefinition);
        }
        if (value instanceof PropertyValue property) {
            return valueResolvesToSpel(beans, property.getValue(), seen, frameworkDefinition);
        }
        if (value instanceof ConstructorArgumentValues.ValueHolder holder) {
            return valueResolvesToSpel(beans, holder.getValue(), seen, frameworkDefinition);
        }
        if (value instanceof BeanDefinition nested) {
            return definitionEmbeddedValuesResolveToSpel(beans, nested, seen, frameworkDefinition);
        }
        if (value instanceof BeanDefinitionHolder holder) {
            return holder.getBeanDefinition() != null
                && valueResolvesToSpel(beans, holder.getBeanDefinition(), seen, frameworkDefinition);
        }
        if (value instanceof Map<?, ?> map) {
            if (!seen.add(map)) {
                return false;
            }
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                if (valueResolvesToSpel(beans, entry.getKey(), seen, frameworkDefinition)
                    || valueResolvesToSpel(beans, entry.getValue(), seen, frameworkDefinition)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Iterable<?> items) {
            if (!seen.add(value)) {
                return false;
            }
            for (final Object item : items) {
                if (valueResolvesToSpel(beans, item, seen, frameworkDefinition)) {
                    return true;
                }
            }
            return false;
        }
        if (value.getClass().isArray()) {
            if (!seen.add(value)) {
                return false;
            }
            final int length = Array.getLength(value);
            for (int index = 0; index < length; index++) {
                if (valueResolvesToSpel(beans, Array.get(value, index), seen, frameworkDefinition)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean frameworkPropertyOnlySpelDefinition(
        final ConfigurableListableBeanFactory beans,
        final BeanDefinition definition,
        final Class<?> type
    ) {
        final String beanClass;
        try {
            beanClass = definition.getBeanClassName();
            if (!"org.grails.datastore.gorm.bootstrap.support.InstanceFactoryBean".equals(beanClass)) {
                return false;
            }
            final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            final MutablePropertyValues properties = definition.getPropertyValues();
            if (properties != null) {
                for (final PropertyValue property : properties.getPropertyValueList()) {
                    if (property != null && !valueSpelSafeForFrameworkBean(beans, property.getValue(), type, seen)) {
                        return false;
                    }
                }
            }
            final ConstructorArgumentValues arguments = definition.getConstructorArgumentValues();
            if (arguments != null && !arguments.isEmpty()) {
                final List<ConstructorArgumentValues.ValueHolder> holders =
                    new ArrayList<>(arguments.getGenericArgumentValues());
                holders.addAll(arguments.getIndexedArgumentValues().values());
                for (final ConstructorArgumentValues.ValueHolder holder : holders) {
                    if (holder != null && !valueSpelSafeForFrameworkBean(beans, holder.getValue(), type, seen)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static boolean valueSpelSafeForFrameworkBean(
        final ConfigurableListableBeanFactory beans,
        final Object value,
        final Class<?> type,
        final Set<Object> seen
    ) {
        if (value == null) {
            return true;
        }
        if (value instanceof BeanReference reference) {
            final String refName = reference.getBeanName();
            return !textContainsDirectOrResolvedSpel(beans, refName, true)
                || isSimpleFrameworkPropertySpel(beans, refName, type);
        }
        if (value instanceof Expression) {
            return false;
        }
        if (value instanceof String text) {
            return !textContainsDirectOrResolvedSpel(beans, text, true) || isSimpleFrameworkPropertySpel(beans, text, type);
        }
        if (value instanceof TypedStringValue typed) {
            final String text = typed.getValue();
            return !textContainsDirectOrResolvedSpel(beans, text, true) || isSimpleFrameworkPropertySpel(beans, text, type);
        }
        if (value instanceof PropertyValue property) {
            return valueSpelSafeForFrameworkBean(beans, property.getValue(), type, seen);
        }
        if (value instanceof ConstructorArgumentValues.ValueHolder holder) {
            return valueSpelSafeForFrameworkBean(beans, holder.getValue(), type, seen);
        }
        if (value instanceof BeanDefinition || value instanceof BeanDefinitionHolder) {
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            if (!seen.add(map)) {
                return true;
            }
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                if (!valueSpelSafeForFrameworkBean(beans, entry.getKey(), type, seen)
                    || !valueSpelSafeForFrameworkBean(beans, entry.getValue(), type, seen)) {
                    return false;
                }
            }
            return true;
        }
        if (value instanceof Iterable<?> items) {
            if (!seen.add(value)) {
                return true;
            }
            for (final Object item : items) {
                if (!valueSpelSafeForFrameworkBean(beans, item, type, seen)) {
                    return false;
                }
            }
            return true;
        }
        if (value.getClass().isArray()) {
            if (!seen.add(value)) {
                return true;
            }
            final int length = Array.getLength(value);
            for (int index = 0; index < length; index++) {
                if (!valueSpelSafeForFrameworkBean(beans, Array.get(value, index), type, seen)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isSimpleFrameworkPropertySpel(
        final ConfigurableListableBeanFactory beans,
        final String text,
        final Class<?> type
    ) {
        if (text == null || !text.startsWith("#{") || !text.endsWith("}") || text.indexOf("#{", 2) >= 0) {
            return false;
        }
        final String body = text.substring(2, text.length() - 1).trim();
        if (body.isEmpty() || body.contains(type.getSimpleName())) {
            return false;
        }
        // Standard Grails GORM DataSource wiring:
        // #{dataSourceConnectionSourceFactory.create('<name>', environment).source}
        if (body.startsWith("dataSourceConnectionSourceFactory.create('")
            && body.endsWith("', environment).source")) {
            final String dsName = body.substring(
                "dataSourceConnectionSourceFactory.create('".length(),
                body.length() - "', environment).source".length());
            boolean safeName = !dsName.isEmpty();
            for (int i = 0; i < dsName.length(); i++) {
                final char ch = dsName.charAt(i);
                if (!Character.isLetterOrDigit(ch) && ch != '_' && ch != '-') {
                    safeName = false;
                    break;
                }
            }
            if (safeName) {
                final Object factoryObj = liveSingletonInHierarchy(beans, "dataSourceConnectionSourceFactory");
                final Object envObj = liveSingletonInHierarchy(beans, "environment");
                if (factoryObj == null || envObj == null) {
                    return false;
                }
                final String factoryClass = org.springframework.util.ClassUtils.getUserClass(
                    AopUtils.getTargetClass(factoryObj)).getName();
                final String envClass = org.springframework.util.ClassUtils.getUserClass(
                    AopUtils.getTargetClass(envObj)).getName();
                return factoryClass.startsWith("org.grails.datastore.gorm.jdbc.connections.")
                    && envObj instanceof org.springframework.core.env.Environment
                    && excludedName(envClass);
            }
        }
        return false;
    }

    private static Object liveSingletonInHierarchy(
        final ConfigurableListableBeanFactory beans,
        final String beanName
    ) {
        Object current = beans;
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int depth = 0; depth < 8 && current instanceof ConfigurableListableBeanFactory factory
            && seen.add(current); depth++) {
            try {
                if (factory.containsSingleton(beanName)) {
                    final Object singleton = factory.getSingleton(beanName);
                    if (singleton != null) {
                        return singleton;
                    }
                }
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            current = factory instanceof HierarchicalBeanFactory hierarchy
                ? hierarchy.getParentBeanFactory() : null;
        }
        return null;
    }

    private static boolean plainJavaProcessorsCapture(
        final Class<?> type,
        final Set<String> methodNames,
        final BeanDefinitionRegistry registry
    ) {
        final Map<String, byte[]> processors = new LinkedHashMap<>();
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current != null) {
            if (!(current instanceof BeanDefinitionRegistry definitions)
                || !(current instanceof AbstractBeanFactory factory)
                || !seen.add(current)
                || examined >= 8) {
                return true;
            }
            examined++;
            final List<?> registered;
            try {
                registered = factory.getBeanPostProcessors();
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (registered == null) {
                return true;
            }
            for (final Object processor : registered) {
                if (processor == null) {
                    return true;
                }
                final Class<?> processorType = processor.getClass();
                if (excludedName(processorType.getName())) {
                    continue;
                }
                final byte[] bytes = currentBytes(processorType);
                if (bytes == null) {
                    return true;
                }
                processors.putIfAbsent(processorType.getName().replace('.', '/'), bytes);
            }
            final String[] beanNames;
            try {
                beanNames = definitions.getBeanDefinitionNames();
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (beanNames == null) {
                return true;
            }
            for (final String beanName : beanNames) {
                if (beanName == null) {
                    continue;
                }
                final BeanDefinition definition;
                try {
                    definition = definitions.getBeanDefinition(beanName);
                    if (definition == null || definition.isAbstract()) {
                        continue;
                    }
                } catch (final RuntimeException | LinkageError exception) {
                    return true;
                }
                if (alreadyInstantiatedExcludedNonProcessor(factory, beanName, definition)) {
                    continue;
                }
                if (definitionClassIsExcluded(definitions, definition)) {
                    continue;
                }
                if (!addDefinedProcessor(definitions, definition, type.getClassLoader(), processors)) {
                    return true;
                }
            }
            current = current instanceof HierarchicalBeanFactory hierarchy
                ? hierarchy.getParentBeanFactory() : null;
        }
        for (final Map.Entry<String, byte[]> processor : processors.entrySet()) {
            if (excludedName(processor.getKey().replace('/', '.'))) {
                continue;
            }
            for (final String methodName : methodNames) {
                if (!processorMethodsProveAbsent(processor.getValue(), methodName, type, registry)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean alreadyInstantiatedExcludedNonProcessor(
        final AbstractBeanFactory factory,
        final String beanName,
        final BeanDefinition definition
    ) {
        try {
            if (!definition.isSingleton() || presentText(definition.getParentName())
                || !factory.containsSingleton(beanName)) {
                return false;
            }
            final Object singleton = factory.getSingleton(beanName);
            if (singleton == null || singleton instanceof org.springframework.beans.factory.config.BeanPostProcessor) {
                return false;
            }
            if (singleton instanceof FactoryBean<?>) {
                final Class<?> fbClass = AopUtils.getTargetClass(singleton);
                return excludedName(fbClass.getName());
            }
            return true;
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static boolean definitionClassIsExcluded(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root
    ) {
        final String[] className = {null};
        final String[] declared = {null};
        final Object[] supplier = {null};
        if (readDefinedType(registry, root, ControllerRefreshEvidence.class.getClassLoader(),
            className, declared, supplier)) {
            if (supplier[0] != null) {
                return excludedName(supplier[0].getClass().getName())
                    && presentText(className[0]) && excludedName(className[0]);
            }
            if (presentText(declared[0]) && !UNRESOLVED.equals(declared[0]) && excludedName(declared[0])) {
                return true;
            }
            if (presentText(className[0]) && !UNRESOLVED.equals(className[0]) && excludedName(className[0])) {
                return true;
            }
        }
        try {
            if (presentText(root.getFactoryMethodName())) {
                final String factoryBean = root.getFactoryBeanName();
                if (presentText(factoryBean)) {
                    final String owner = owningClassName(registry, factoryBean);
                    if (presentText(owner) && excludedName(owner)) {
                        return true;
                    }
                }
                final String beanClass = root.getBeanClassName();
                if (presentText(beanClass) && excludedName(beanClass)) {
                    return true;
                }
            }
        } catch (final RuntimeException | LinkageError ignored) {
            return false;
        }
        return false;
    }

    private static boolean plainJavaApplicationFactoriesCapture(
        final Class<?> type,
        final BeanDefinitionRegistry registry
    ) {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current != null) {
            if (!(current instanceof BeanDefinitionRegistry definitions)
                || !(current instanceof ConfigurableListableBeanFactory beans)
                || !seen.add(current)
                || examined >= 8) {
                return true;
            }
            examined++;
            final List<NamedBeanDefinition> allDefinitions = collectDefinitionsWithNested(definitions);
            if (allDefinitions == null) {
                return true;
            }
            for (final NamedBeanDefinition entry : allDefinitions) {
                final String beanName = entry.beanName();
                final BeanDefinition definition = entry.definition();
                final ResolvedFactoryDef resolved = resolveInheritedFactoryDef(definitions, definition);
                if (resolved == null) {
                    return true;
                }
                if (resolved.instanceSupplier() != null) {
                    if (!excludedName(resolved.instanceSupplier().getClass().getName())) {
                        return true;
                    }
                }
                final String factoryMethod = resolved.factoryMethodName();
                if (presentText(factoryMethod)) {
                    final String factoryBean = resolved.factoryBeanName();
                    final String beanClass = resolved.className();
                    final Set<String> owners = new LinkedHashSet<>();
                    if (presentText(factoryBean)) {
                        final String declaredOwner = owningClassName(definitions, factoryBean);
                        if (presentText(declaredOwner)) {
                            owners.add(declaredOwner);
                        }
                        final String runtimeOwner = liveFactoryOwnerClassName(beans, factoryBean);
                        if (presentText(runtimeOwner)) {
                            owners.add(runtimeOwner);
                        }
                    }
                    if (presentText(beanClass)) {
                        owners.add(beanClass);
                    }
                    if (owners.isEmpty()) {
                        return true;
                    }
                    for (final String owner : owners) {
                        if (excludedName(owner)) {
                            continue;
                        }
                        final byte[] bytes = classFileBytes(type.getClassLoader(), owner);
                        if (bytes == null) {
                            return true;
                        }
                        if (factoryMethodDeclaredOnlyInExcludedHierarchy(bytes, factoryMethod, type.getClassLoader())) {
                            continue;
                        }
                        if (!factoryMethodBytecodeProvesNoTargetTouch(
                            bytes, factoryMethod, type, type.getClassLoader())) {
                            return true;
                        }
                    }
                }
                final boolean liveSingleton = beanName != null && beans.containsSingleton(beanName);
                if (!liveSingleton && presentText(resolved.className())
                    && classHierarchyIsSpringInvokingBean(resolved.className(), type.getClassLoader())) {
                    return true;
                }
                if (presentText(resolved.className()) && !excludedName(resolved.className())
                    && classHierarchyImplementsFactoryBean(resolved.className(), type.getClassLoader())) {
                    final byte[] fbBytes = classFileBytes(type.getClassLoader(), resolved.className());
                    if (fbBytes == null || !factoryMethodBytecodeProvesNoTargetTouch(
                        fbBytes, "getObject", type, type.getClassLoader())) {
                        return true;
                    }
                }
            }
            final String[] singletonNames;
            try {
                singletonNames = beans.getSingletonNames();
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (singletonNames == null) {
                return true;
            }
            for (final String singletonName : singletonNames) {
                if (singletonName == null) {
                    continue;
                }
                final Object singleton;
                try {
                    singleton = beans.getSingleton(singletonName);
                } catch (final RuntimeException | LinkageError exception) {
                    return true;
                }
                if (isSpringDynamicInvokingBeanInstance(singleton)) {
                    if (!datastoreServiceFactoryBeanProvenUnrelated(
                        singleton, AopUtils.getTargetClass(singleton), type)) {
                        return true;
                    }
                    continue;
                }
                if (!(singleton instanceof FactoryBean<?>)) {
                    continue;
                }
                final Class<?> fbClass = org.springframework.util.ClassUtils.getUserClass(
                    AopUtils.getTargetClass(singleton));
                if (excludedName(fbClass.getName())) {
                    continue;
                }
                final byte[] fbBytes = currentBytes(fbClass);
                if (fbBytes == null || !factoryMethodBytecodeProvesNoTargetTouch(
                    fbBytes, "getObject", type, type.getClassLoader())) {
                    return true;
                }
            }
            current = current instanceof HierarchicalBeanFactory hierarchy
                ? hierarchy.getParentBeanFactory() : null;
        }
        return false;
    }

    private static boolean plainJavaOtherApplicationBeansMayCapture(
        final Class<?> type,
        final BeanDefinitionRegistry registry
    ) {
        final String targetInternal = type.getName().replace('.', '/');
        final ClassLoader loader = type.getClassLoader();
        final Set<Object> seenRegistries = Collections.newSetFromMap(new IdentityHashMap<>());
        final Map<String, Set<String>> configuredInitMethods = new LinkedHashMap<>();
        final Map<String, Class<?>> loadedBeans = new LinkedHashMap<>();
        Object current = registry;
        int examined = 0;
        while (current != null) {
            if (!(current instanceof BeanDefinitionRegistry definitions)
                || !(current instanceof ConfigurableListableBeanFactory beans)
                || !seenRegistries.add(current)
                || examined >= 8) {
                return true;
            }
            examined++;
            final String[] singletonNames;
            try {
                singletonNames = beans.getSingletonNames();
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (singletonNames == null) {
                return true;
            }
            for (final String name : singletonNames) {
                if (name == null) {
                    continue;
                }
                final Object singleton;
                try {
                    singleton = beans.getSingleton(name);
                } catch (final RuntimeException | LinkageError exception) {
                    return true;
                }
                if (singleton == null || isSpringDynamicInvokingBeanInstance(singleton)) {
                    continue;
                }
                final Class<?> userClass = org.springframework.util.ClassUtils.getUserClass(
                    AopUtils.getTargetClass(singleton));
                if (userClass == type || excludedRuntimeOrLibraryClass(userClass)) {
                    continue;
                }
                final Class<?> previous = loadedBeans.putIfAbsent(userClass.getName(), userClass);
                if (previous != null && previous != userClass) {
                    return true;
                }
                configuredInitMethods.computeIfAbsent(userClass.getName(), ignored -> new LinkedHashSet<>());
            }
            final List<NamedBeanDefinition> allDefinitions = collectDefinitionsWithNested(definitions);
            if (allDefinitions == null) {
                return true;
            }
            for (final NamedBeanDefinition entry : allDefinitions) {
                final String beanName = entry.beanName();
                final BeanDefinition definition = entry.definition();
                final ResolvedFactoryDef factoryDef = resolveInheritedFactoryDef(definitions, definition);
                if (factoryDef == null) {
                    return true;
                }
                final Set<String> initMethods = resolveInheritedInitMethodNames(definitions, definition);
                if (initMethods == null) {
                    return true;
                }
                final boolean isFactoryMethodDef = presentText(factoryDef.factoryMethodName());
                final boolean liveSingleton = beanName != null && beans.containsSingleton(beanName);
                if (liveSingleton) {
                    if (!initMethods.isEmpty()) {
                        final Object live;
                        try {
                            live = beans.getSingleton(beanName);
                        } catch (final RuntimeException | LinkageError exception) {
                            return true;
                        }
                        if (live != null && !isSpringDynamicInvokingBeanInstance(live)) {
                            final Class<?> liveClass = org.springframework.util.ClassUtils.getUserClass(
                                AopUtils.getTargetClass(live));
                            if (liveClass != type && !excludedRuntimeOrLibraryClass(liveClass)) {
                                loadedBeans.putIfAbsent(liveClass.getName(), liveClass);
                                configuredInitMethods
                                    .computeIfAbsent(liveClass.getName(), ignored -> new LinkedHashSet<>())
                                    .addAll(initMethods);
                            }
                        }
                    }
                    continue;
                }
                if (isFactoryMethodDef) {
                    if (!definitionClassIsExcluded(definitions, definition)) {
                        if (!initMethods.isEmpty()) {
                            return true;
                        }
                        final Set<String> productClasses = factoryMethodProductReturnClasses(
                            definitions, beans, factoryDef, loader);
                        if (productClasses == null) {
                            return true;
                        }
                        for (final String productClass : productClasses) {
                            if (!type.getName().equals(productClass)
                                && !excludedRuntimeOrLibraryName(productClass)) {
                                configuredInitMethods.computeIfAbsent(
                                    productClass, ignored -> new LinkedHashSet<>());
                            }
                        }
                    }
                    continue;
                }
                final String resolvedClass = factoryDef.className();
                if (!presentText(resolvedClass)) {
                    if (!initMethods.isEmpty() || !definitionClassIsExcluded(definitions, definition)) {
                        return true;
                    }
                    continue;
                }
                if (type.getName().equals(resolvedClass) || excludedRuntimeOrLibraryName(resolvedClass)) {
                    continue;
                }
                if (classHierarchyIsSpringInvokingBean(resolvedClass, loader)) {
                    continue;
                }
                configuredInitMethods
                    .computeIfAbsent(resolvedClass, ignored -> new LinkedHashSet<>())
                    .addAll(initMethods);
            }
            current = current instanceof HierarchicalBeanFactory hierarchy
                ? hierarchy.getParentBeanFactory() : null;
        }
        for (final Map.Entry<String, Set<String>> entry : configuredInitMethods.entrySet()) {
            final String beanClassName = entry.getKey();
            final Class<?> loaded = loadedBeans.get(beanClassName);
            if (!otherApplicationBeanProvesNoTargetCapture(
                beanClassName, loaded, entry.getValue(), targetInternal, loader)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> factoryMethodProductReturnClasses(
        final BeanDefinitionRegistry definitions,
        final ConfigurableListableBeanFactory beans,
        final ResolvedFactoryDef factoryDef,
        final ClassLoader loader
    ) {
        final String factoryMethod = factoryDef.factoryMethodName();
        final Set<String> owners = new LinkedHashSet<>();
        if (presentText(factoryDef.factoryBeanName())) {
            final String declaredOwner = owningClassName(definitions, factoryDef.factoryBeanName());
            if (presentText(declaredOwner)) {
                owners.add(declaredOwner);
            }
            final String runtimeOwner = liveFactoryOwnerClassName(beans, factoryDef.factoryBeanName());
            if (presentText(runtimeOwner)) {
                owners.add(runtimeOwner);
            }
        }
        if (presentText(factoryDef.className())) {
            owners.add(factoryDef.className());
        }
        if (owners.isEmpty()) {
            return null;
        }
        final Set<String> returnClasses = new LinkedHashSet<>();
        for (final String owner : owners) {
            if (excludedName(owner)) {
                continue;
            }
            final byte[] bytes = classFileBytes(loader, owner);
            if (bytes == null) {
                return null;
            }
            if (factoryMethodDeclaredOnlyInExcludedHierarchy(bytes, factoryMethod, loader)) {
                continue;
            }
            final boolean[] found = {false};
            final boolean[] unresolvable = {false};
            final Set<String> candidateClasses = new LinkedHashSet<>();
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(
                        final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions
                    ) {
                        if (!factoryMethod.equals(name)
                            || (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) {
                            return null;
                        }
                        found[0] = true;
                        final String ret = objectReturnName(descriptor);
                        if (!presentText(ret) || "java.lang.Object".equals(ret)) {
                            unresolvable[0] = true;
                            return null;
                        }
                        candidateClasses.add(ret);
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitTypeInsn(final int opcode, final String constructedType) {
                                if (opcode == Opcodes.NEW && presentText(constructedType)) {
                                    candidateClasses.add(constructedType.replace('/', '.'));
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (!found[0] || unresolvable[0]) {
                return null;
            }
            for (final String candidate : candidateClasses) {
                if (!isConcreteClassName(candidate, loader)) {
                    return null;
                }
                returnClasses.add(candidate);
            }
        }
        return returnClasses;
    }

    private static boolean isConcreteClassName(final String binaryName, final ClassLoader loader) {
        if (!presentText(binaryName) || binaryName.startsWith("[") || "java.lang.Object".equals(binaryName)) {
            return false;
        }
        final byte[] bytes = classBytesOrPlatform(loader, binaryName.replace('.', '/'));
        if (bytes == null) {
            return false;
        }
        final boolean[] concrete = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    concrete[0] = (access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) == 0;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        return concrete[0];
    }

    private static Set<String> resolveInheritedInitMethodNames(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root
    ) {
        final Set<String> methods = new LinkedHashSet<>();
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            final String[] read = lifecycleMethodNames(current, true);
            if (read == UNREADABLE_METHOD_NAMES) {
                return null;
            }
            if (read != null) {
                for (final String name : read) {
                    if (presentText(name)) {
                        // Spring accepts a fully qualified declaring class before the init method name.
                        methods.add(name.substring(name.lastIndexOf('.') + 1));
                    }
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (!presentText(parentName)) {
                return methods;
            }
            if (!seenParents.add(parentName)) {
                return null;
            }
            current = registeredDefinition(registry, parentName);
        }
        return null;
    }

    private static boolean otherApplicationBeanProvesNoTargetCapture(
        final String startClassName,
        final Class<?> loadedClass,
        final Set<String> configuredInitMethods,
        final String targetInternal,
        final ClassLoader loader
    ) {
        final ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            pending.add(loadedClass != null ? loadedClass : Class.forName(startClassName, false, loader));
            while (!pending.isEmpty()) {
                final Class<?> current = pending.removeFirst();
                if (excludedRuntimeOrLibraryClass(current) || !seen.add(current)) {
                    continue;
                }
                if (seen.size() > 32 || !declaredCallbacksProveNoTargetCapture(
                    current, configuredInitMethods, targetInternal)) {
                    return false;
                }
                if (current.getSuperclass() != null) {
                    pending.add(current.getSuperclass());
                }
                Collections.addAll(pending, current.getInterfaces());
            }
            return true;
        } catch (final ClassNotFoundException | RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static boolean declaredCallbacksProveNoTargetCapture(
        final Class<?> current,
        final Set<String> configuredInitMethods,
        final String targetInternal
    ) {
        final byte[] bytes = currentBytes(current);
        if (bytes == null) {
            return false;
        }
        final ClassReader reader = new ClassReader(bytes);
        final String owner = Type.getInternalName(current);
        if (!owner.equals(reader.getClassName())) {
            return false;
        }
        final Set<String> lifecycleAnnotated = new LinkedHashSet<>();
        for (final java.lang.reflect.Method method : current.getDeclaredMethods()) {
            if (hasSpringInjectionOrLifecycleAnnotation(method)) {
                lifecycleAnnotated.add(method.getName() + "\0" + Type.getMethodDescriptor(method));
            }
        }
        final boolean[] unsafe = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) {
                    return null;
                }
                if ("<clinit>".equals(name)) {
                    return new ClinitTargetTouchScanner(targetInternal, unsafe);
                }
                final boolean mustCheck = "<init>".equals(name)
                    || isSingleArgInstanceSetter(access, name, descriptor)
                    || isSpringInitializationCallback(access, name, descriptor)
                    || configuredInitMethods.contains(name)
                    || lifecycleAnnotated.contains(name + "\0" + descriptor);
                return new OtherBeanMethodScanner(owner, reader.getSuperName(), targetInternal,
                    current.getClassLoader(), mustCheck, unsafe);
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return !unsafe[0];
    }

    private static boolean hasSpringInjectionOrLifecycleAnnotation(final java.lang.reflect.Method method) {
        final MergedAnnotations annotations =
            MergedAnnotations.from(method, MergedAnnotations.SearchStrategy.TYPE_HIERARCHY);
        return OtherBeanMethodScanner.LIFECYCLE_ANNOTATIONS.stream().anyMatch(annotations::isPresent);
    }

    private static boolean isSingleArgInstanceSetter(
        final int access,
        final String name,
        final String descriptor
    ) {
        if ((access & Opcodes.ACC_STATIC) != 0 || name == null || descriptor == null
            || name.length() <= 3 || !name.startsWith("set")) {
            return false;
        }
        return Type.getArgumentTypes(descriptor).length == 1;
    }

    private static boolean isSpringInitializationCallback(
        final int access,
        final String name,
        final String descriptor
    ) {
        if ((access & Opcodes.ACC_STATIC) != 0 || name == null || descriptor == null) {
            return false;
        }
        return ("afterPropertiesSet".equals(name) && "()V".equals(descriptor))
            || ("afterSingletonsInstantiated".equals(name) && "()V".equals(descriptor))
            || "onApplicationEvent".equals(name)
            || ("run".equals(name) && ("([Ljava/lang/String;)V".equals(descriptor)
                || "(Lorg/springframework/boot/ApplicationArguments;)V".equals(descriptor)))
            || ("start".equals(name) && "()V".equals(descriptor))
            || ("onRefresh".equals(name) && "()V".equals(descriptor))
            || ("()Z".equals(descriptor) && ("isAutoStartup".equals(name) || "isRunning".equals(name)
                || "isEagerInit".equals(name) || "isSingleton".equals(name) || "isPrototype".equals(name)))
            || ("()I".equals(descriptor) && ("getPhase".equals(name) || "getOrder".equals(name)))
            || ("getObjectType".equals(name) && "()Ljava/lang/Class;".equals(descriptor))
            || "postProcessBeanDefinitionRegistry".equals(name)
            || "postProcessBeanFactory".equals(name)
            || "supportsEventType".equals(name)
            || "supportsSourceType".equals(name)
            || "setApplicationContext".equals(name)
            || "setBeanFactory".equals(name)
            || "setEnvironment".equals(name)
            || "setResourceLoader".equals(name);
    }

    private static final class ClinitTargetTouchScanner extends MethodVisitor {
        private final String targetInternal;
        private final boolean[] unsafe;

        private ClinitTargetTouchScanner(final String targetInternal, final boolean[] unsafe) {
            super(Opcodes.ASM9);
            this.targetInternal = targetInternal;
            this.unsafe = unsafe;
        }

        @Override
        public void visitFieldInsn(final int opcode, final String owner, final String name, final String desc) {
            if (targetInternal.equals(owner) || (desc != null && desc.contains("L" + targetInternal + ";"))) {
                unsafe[0] = true;
            }
        }

        @Override
        public void visitTypeInsn(final int opcode, final String type) {
            if (targetInternal.equals(type)) {
                unsafe[0] = true;
            }
        }

        @Override
        public void visitMethodInsn(
            final int opcode, final String owner, final String name, final String desc, final boolean isInterface
        ) {
            if (targetInternal.equals(owner) || (desc != null && desc.contains("L" + targetInternal + ";"))
                || "java/lang/reflect/Method".equals(owner)
                || "java/lang/invoke/MethodHandle".equals(owner)
                || ("org/springframework/context/ApplicationContext".equals(owner) && "getBean".equals(name))
                || ("org/springframework/beans/factory/BeanFactory".equals(owner) && "getBean".equals(name))) {
                unsafe[0] = true;
            }
        }

        @Override
        public void visitLdcInsn(final Object value) {
            if (value instanceof Type type && targetInternal.equals(type.getInternalName())) {
                unsafe[0] = true;
            }
        }
    }

    private static final class OtherBeanMethodScanner extends MethodVisitor {
        private static final Set<String> LIFECYCLE_ANNOTATIONS = Set.of(
            "jakarta.annotation.PostConstruct",
            "javax.annotation.PostConstruct",
            "org.springframework.beans.factory.annotation.Autowired",
            "org.springframework.beans.factory.annotation.Value",
            "org.springframework.beans.factory.annotation.Lookup",
            "jakarta.inject.Inject",
            "javax.inject.Inject",
            "jakarta.annotation.Resource",
            "javax.annotation.Resource",
            "jakarta.ejb.EJB",
            "javax.ejb.EJB",
            "jakarta.persistence.PersistenceContext",
            "javax.persistence.PersistenceContext",
            "jakarta.persistence.PersistenceUnit",
            "javax.persistence.PersistenceUnit",
            "org.springframework.context.event.EventListener",
            "org.springframework.scheduling.annotation.Scheduled",
            "org.springframework.scheduling.annotation.Schedules",
            "org.springframework.scheduling.annotation.Async"
        );
        private static final Set<String> SAFE_EMPTY_CONSTRUCTORS = Set.of(
            "java/lang/Object",
            "java/util/ArrayList",
            "java/util/HashMap",
            "java/util/LinkedHashMap",
            "java/util/HashSet",
            "java/util/LinkedHashSet",
            "java/util/concurrent/ConcurrentHashMap",
            "java/util/concurrent/CopyOnWriteArrayList",
            "java/util/concurrent/atomic/AtomicBoolean",
            "java/util/concurrent/atomic/AtomicInteger",
            "java/util/concurrent/atomic/AtomicLong",
            "java/util/concurrent/atomic/AtomicReference"
        );

        private final String ownerInternal;
        private final String superInternal;
        private final String targetInternal;
        private final ClassLoader loader;
        private boolean mustCheck;
        private final List<Runnable> delayedChecks = new ArrayList<>();
        private final boolean[] unsafe;
        private boolean methodUnsafe;
        private boolean hasCode;
        private Type lastLdcType;

        private OtherBeanMethodScanner(
            final String ownerInternal,
            final String superInternal,
            final String targetInternal,
            final ClassLoader loader,
            final boolean mustCheck,
            final boolean[] unsafe
        ) {
            super(Opcodes.ASM9);
            this.ownerInternal = ownerInternal;
            this.superInternal = superInternal;
            this.targetInternal = targetInternal;
            this.loader = loader;
            this.mustCheck = mustCheck;
            this.unsafe = unsafe;
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String desc, final boolean visible) {
            if (desc != null && desc.startsWith("L") && desc.endsWith(";")) {
                final String binaryName = Type.getType(desc).getClassName();
                if (LIFECYCLE_ANNOTATIONS.contains(binaryName) || !excludedName(binaryName)) {
                    // Also check custom annotations whose composition cannot be proved from the descriptor.
                    mustCheck = true;
                }
            }
            return null;
        }

        @Override
        public void visitCode() {
            hasCode = true;
        }

        @Override
        public void visitInsn(final int opcode) {
            lastLdcType = null;
            switch (opcode) {
                case Opcodes.NOP, Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.LCONST_0,
                    Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2, Opcodes.DCONST_0,
                    Opcodes.DCONST_1, Opcodes.POP, Opcodes.POP2, Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2,
                    Opcodes.DUP2, Opcodes.SWAP, Opcodes.RETURN, Opcodes.IRETURN, Opcodes.ARETURN -> { }
                default -> methodUnsafe = true;
            }
        }

        @Override
        public void visitIntInsn(final int opcode, final int operand) {
            lastLdcType = null;
            if (opcode != Opcodes.BIPUSH && opcode != Opcodes.SIPUSH) {
                methodUnsafe = true;
            }
        }

        @Override
        public void visitVarInsn(final int opcode, final int varIndex) {
            lastLdcType = null;
            if (opcode != Opcodes.ALOAD && opcode != Opcodes.ASTORE
                && opcode != Opcodes.ILOAD && opcode != Opcodes.ISTORE
                && opcode != Opcodes.LLOAD && opcode != Opcodes.LSTORE
                && opcode != Opcodes.FLOAD && opcode != Opcodes.FSTORE
                && opcode != Opcodes.DLOAD && opcode != Opcodes.DSTORE) {
                methodUnsafe = true;
            }
        }

        @Override
        public void visitTypeInsn(final int opcode, final String type) {
            lastLdcType = null;
            if (opcode == Opcodes.CHECKCAST) {
                return;
            }
            if (opcode == Opcodes.NEW && type != null && !targetInternal.equals(type)) {
                return;
            }
            methodUnsafe = true;
        }

        @Override
        public void visitFieldInsn(final int opcode, final String owner, final String name, final String desc) {
            lastLdcType = null;
            if (opcode == Opcodes.PUTFIELD && ownerInternal.equals(owner)) {
                return;
            }
            if (opcode == Opcodes.GETFIELD && ownerInternal.equals(owner)
                && (primitiveDescriptor(desc)
                    || "Lorg/springframework/context/ApplicationContext;".equals(desc)
                    || "Lorg/springframework/beans/factory/BeanFactory;".equals(desc))) {
                return;
            }
            methodUnsafe = true;
        }

        @Override
        public void visitMethodInsn(
            final int opcode, final String owner, final String name, final String desc, final boolean isInterface
        ) {
            final Type prevType = lastLdcType;
            lastLdcType = null;
            if (owner == null || name == null || desc == null || targetInternal.equals(owner)) {
                methodUnsafe = true;
                return;
            }
            if (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(name)) {
                if ("()V".equals(desc)
                    && (SAFE_EMPTY_CONSTRUCTORS.contains(owner)
                        || (owner.equals(superInternal) && excludedName(owner.replace('/', '.'))))) {
                    return;
                }
                if (owner.startsWith(ownerInternal + "$")) {
                    delayedChecks.add(() -> {
                        if (!trivialClosureInnerConstructor(owner, desc, loader)) {
                            unsafe[0] = true;
                        }
                    });
                    return;
                }
                methodUnsafe = true;
                return;
            }
            if (opcode == Opcodes.INVOKESTATIC) {
                if (("java/util/Objects".equals(owner) && "requireNonNull".equals(name))
                    || (ownerInternal.equals(owner) && "$getCallSiteArray".equals(name))
                    || ("org/codehaus/groovy/runtime/ScriptBytecodeAdapter".equals(owner)
                        && "initMetaClass".equals(name))
                    || (("java/util/List".equals(owner) || "java/util/Set".equals(owner)
                        || "java/util/Map".equals(owner)) && "of".equals(name))) {
                    return;
                }
                methodUnsafe = true;
                return;
            }
            if (opcode == Opcodes.INVOKEVIRTUAL) {
                if (ownerInternal.equals(owner) && "$getStaticMetaClass".equals(name)
                    && "()Lgroovy/lang/MetaClass;".equals(desc)) {
                    return;
                }
                methodUnsafe = true;
                return;
            }
            if (opcode == Opcodes.INVOKEINTERFACE) {
                if (("org/springframework/context/ApplicationContext".equals(owner)
                        || "org/springframework/beans/factory/BeanFactory".equals(owner))
                    && "getBean".equals(name)
                    && ("(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;".equals(desc)
                        || "(Ljava/lang/Class;)Ljava/lang/Object;".equals(desc))
                    && prevType != null
                    && prevType.getSort() == Type.OBJECT
                    && excludedName(prevType.getClassName())) {
                    return;
                }
                methodUnsafe = true;
                return;
            }
            methodUnsafe = true;
        }

        @Override
        public void visitInvokeDynamicInsn(
            final String name, final String desc, final Handle bsm, final Object... args
        ) {
            lastLdcType = null;
            methodUnsafe = true;
        }

        @Override
        public void visitJumpInsn(final int opcode, final Label label) {
            lastLdcType = null;
            methodUnsafe = true;
        }

        @Override
        public void visitIincInsn(final int varIndex, final int increment) {
            lastLdcType = null;
            methodUnsafe = true;
        }

        @Override
        public void visitTableSwitchInsn(final int min, final int max, final Label dflt, final Label... labels) {
            lastLdcType = null;
            methodUnsafe = true;
        }

        @Override
        public void visitLookupSwitchInsn(final Label dflt, final int[] keys, final Label[] labels) {
            lastLdcType = null;
            methodUnsafe = true;
        }

        @Override
        public void visitMultiANewArrayInsn(final String descriptor, final int numDimensions) {
            lastLdcType = null;
            methodUnsafe = true;
        }

        @Override
        public void visitTryCatchBlock(final Label start, final Label end, final Label handler, final String type) {
            methodUnsafe = true;
        }

        @Override
        public void visitLdcInsn(final Object value) {
            if (value instanceof Type type) {
                if (targetInternal.equals(type.getInternalName())) {
                    methodUnsafe = true;
                }
                lastLdcType = type;
                return;
            }
            lastLdcType = null;
            if (!(value instanceof String || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double)) {
                methodUnsafe = true;
            }
        }

        @Override
        public void visitEnd() {
            if (mustCheck) {
                if (methodUnsafe || !hasCode) {
                    unsafe[0] = true;
                } else {
                    for (final Runnable check : delayedChecks) {
                        check.run();
                    }
                }
            }
        }
    }

    private static boolean trivialClosureInnerConstructor(
        final String innerInternal,
        final String constructorDescriptor,
        final ClassLoader loader
    ) {
        final byte[] bytes = classFileBytes(loader, innerInternal.replace('/', '.'));
        if (bytes == null) {
            return false;
        }
        final boolean[] isClosure = {false};
        final boolean[] found = {false};
        final boolean[] unsafe = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    isClosure[0] = "groovy/lang/Closure".equals(superName);
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    if (!"<init>".equals(name) || !constructorDescriptor.equals(descriptor)) {
                        return null;
                    }
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitInsn(final int opcode) {
                            if (opcode != Opcodes.NOP && opcode != Opcodes.RETURN) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int varIndex) {
                            if (opcode != Opcodes.ALOAD) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode, final String owner, final String fName, final String fDesc
                        ) {
                            if (opcode != Opcodes.PUTFIELD || !innerInternal.equals(owner)) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode, final String owner, final String mName,
                            final String mDesc, final boolean isInterface
                        ) {
                            if (opcode != Opcodes.INVOKESPECIAL || !"groovy/lang/Closure".equals(owner)
                                || !"<init>".equals(mName)) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String mName, final String mDesc, final Handle bsm, final Object... args
                        ) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitTryCatchBlock(
                            final Label start, final Label end, final Label handler, final String exType
                        ) {
                            unsafe[0] = true;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        return isClosure[0] && found[0] && !unsafe[0];
    }

    private static boolean excludedRuntimeOrLibraryClass(final Class<?> candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> current = candidate;
        while (current.isArray()) {
            current = current.getComponentType();
        }
        return current.isPrimitive() || excludedRuntimeOrLibraryName(current.getName());
    }

    private static boolean excludedRuntimeOrLibraryName(final String binaryName) {
        return excludedName(binaryName)
            || binaryName.startsWith("org.sitemesh.")
            || binaryName.startsWith("org.hibernate.")
            || binaryName.startsWith("com.zaxxer.")
            || binaryName.startsWith("tools.jackson.")
            || binaryName.startsWith("com.fasterxml.jackson.")
            || binaryName.startsWith("io.micrometer.")
            || binaryName.startsWith("org.apache.tomcat.")
            || binaryName.startsWith("org.apache.catalina.")
            || binaryName.startsWith("org.apache.coyote.")
            || binaryName.startsWith("org.apache.el.")
            || binaryName.startsWith("org.apache.jasper.")
            || binaryName.startsWith("org.apache.naming.")
            || binaryName.startsWith("org.apache.juli.")
            || binaryName.startsWith("org.apache.commons.")
            || binaryName.startsWith("org.apache.logging.")
            || binaryName.startsWith("org.h2.")
            || binaryName.startsWith("org.slf4j.")
            || binaryName.startsWith("ch.qos.logback.")
            || binaryName.startsWith("org.jboss.")
            || binaryName.startsWith("org.eclipse.")
            || binaryName.startsWith("net.bytebuddy.")
            || binaryName.startsWith("org.objectweb.asm.")
            || binaryName.startsWith("org.yaml.snakeyaml.")
            || binaryName.startsWith("com.sun.")
            || binaryName.startsWith("org.w3c.")
            || binaryName.startsWith("org.xml.")
            || binaryName.startsWith("com.triumphinteractive.reload.browser.");
    }

    private static boolean isSpringDynamicInvokingBeanInstance(final Object singleton) {
        if (singleton == null) {
            return false;
        }
        return singleton instanceof org.springframework.beans.factory.config.MethodInvokingBean
            || singleton instanceof org.springframework.beans.factory.config.PropertyPathFactoryBean
            || singleton instanceof org.springframework.beans.factory.config.ServiceLocatorFactoryBean
            || singleton instanceof org.springframework.beans.factory.config.FieldRetrievingFactoryBean;
    }

    private static boolean classHierarchyIsSpringInvokingBean(final String binaryName, final ClassLoader loader) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        pending.add(binaryName.replace('.', '/'));
        while (!pending.isEmpty()) {
            final String internal = pending.removeFirst();
            if (internal == null || "java/lang/Object".equals(internal) || !seen.add(internal)) {
                continue;
            }
            if ("org/springframework/beans/factory/config/MethodInvokingBean".equals(internal)
                || "org/springframework/beans/factory/config/MethodInvokingFactoryBean".equals(internal)
                || "org/springframework/beans/factory/config/PropertyPathFactoryBean".equals(internal)
                || "org/springframework/beans/factory/config/ServiceLocatorFactoryBean".equals(internal)
                || "org/springframework/beans/factory/config/FieldRetrievingFactoryBean".equals(internal)) {
                return true;
            }
            if (seen.size() > 32) {
                return true;
            }
            final byte[] bytes = classBytesOrPlatform(loader, internal);
            if (bytes == null) {
                return true;
            }
            final String[] nextSuper = {null};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version, final int access, final String name,
                        final String signature, final String superName, final String[] interfaces
                    ) {
                        nextSuper[0] = superName;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (nextSuper[0] != null && !"java/lang/Object".equals(nextSuper[0])) {
                pending.add(nextSuper[0]);
            }
        }
        return false;
    }

    private record ResolvedFactoryDef(
        String className,
        Class<?> beanClass,
        String declaredTypeName,
        String factoryMethodName,
        String factoryBeanName,
        Object instanceSupplier
    ) {
    }

    private static ResolvedFactoryDef resolveInheritedFactoryDef(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root
    ) {
        String className = null;
        Class<?> beanClass = null;
        String declaredTypeName = null;
        String factoryMethodName = null;
        String factoryBeanName = null;
        Object instanceSupplier = null;
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (className == null) {
                final boolean[] failed = {false};
                final String localClass = readBeanClassName(current, failed);
                if (failed[0]) {
                    return null;
                }
                if (presentText(localClass)) {
                    className = localClass;
                    if (current instanceof AbstractBeanDefinition definition && definition.hasBeanClass()) {
                        beanClass = definition.getBeanClass();
                    }
                }
            }
            if (factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localMethod = readFactoryMethodName(current, failed);
                if (failed[0]) {
                    return null;
                }
                if (presentText(localMethod)) {
                    factoryMethodName = localMethod;
                }
            }
            if (factoryBeanName == null) {
                final boolean[] failed = {false};
                final String localFactoryBean = readFactoryBeanName(current, failed);
                if (failed[0]) {
                    return null;
                }
                if (presentText(localFactoryBean)) {
                    factoryBeanName = localFactoryBean;
                }
            }
            if (declaredTypeName == null && factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localType = readExplicitProductType(current, failed);
                if (failed[0]) {
                    return null;
                }
                if (localType != null) {
                    declaredTypeName = localType;
                }
            }
            if (instanceSupplier == null) {
                final boolean[] failed = {false};
                final Object supplier = readInstanceSupplier(current, failed);
                if (failed[0]) {
                    return null;
                }
                if (supplier != null) {
                    instanceSupplier = supplier;
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (!presentText(parentName)) {
                return new ResolvedFactoryDef(
                    className, beanClass, declaredTypeName, factoryMethodName, factoryBeanName, instanceSupplier);
            }
            if (!seenParents.add(parentName)) {
                return null;
            }
            current = registeredDefinition(registry, parentName);
        }
        return null;
    }

    private static boolean classHierarchyImplementsFactoryBean(final String binaryName, final ClassLoader loader) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        pending.add(binaryName.replace('.', '/'));
        while (!pending.isEmpty()) {
            final String internal = pending.removeFirst();
            if (internal == null || "java/lang/Object".equals(internal) || !seen.add(internal)) {
                continue;
            }
            if ("org/springframework/beans/factory/FactoryBean".equals(internal)) {
                return true;
            }
            if (seen.size() > 32) {
                return true;
            }
            final byte[] bytes = classBytesOrPlatform(loader, internal);
            if (bytes == null) {
                return true;
            }
            final String[] nextSuper = {null};
            final List<String> nextIfaces = new ArrayList<>();
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version, final int access, final String name,
                        final String signature, final String superName, final String[] interfaces
                    ) {
                        nextSuper[0] = superName;
                        if (interfaces != null) {
                            Collections.addAll(nextIfaces, interfaces);
                        }
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (nextSuper[0] != null && !"java/lang/Object".equals(nextSuper[0])) {
                pending.add(nextSuper[0]);
            }
            for (final String iface : nextIfaces) {
                if (iface != null && !"java/lang/Object".equals(iface)) {
                    pending.add(iface);
                }
            }
        }
        return false;
    }

    private static boolean factoryMethodDeclaredOnlyInExcludedHierarchy(
        final byte[] startBytes,
        final String methodName,
        final ClassLoader loader
    ) {
        final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        queue.add(startBytes);
        boolean foundExcluded = false;
        while (!queue.isEmpty()) {
            final byte[] bytes = queue.removeFirst();
            final String[] internal = {null};
            final String[] superInternal = {null};
            final List<String> ifaces = new ArrayList<>();
            final boolean[] declaredHere = {false};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version, final int access, final String name,
                        final String signature, final String superName, final String[] interfaces
                    ) {
                        internal[0] = name;
                        superInternal[0] = superName;
                        if (interfaces != null) {
                            Collections.addAll(ifaces, interfaces);
                        }
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions
                    ) {
                        if (methodName.equals(name)
                            && (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0) {
                            declaredHere[0] = true;
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (internal[0] == null || !seen.add(internal[0])) {
                continue;
            }
            if (seen.size() > 32) {
                return false;
            }
            final boolean excluded = excludedName(internal[0].replace('/', '.'));
            if (declaredHere[0]) {
                if (!excluded) {
                    return false;
                }
                foundExcluded = true;
            }
            if (superInternal[0] != null && !"java/lang/Object".equals(superInternal[0])) {
                final byte[] next = classBytesOrPlatform(loader, superInternal[0]);
                if (next == null) {
                    return false;
                }
                queue.add(next);
            }
            for (final String iface : ifaces) {
                if (iface != null && !"java/lang/Object".equals(iface)) {
                    final byte[] next = classBytesOrPlatform(loader, iface);
                    if (next == null) {
                        return false;
                    }
                    queue.add(next);
                }
            }
        }
        return foundExcluded;
    }

    private static byte[] classBytesOrPlatform(final ClassLoader loader, final String internal) {
        byte[] bytes = resourceBytes(loader, internal + ".class");
        if (bytes == null) {
            bytes = resourceBytes(ClassLoader.getPlatformClassLoader(), internal + ".class");
        }
        return bytes;
    }

    private static boolean factoryMethodBytecodeProvesNoTargetTouch(
        final byte[] ownerBytes,
        final String factoryMethodName,
        final Class<?> target,
        final ClassLoader loader
    ) {
        if (ownerBytes == null || !presentText(factoryMethodName) || target == null) {
            return false;
        }
        final String targetInternal = target.getName().replace('.', '/');
        final boolean[] found = {false};
        final boolean[] unsafe = {false};
        final List<String> directConstructed = new ArrayList<>();
        final String[] ownerSuper = {null};
        final List<String> ownerInterfaces = new ArrayList<>();
        try {
            new ClassReader(ownerBytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    ownerSuper[0] = superName;
                    if (interfaces != null) {
                        Collections.addAll(ownerInterfaces, interfaces);
                    }
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    if (!factoryMethodName.equals(name)
                        || (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) {
                        return null;
                    }
                    found[0] = true;
                    if (descriptor == null || !descriptor.startsWith("()")) {
                        unsafe[0] = true;
                        return null;
                    }
                    final String ret = objectReturnName(descriptor);
                    if (presentText(ret) && (target.getName().equals(ret) || hierarchyMayContain(target, ret))) {
                        unsafe[0] = true;
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitInsn(final int opcode) {
                            switch (opcode) {
                                case Opcodes.NOP, Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0,
                                    Opcodes.ICONST_1, Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4,
                                    Opcodes.ICONST_5, Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0,
                                    Opcodes.FCONST_1, Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1,
                                    Opcodes.DUP, Opcodes.POP, Opcodes.ARETURN -> { }
                                default -> unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitIntInsn(final int opcode, final int operand) {
                            if (opcode != Opcodes.BIPUSH && opcode != Opcodes.SIPUSH) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int varIndex) {
                            if (varIndex == 0 || (opcode != Opcodes.ALOAD && opcode != Opcodes.ASTORE)) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String t) {
                            if (opcode != Opcodes.NEW || t == null || targetInternal.equals(t)) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitFieldInsn(final int opcode, final String owner, final String fName, final String fDesc) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitMethodInsn(final int opcode, final String owner, final String mName,
                            final String mDesc, final boolean isInterface) {
                            if (isInterface || owner == null || mName == null || mDesc == null
                                || targetInternal.equals(owner) || mDesc.contains("L" + targetInternal + ";")) {
                                unsafe[0] = true;
                                return;
                            }
                            if (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(mName) && "()V".equals(mDesc)) {
                                if (!"java/lang/Object".equals(owner) && !excludedName(owner.replace('/', '.'))) {
                                    directConstructed.add(owner);
                                }
                                return;
                            }
                            if (opcode == Opcodes.INVOKEVIRTUAL && excludedName(owner.replace('/', '.'))
                                && isPrimitiveOrStringVoidSetter(mDesc)) {
                                return;
                            }
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitInvokeDynamicInsn(final String indyName, final String indyDesc,
                            final Handle bsm, final Object... args) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitIincInsn(final int varIndex, final int increment) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitTableSwitchInsn(final int min, final int max, final Label dflt, final Label... lbls) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitLookupSwitchInsn(final Label dflt, final int[] keys, final Label[] lbls) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitMultiANewArrayInsn(final String desc, final int dims) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitTryCatchBlock(final Label start, final Label end, final Label handler, final String exType) {
                            unsafe[0] = true;
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            if (!(value instanceof String || value instanceof Integer || value instanceof Long
                                || value instanceof Float || value instanceof Double)) {
                                unsafe[0] = true;
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        if (!found[0] || unsafe[0]) {
            return false;
        }
        if (hierarchyDeclaresMethod(ownerSuper[0], ownerInterfaces, factoryMethodName, loader)) {
            return false;
        }
        for (final String constructedInternal : directConstructed) {
            if (!trivialNoArgConstructor(constructedInternal, loader)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hierarchyDeclaresMethod(
        final String superInternal,
        final List<String> interfaces,
        final String methodName,
        final ClassLoader loader
    ) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        if (superInternal != null && !"java/lang/Object".equals(superInternal)) {
            pending.add(superInternal);
        }
        for (final String iface : interfaces) {
            if (iface != null && !"java/lang/Object".equals(iface)) {
                pending.add(iface);
            }
        }
        while (!pending.isEmpty()) {
            final String internal = pending.removeFirst();
            if (internal == null || "java/lang/Object".equals(internal) || !seen.add(internal)) {
                continue;
            }
            if (seen.size() > 32) {
                return true;
            }
            byte[] bytes = resourceBytes(loader, internal + ".class");
            if (bytes == null) {
                bytes = resourceBytes(ClassLoader.getPlatformClassLoader(), internal + ".class");
            }
            if (bytes == null) {
                return true;
            }
            final boolean[] declared = {false};
            final String[] nextSuper = {null};
            final List<String> nextIfaces = new ArrayList<>();
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version, final int access, final String name,
                        final String signature, final String superName, final String[] ifaces
                    ) {
                        nextSuper[0] = superName;
                        if (ifaces != null) {
                            Collections.addAll(nextIfaces, ifaces);
                        }
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions
                    ) {
                        if (methodName.equals(name)
                            && (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0) {
                            declared[0] = true;
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (declared[0]) {
                return true;
            }
            if (nextSuper[0] != null && !"java/lang/Object".equals(nextSuper[0])) {
                pending.add(nextSuper[0]);
            }
            for (final String nextIface : nextIfaces) {
                if (nextIface != null && !"java/lang/Object".equals(nextIface)) {
                    pending.add(nextIface);
                }
            }
        }
        return false;
    }

    private static boolean trivialNoArgConstructor(final String internalName, final ClassLoader loader) {
        final byte[] bytes = classFileBytes(loader, internalName.replace('/', '.'));
        if (bytes == null) {
            return false;
        }
        final boolean[] found = {false};
        final boolean[] unsafe = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    if (!"java/lang/Object".equals(superName)) {
                        unsafe[0] = true;
                    }
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    if ("<clinit>".equals(name)) {
                        unsafe[0] = true;
                        return null;
                    }
                    if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                        return null;
                    }
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(final int opcode, final String owner, final String mName,
                            final String mDesc, final boolean isInterface) {
                            if (!(opcode == Opcodes.INVOKESPECIAL && "java/lang/Object".equals(owner)
                                && "<init>".equals(mName) && "()V".equals(mDesc))) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitFieldInsn(final int opcode, final String owner, final String fName, final String fDesc) {
                            if (opcode != Opcodes.PUTFIELD || !internalName.equals(owner)) {
                                unsafe[0] = true;
                            }
                        }

                        @Override
                        public void visitInvokeDynamicInsn(final String indyName, final String indyDesc,
                            final Handle bsm, final Object... args) {
                            unsafe[0] = true;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        return found[0] && !unsafe[0];
    }

    private static boolean plainJavaNonEscapingConstructorUnchanged(
        final Class<?> type,
        final byte[] previousBytes,
        final byte[] currentBytes,
        final Set<String> configuredLifecycle
    ) {
        if (type.getSuperclass() != Object.class || type.getInterfaces().length != 0) {
            return false;
        }
        final ClassBody previousBody = read(previousBytes, type.getClassLoader());
        final ClassBody currentBody = read(currentBytes, type.getClassLoader());
        if (previousBody == null || currentBody == null
            || previousBody.unreadable || currentBody.unreadable
            || !previousBody.lifecycleKeys().isEmpty() || !currentBody.lifecycleKeys().isEmpty()) {
            return false;
        }
        final String expectedInternal = type.getName().replace('.', '/');
        final PlainJavaClassSummary previous = readPlainJavaClassSummary(previousBytes, expectedInternal, configuredLifecycle);
        final PlainJavaClassSummary current = readPlainJavaClassSummary(currentBytes, expectedInternal, configuredLifecycle);
        if (previous == null || current == null) {
            return false;
        }
        return !previous.hasClinit() && !current.hasClinit()
            && !previous.constructors().isEmpty()
            && previous.constructors().equals(current.constructors())
            && previous.staticFields().equals(current.staticFields())
            && previous.staticMethods().equals(current.staticMethods());
    }

    private record PlainJavaConstructorDeclaration(
        int access,
        String descriptor,
        String signature,
        List<String> exceptions,
        List<Object> annotations,
        List<Object> parameterAnnotations,
        List<Object> typeAnnotations,
        List<Object> parameters
    ) {
    }

    private record PlainJavaMethodFingerprint(
        int access,
        String signature,
        List<String> exceptions,
        List<Object> instructions
    ) {
    }

    private record PlainJavaFieldFingerprint(
        int access,
        String signature,
        String valueType,
        Object value
    ) {
    }

    private record PlainJavaClassSummary(
        boolean hasClinit,
        Map<String, PlainJavaMethodFingerprint> constructors,
        Map<String, PlainJavaFieldFingerprint> staticFields,
        Map<String, PlainJavaMethodFingerprint> staticMethods
    ) {
    }

    private static boolean plainJavaStaticStateUnchanged(
        final byte[] previousBytes,
        final byte[] currentBytes,
        final String expectedInternal
    ) {
        final PlainJavaStaticSummary previous = readPlainJavaStaticSummary(previousBytes, expectedInternal);
        final PlainJavaStaticSummary current = readPlainJavaStaticSummary(currentBytes, expectedInternal);
        return previous != null && current != null
            && previous.staticFields().equals(current.staticFields())
            && previous.staticMethods().equals(current.staticMethods());
    }

    private record PlainJavaStaticSummary(
        Map<String, PlainJavaFieldFingerprint> staticFields,
        Map<String, PlainJavaMethodFingerprint> staticMethods
    ) {
    }

    private static PlainJavaStaticSummary readPlainJavaStaticSummary(
        final byte[] bytes,
        final String expectedInternal
    ) {
        final boolean[] invalid = {false};
        final Map<String, PlainJavaFieldFingerprint> staticFields = new LinkedHashMap<>();
        final Map<String, PlainJavaMethodFingerprint> staticMethods = new LinkedHashMap<>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    if (!expectedInternal.equals(name)) {
                        invalid[0] = true;
                    }
                }

                @Override
                public org.objectweb.asm.FieldVisitor visitField(
                    final int access, final String name, final String descriptor,
                    final String signature, final Object value
                ) {
                    if ((access & Opcodes.ACC_STATIC) != 0) {
                        final String key = name + "\0" + descriptor;
                        final String valueType = value == null ? "" : value.getClass().getName();
                        if (staticFields.put(key, new PlainJavaFieldFingerprint(
                            access, signature == null ? "" : signature, valueType, value)) != null) {
                            invalid[0] = true;
                        }
                    }
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    if ((access & Opcodes.ACC_STATIC) == 0 && !"<clinit>".equals(name)) {
                        return null;
                    }
                    final String key = name + "\0" + descriptor;
                    final List<Object> instructions = new ArrayList<>();
                    final List<String> exList = exceptions == null ? List.of() : List.of(exceptions);
                    return structuredInstructionRecorder(instructions, null, () -> {
                        if (staticMethods.put(key, new PlainJavaMethodFingerprint(
                            access, signature == null ? "" : signature, exList, List.copyOf(instructions))) != null) {
                            invalid[0] = true;
                        }
                    });
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
        return invalid[0] ? null : new PlainJavaStaticSummary(staticFields, staticMethods);
    }

    private static boolean constructorDeclarationsEqual(
        final byte[] previousBytes,
        final byte[] currentBytes,
        final String expectedInternal
    ) {
        final Map<String, PlainJavaConstructorDeclaration> previous =
            readConstructorDeclarations(previousBytes, expectedInternal);
        final Map<String, PlainJavaConstructorDeclaration> current =
            readConstructorDeclarations(currentBytes, expectedInternal);
        return previous != null && current != null && !previous.isEmpty() && previous.equals(current);
    }

    private static Map<String, PlainJavaConstructorDeclaration> readConstructorDeclarations(
        final byte[] bytes,
        final String expectedInternal
    ) {
        final boolean[] invalid = {false};
        final Map<String, PlainJavaConstructorDeclaration> declarations = new LinkedHashMap<>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    if (!expectedInternal.equals(name)) {
                        invalid[0] = true;
                    }
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    if (!"<init>".equals(name)) {
                        return null;
                    }
                    final List<Object> annotations = new ArrayList<>();
                    final List<Object> parameterAnnotations = new ArrayList<>();
                    final List<Object> typeAnnotations = new ArrayList<>();
                    final List<Object> parameters = new ArrayList<>();
                    final List<String> exList = exceptions == null ? List.of() : List.of(exceptions);
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitParameter(final String paramName, final int paramAccess) {
                            parameters.add(List.of(paramName == null ? "" : paramName, paramAccess));
                        }

                        @Override
                        public AnnotationVisitor visitAnnotation(final String desc, final boolean visible) {
                            final List<Object> values = new ArrayList<>();
                            annotations.add(List.of(visible, desc == null ? "" : desc, values));
                            return structuredAnnotationCapture(values);
                        }

                        @Override
                        public AnnotationVisitor visitParameterAnnotation(
                            final int parameter, final String desc, final boolean visible
                        ) {
                            final List<Object> values = new ArrayList<>();
                            parameterAnnotations.add(List.of(parameter, visible, desc == null ? "" : desc, values));
                            return structuredAnnotationCapture(values);
                        }

                        @Override
                        public AnnotationVisitor visitTypeAnnotation(
                            final int typeRef, final org.objectweb.asm.TypePath typePath,
                            final String desc, final boolean visible
                        ) {
                            final List<Object> values = new ArrayList<>();
                            typeAnnotations.add(List.of(
                                typeRef, typePath == null ? "" : typePath.toString(), visible,
                                desc == null ? "" : desc, values));
                            return structuredAnnotationCapture(values);
                        }

                        @Override
                        public void visitEnd() {
                            final PlainJavaConstructorDeclaration decl = new PlainJavaConstructorDeclaration(
                                access, descriptor == null ? "" : descriptor, signature == null ? "" : signature,
                                exList, List.copyOf(annotations), List.copyOf(parameterAnnotations),
                                List.copyOf(typeAnnotations), List.copyOf(parameters));
                            if (declarations.put(decl.descriptor(), decl) != null) {
                                invalid[0] = true;
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
        return invalid[0] ? null : declarations;
    }

    private static AnnotationVisitor structuredAnnotationCapture(final List<Object> target) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(final String name, final Object value) {
                target.add(List.of("V", name == null ? "" : name, structuredValue(value)));
            }

            @Override
            public void visitEnum(final String name, final String descriptor, final String value) {
                target.add(List.of("E", name == null ? "" : name,
                    descriptor == null ? "" : descriptor, value == null ? "" : value));
            }

            @Override
            public AnnotationVisitor visitAnnotation(final String name, final String descriptor) {
                final List<Object> nested = new ArrayList<>();
                target.add(List.of("A", name == null ? "" : name, descriptor == null ? "" : descriptor, nested));
                return structuredAnnotationCapture(nested);
            }

            @Override
            public AnnotationVisitor visitArray(final String name) {
                final List<Object> elements = new ArrayList<>();
                target.add(List.of("R", name == null ? "" : name, elements));
                return structuredAnnotationCapture(elements);
            }
        };
    }

    private static Object structuredValue(final Object value) {
        if (value == null) {
            return "null";
        }
        if (value.getClass().isArray()) {
            final int length = Array.getLength(value);
            final List<Object> items = new ArrayList<>(length + 1);
            items.add(value.getClass().getName());
            for (int i = 0; i < length; i++) {
                items.add(structuredValue(Array.get(value, i)));
            }
            return List.copyOf(items);
        }
        if (value instanceof ConstantDynamic dynamic) {
            final List<Object> args = new ArrayList<>(dynamic.getBootstrapMethodArgumentCount());
            for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                args.add(structuredValue(dynamic.getBootstrapMethodArgument(i)));
            }
            return List.of("CD", dynamic.getName(), dynamic.getDescriptor(),
                structuredValue(dynamic.getBootstrapMethod()), List.copyOf(args));
        }
        if (value instanceof Handle handle) {
            return List.of("H", handle.getTag(), handle.getOwner(), handle.getName(),
                handle.getDesc(), handle.isInterface());
        }
        return List.of(value.getClass().getName(), value);
    }

    private static Map<String, PlainJavaMethodFingerprint> readPlainJavaMethodFingerprints(
        final byte[] bytes,
        final String expectedInternal
    ) {
        final boolean[] invalid = {false};
        final Map<String, PlainJavaMethodFingerprint> result = new LinkedHashMap<>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version, final int access, final String name,
                    final String signature, final String superName, final String[] interfaces
                ) {
                    if (!expectedInternal.equals(name)) {
                        invalid[0] = true;
                    }
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    final List<Object> instructions = new ArrayList<>();
                    final List<String> exList = exceptions == null ? List.of() : List.of(exceptions);
                    return structuredInstructionRecorder(instructions, null, () ->
                        result.put(name + '\0' + descriptor, new PlainJavaMethodFingerprint(
                            access, signature == null ? "" : signature, exList, List.copyOf(instructions))));
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
        return invalid[0] ? null : result;
    }

    private static MethodVisitor structuredInstructionRecorder(
        final List<Object> instructions,
        final PlainJavaInitEscapeVerifier escapeVerifier,
        final Runnable onEnd
    ) {
        return new MethodVisitor(Opcodes.ASM9) {
            private final Map<Label, Integer> labels = new IdentityHashMap<>();

            private int labelId(final Label label) {
                return labels.computeIfAbsent(label, ignored -> labels.size());
            }

            @Override
            public void visitInsn(final int opcode) {
                if (instructions != null) {
                    instructions.add(List.of("I", opcode));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitInsn(opcode);
                }
            }

            @Override
            public void visitIntInsn(final int opcode, final int operand) {
                if (instructions != null) {
                    instructions.add(List.of("N", opcode, operand));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitIntInsn(opcode, operand);
                }
            }

            @Override
            public void visitVarInsn(final int opcode, final int varIndex) {
                if (instructions != null) {
                    instructions.add(List.of("V", opcode, varIndex));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitVarInsn(opcode, varIndex);
                }
            }

            @Override
            public void visitTypeInsn(final int opcode, final String t) {
                if (instructions != null) {
                    instructions.add(List.of("T", opcode, t == null ? "" : t));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitTypeInsn(opcode, t);
                }
            }

            @Override
            public void visitFieldInsn(final int opcode, final String owner, final String fName, final String fDesc) {
                if (instructions != null) {
                    instructions.add(List.of("F", opcode, owner == null ? "" : owner,
                        fName == null ? "" : fName, fDesc == null ? "" : fDesc));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitFieldInsn(opcode, owner, fDesc);
                }
            }

            @Override
            public void visitMethodInsn(final int opcode, final String owner, final String mName,
                final String mDesc, final boolean isInterface) {
                if (instructions != null) {
                    instructions.add(List.of("M", opcode, owner == null ? "" : owner,
                        mName == null ? "" : mName, mDesc == null ? "" : mDesc, isInterface));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitMethodInsn(opcode, owner, mName, mDesc);
                }
            }

            @Override
            public void visitInvokeDynamicInsn(final String indyName, final String indyDesc,
                final Handle bsm, final Object... args) {
                if (instructions != null) {
                    final List<Object> structuredArgs = new ArrayList<>(args == null ? 0 : args.length);
                    if (args != null) {
                        for (final Object arg : args) {
                            structuredArgs.add(structuredValue(arg));
                        }
                    }
                    instructions.add(List.of("D", indyName == null ? "" : indyName,
                        indyDesc == null ? "" : indyDesc, structuredValue(bsm), List.copyOf(structuredArgs)));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.fail();
                }
            }

            @Override
            public void visitJumpInsn(final int opcode, final Label label) {
                if (instructions != null) {
                    instructions.add(List.of("J", opcode, labelId(label)));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.fail();
                }
            }

            @Override
            public void visitLabel(final Label label) {
                if (instructions != null) {
                    instructions.add(List.of("L", labelId(label)));
                }
            }

            @Override
            public void visitLdcInsn(final Object value) {
                if (instructions != null) {
                    instructions.add(List.of("C", structuredValue(value)));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitLdcInsn(value);
                }
            }

            @Override
            public void visitIincInsn(final int varIndex, final int increment) {
                if (instructions != null) {
                    instructions.add(List.of("INC", varIndex, increment));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.visitIincInsn(varIndex);
                }
            }

            @Override
            public void visitTableSwitchInsn(final int min, final int max, final Label dflt, final Label... lbls) {
                if (instructions != null) {
                    final List<Integer> targetIds = new ArrayList<>(lbls == null ? 0 : lbls.length);
                    if (lbls != null) {
                        for (final Label l : lbls) {
                            targetIds.add(labelId(l));
                        }
                    }
                    instructions.add(List.of("TS", min, max, labelId(dflt), List.copyOf(targetIds)));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.fail();
                }
            }

            @Override
            public void visitLookupSwitchInsn(final Label dflt, final int[] keys, final Label[] lbls) {
                if (instructions != null) {
                    final List<Integer> keyList = new ArrayList<>(keys == null ? 0 : keys.length);
                    if (keys != null) {
                        for (final int k : keys) {
                            keyList.add(k);
                        }
                    }
                    final List<Integer> targetIds = new ArrayList<>(lbls == null ? 0 : lbls.length);
                    if (lbls != null) {
                        for (final Label l : lbls) {
                            targetIds.add(labelId(l));
                        }
                    }
                    instructions.add(List.of("LS", labelId(dflt), List.copyOf(keyList), List.copyOf(targetIds)));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.fail();
                }
            }

            @Override
            public void visitMultiANewArrayInsn(final String desc, final int dims) {
                if (instructions != null) {
                    instructions.add(List.of("MA", desc == null ? "" : desc, dims));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.fail();
                }
            }

            @Override
            public void visitTryCatchBlock(final Label start, final Label end, final Label handler, final String exType) {
                if (instructions != null) {
                    instructions.add(List.of("TC", labelId(start), labelId(end), labelId(handler),
                        exType == null ? "" : exType));
                }
                if (escapeVerifier != null) {
                    escapeVerifier.fail();
                }
            }

            @Override
            public void visitEnd() {
                onEnd.run();
            }
        };
    }

    private static PlainJavaClassSummary readPlainJavaClassSummary(
        final byte[] bytes,
        final String expectedInternal,
        final Set<String> configuredLifecycle
    ) {
        final boolean[] invalid = {false};
        final boolean[] hasClinit = {false};
        final Map<String, PlainJavaMethodFingerprint> constructors = new LinkedHashMap<>();
        final Map<String, PlainJavaFieldFingerprint> staticFields = new LinkedHashMap<>();
        final Map<String, PlainJavaMethodFingerprint> staticMethods = new LinkedHashMap<>();
        final Set<String> configuredBareNames = new LinkedHashSet<>();
        for (final String configured : configuredLifecycle) {
            if (configured == null || configured.isEmpty() || configured.charAt(0) == '<') {
                return null;
            }
            final int dot = configured.lastIndexOf('.');
            if (dot > 0 && dot < configured.length() - 1) {
                final String owner = configured.substring(0, dot);
                if (!expectedInternal.replace('/', '.').equals(owner)) {
                    return null;
                }
                configuredBareNames.add(configured.substring(dot + 1));
            } else {
                configuredBareNames.add(configured);
            }
        }
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superName,
                    final String[] interfaces
                ) {
                    if (!expectedInternal.equals(name) || !"java/lang/Object".equals(superName)
                        || (interfaces != null && interfaces.length > 0)) {
                        invalid[0] = true;
                    }
                }

                @Override
                public org.objectweb.asm.FieldVisitor visitField(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final Object value
                ) {
                    if ((access & Opcodes.ACC_STATIC) != 0) {
                        staticFields.put(name + '\0' + descriptor, new PlainJavaFieldFingerprint(
                            access, signature == null ? "" : signature,
                            value == null ? "null" : value.getClass().getName(),
                            value == null ? "null" : structuredValue(value)));
                    }
                    return new org.objectweb.asm.FieldVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(final String desc, final boolean visible) {
                            if (injectionOrLifecycle(desc)) {
                                invalid[0] = true;
                            }
                            return null;
                        }
                    };
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if ("<clinit>".equals(name)) {
                        hasClinit[0] = true;
                        invalid[0] = true;
                        return null;
                    }
                    if ("afterPropertiesSet".equals(name) || "destroy".equals(name)
                        || configuredBareNames.contains(name)) {
                        invalid[0] = true;
                        return null;
                    }
                    if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) == 0
                        && name != null && name.startsWith("set") && name.length() > 3
                        && descriptor != null && Type.getArgumentTypes(descriptor).length == 1) {
                        invalid[0] = true;
                        return null;
                    }
                    final boolean isInit = "<init>".equals(name);
                    final boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
                    if (isInit) {
                        for (final Type arg : Type.getArgumentTypes(descriptor)) {
                            if (arg.getSort() == Type.OBJECT && expectedInternal.equals(arg.getInternalName())) {
                                invalid[0] = true;
                                return null;
                            }
                        }
                    }
                    final List<Object> instructions = (isInit || isStatic) ? new ArrayList<>() : null;
                    final List<String> exList = exceptions == null ? List.of() : List.of(exceptions);
                    final PlainJavaInitEscapeVerifier escapeVerifier = isInit
                        ? new PlainJavaInitEscapeVerifier(expectedInternal) : null;
                    final MethodVisitor recorder = structuredInstructionRecorder(instructions, escapeVerifier, () -> {
                        if (isInit) {
                            if (escapeVerifier == null || !escapeVerifier.valid() || !escapeVerifier.returned()) {
                                invalid[0] = true;
                            } else {
                                constructors.put(descriptor, new PlainJavaMethodFingerprint(
                                    access, signature == null ? "" : signature, exList, List.copyOf(instructions)));
                            }
                        } else if (isStatic) {
                            staticMethods.put(name + '\0' + descriptor, new PlainJavaMethodFingerprint(
                                access, signature == null ? "" : signature, exList, List.copyOf(instructions)));
                        }
                    });
                    return new MethodVisitor(Opcodes.ASM9, recorder) {
                        @Override
                        public AnnotationVisitor visitAnnotation(final String desc, final boolean visible) {
                            if (injectionOrLifecycle(desc)) {
                                invalid[0] = true;
                            }
                            return null;
                        }

                        @Override
                        public AnnotationVisitor visitParameterAnnotation(
                            final int parameter, final String desc, final boolean visible
                        ) {
                            if (injectionOrLifecycle(desc)) {
                                invalid[0] = true;
                            }
                            return null;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
        return invalid[0] ? null : new PlainJavaClassSummary(hasClinit[0], constructors, staticFields, staticMethods);
    }

    private static final class PlainJavaInitEscapeVerifier {
        private final String ownerInternal;
        private final ArrayDeque<Boolean> stack = new ArrayDeque<>();
        private final Map<Integer, Boolean> locals = new LinkedHashMap<>();
        private boolean failed;
        private boolean returned;
        private boolean superInitCalled;

        private PlainJavaInitEscapeVerifier(final String ownerInternal) {
            this.ownerInternal = ownerInternal;
            locals.put(0, Boolean.TRUE);
        }

        void fail() {
            failed = true;
        }

        boolean valid() {
            return !failed && superInitCalled && stack.isEmpty();
        }

        boolean returned() {
            return returned;
        }

        private boolean pop() {
            if (stack.isEmpty()) {
                failed = true;
                return true;
            }
            return stack.removeLast();
        }

        private void push(final boolean tainted) {
            stack.addLast(tainted);
        }

        private void popUntainted(final int slots) {
            for (int i = 0; i < slots; i++) {
                if (pop()) {
                    failed = true;
                }
            }
        }

        void visitInsn(final int opcode) {
            if (failed || returned) {
                failed = true;
                return;
            }
            switch (opcode) {
                case Opcodes.NOP -> { }
                case Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> push(false);
                case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0, Opcodes.DCONST_1 -> {
                    push(false);
                    push(false);
                }
                case Opcodes.POP -> pop();
                case Opcodes.POP2 -> {
                    pop();
                    pop();
                }
                case Opcodes.DUP -> {
                    final boolean top = pop();
                    push(top);
                    push(top);
                }
                case Opcodes.SWAP -> {
                    final boolean first = pop();
                    final boolean second = pop();
                    push(first);
                    push(second);
                }
                case Opcodes.IALOAD, Opcodes.FALOAD, Opcodes.AALOAD, Opcodes.BALOAD,
                    Opcodes.CALOAD, Opcodes.SALOAD -> {
                    popUntainted(2);
                    push(false);
                }
                case Opcodes.LALOAD, Opcodes.DALOAD -> {
                    popUntainted(2);
                    push(false);
                    push(false);
                }
                case Opcodes.IASTORE, Opcodes.FASTORE, Opcodes.AASTORE, Opcodes.BASTORE,
                    Opcodes.CASTORE, Opcodes.SASTORE -> popUntainted(3);
                case Opcodes.LASTORE, Opcodes.DASTORE -> popUntainted(4);
                case Opcodes.ARRAYLENGTH -> {
                    popUntainted(1);
                    push(false);
                }
                case Opcodes.RETURN -> returned = true;
                default -> failed = true;
            }
        }

        void visitIntInsn(final int opcode, final int operand) {
            if (failed || returned) {
                failed = true;
                return;
            }
            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                push(false);
            } else if (opcode == Opcodes.NEWARRAY) {
                popUntainted(1);
                push(false);
            } else {
                failed = true;
            }
        }

        void visitVarInsn(final int opcode, final int varIndex) {
            if (failed || returned) {
                failed = true;
                return;
            }
            switch (opcode) {
                case Opcodes.ALOAD -> push(Boolean.TRUE.equals(locals.get(varIndex)));
                case Opcodes.ASTORE -> {
                    if (varIndex == 0) {
                        failed = true;
                        return;
                    }
                    locals.put(varIndex, pop());
                }
                case Opcodes.ILOAD, Opcodes.FLOAD -> push(false);
                case Opcodes.LLOAD, Opcodes.DLOAD -> {
                    push(false);
                    push(false);
                }
                case Opcodes.ISTORE, Opcodes.FSTORE -> {
                    if (varIndex == 0) {
                        failed = true;
                        return;
                    }
                    popUntainted(1);
                    locals.put(varIndex, false);
                }
                case Opcodes.LSTORE, Opcodes.DSTORE -> {
                    if (varIndex == 0) {
                        failed = true;
                        return;
                    }
                    popUntainted(2);
                    locals.put(varIndex, false);
                    locals.put(varIndex + 1, false);
                }
                default -> failed = true;
            }
        }

        void visitIincInsn(final int varIndex) {
            if (failed || returned || varIndex == 0 || Boolean.TRUE.equals(locals.get(varIndex))) {
                failed = true;
            }
        }

        void visitTypeInsn(final int opcode, final String type) {
            if (failed || returned || type == null) {
                failed = true;
                return;
            }
            switch (opcode) {
                case Opcodes.NEW -> {
                    if (ownerInternal.equals(type)) {
                        failed = true;
                        return;
                    }
                    push(false);
                }
                case Opcodes.ANEWARRAY, Opcodes.CHECKCAST, Opcodes.INSTANCEOF -> {
                    popUntainted(1);
                    push(false);
                }
                default -> failed = true;
            }
        }

        void visitFieldInsn(final int opcode, final String owner, final String desc) {
            if (failed || returned || owner == null || desc == null) {
                failed = true;
                return;
            }
            final int size = Type.getType(desc).getSize();
            switch (opcode) {
                case Opcodes.GETSTATIC -> {
                    for (int i = 0; i < size; i++) {
                        push(false);
                    }
                }
                case Opcodes.PUTSTATIC -> popUntainted(size);
                case Opcodes.GETFIELD -> {
                    final boolean receiverTainted = pop();
                    if (receiverTainted && !ownerInternal.equals(owner)) {
                        failed = true;
                        return;
                    }
                    for (int i = 0; i < size; i++) {
                        push(false);
                    }
                }
                case Opcodes.PUTFIELD -> {
                    popUntainted(size);
                    final boolean receiverTainted = pop();
                    if (receiverTainted && !ownerInternal.equals(owner)) {
                        failed = true;
                    }
                }
                default -> failed = true;
            }
        }

        void visitMethodInsn(final int opcode, final String owner, final String name, final String desc) {
            if (failed || returned || owner == null || name == null || desc == null) {
                failed = true;
                return;
            }
            if (ownerInternal.equals(owner)) {
                failed = true;
                return;
            }
            final Type[] argTypes = Type.getArgumentTypes(desc);
            int argSlots = 0;
            for (final Type arg : argTypes) {
                argSlots += arg.getSize();
            }
            popUntainted(argSlots);
            if (opcode != Opcodes.INVOKESTATIC) {
                final boolean receiverTainted = pop();
                if (receiverTainted) {
                    if (!superInitCalled && opcode == Opcodes.INVOKESPECIAL && "java/lang/Object".equals(owner)
                        && "<init>".equals(name) && "()V".equals(desc)) {
                        superInitCalled = true;
                    } else {
                        failed = true;
                        return;
                    }
                }
            }
            final Type returnType = Type.getReturnType(desc);
            for (int i = 0; i < returnType.getSize(); i++) {
                push(false);
            }
        }

        void visitLdcInsn(final Object value) {
            if (failed || returned || value == null || value instanceof ConstantDynamic || value instanceof Handle) {
                failed = true;
                return;
            }
            if (value instanceof Type t) {
                if (t.getSort() == Type.METHOD || ownerInternal.equals(t.getInternalName())
                    || (t.getSort() == Type.ARRAY && ownerInternal.equals(t.getElementType().getInternalName()))) {
                    failed = true;
                    return;
                }
                push(false);
                return;
            }
            if (value instanceof Long || value instanceof Double) {
                push(false);
                push(false);
            } else {
                push(false);
            }
        }
    }

    static boolean initializerChanged(final Class<?> type, final byte[] previousBytes) {
        return initializerChanged(type, previousBytes, Set.of());
    }

    static boolean initializerChanged(
        final Class<?> type,
        final byte[] previousBytes,
        final Set<String> configuredLifecycle
    ) {
        if (type == null || excluded(type)) {
            return false;
        }
        if (configuredLifecycle != null && configuredLifecycle.contains(UNPROVED_CONFIGURED_LIFECYCLE)) {
            return true;
        }
        final InitView current = readInit(type, configuredLifecycle == null ? Set.of() : configuredLifecycle);
        if (current.unprovable) {
            return true;
        }
        if (current.reachable.isEmpty() && current.companions.isEmpty() && current.externalLifecycle.isEmpty()
            && !current.initializerPresent) {
            return superclassInitializerChanged(type);
        }
        final ClassBody previous = previousBytes == null ? null : read(previousBytes, type.getClassLoader());
        if (previous == null) {
            if (current.leaf != null && current.leaf.declaresInstanceField()) {
                return true;
            }
            return !current.reachable.isEmpty() || !current.companions.isEmpty()
                || instanceFieldStoredInInitializer(current.leaf)
                || superclassInitializerChanged(type)
                || interfaceLifecycleChanged(type, current);
        }
        if (previous.initializerUnprovable || !current.leaf.initializerBody.equals(previous.initializerBody)
            || superclassInitializerChanged(type)) {
            return true;
        }
        final Set<String> names = new LinkedHashSet<>(current.reachable);
        names.addAll(previous.initReachable);
        if (current.leaf != null) {
            names.addAll(current.leaf.initReachable());
        }
        for (final String name : names) {
            final String currentBody = current.body(name);
            if (previous.bodies.containsKey(name)) {
                final String previousBody = previous.body(name);
                if (currentBody == null || previousBody == null
                    || current.unprovable(name)
                    || previous.unprovable(name)
                    || !currentBody.equals(previousBody)) {
                    return true;
                }
                continue;
            }
            if (current.leaf != null && current.leaf.bodies.containsKey(name)) {
                return true;
            }
            final SavedSuperclassBody saved = savedSuperclassBody(type, name);
            if (saved.notApplication) {
                continue;
            }
            if (!saved.proved || currentBody == null || current.unprovable(name) || !currentBody.equals(saved.body)) {
                return true;
            }
        }
        return interfaceLifecycleChanged(type, current)
            || companionUnproved(type, current.leaf, previous, current.companions);
    }

    static boolean unprovedStoredChange(final Class<?> type, final byte[] previousBytes) {
        return unprovedStoredChange(type, previousBytes, null);
    }

    static boolean unprovedStoredChange(
        final Class<?> type,
        final byte[] previousBytes,
        final BeanDefinitionRegistry registry
    ) {
        if (type == null || previousBytes == null) {
            return false;
        }
        final byte[] live = currentBytes(type);
        if (live == null) {
            return true;
        }
        final Map<String, StoredMethod> current = storedMethods(live, type.getClassLoader());
        final Map<String, StoredMethod> previous = storedMethods(previousBytes, type.getClassLoader());
        if (current == null || previous == null) {
            return true;
        }
        final Set<String> keys = new LinkedHashSet<>();
        keys.addAll(current.keySet());
        keys.addAll(previous.keySet());
        for (final String key : keys) {
            final StoredMethod now = current.get(key);
            final StoredMethod before = previous.get(key);
            if (now != null && before != null && now.sameShape(before)) {
                continue;
            }
            if (!pureActionOrEvidence(type, now, before, registry)) {
                return true;
            }
        }
        return false;
    }

    private static boolean pureActionOrEvidence(
        final Class<?> type,
        final StoredMethod now,
        final StoredMethod before,
        final BeanDefinitionRegistry registry
    ) {
        if (now == null) {
            return false;
        }
        if (before == null) {
            return addedMethodProved(type, now);
        }
        if (now.invoke || before.invoke
            || now.writesInstanceField || before.writesInstanceField
            || !now.representable || !before.representable) {
            return false;
        }
        final String name = now.name;
        if ("<init>".equals(name) || "<clinit>".equals(name) || METADATA_GETTERS.contains(name)
            || "afterPropertiesSet".equals(name) || singletonCallback(now.access, name, now.descriptor)
            || now.lifecycle || before.lifecycle) {
            return false;
        }
        if (frameworkCallback(type, name, now.descriptor)) {
            return false;
        }
        if (processorCaptures(type, name, registry) || factoryMethodCaptures(type, name, registry)
            || beanDefinitionExpressionUnproved(registry)) {
            return false;
        }
        if ("evidence".equals(name)) {
            return !controllerSupplierUnproved(type, registry);
        }
        return (now.access & Opcodes.ACC_PUBLIC) != 0
            && (now.access & Opcodes.ACC_STATIC) == 0
            && (now.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) == 0
            && !controllerSupplierUnproved(type, registry);
    }

    private static boolean beanDefinitionExpressionUnproved(final BeanDefinitionRegistry registry) {
        if (registry == null) {
            return false;
        }
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current instanceof BeanDefinitionRegistry definitions) {
            if (!seen.add(definitions) || examined >= 8) {
                return true;
            }
            examined++;
            if (registryExpressionsUnproved(definitions)) {
                return true;
            }
            if (current instanceof HierarchicalBeanFactory hierarchy
                && hierarchy.getParentBeanFactory() instanceof BeanDefinitionRegistry parent) {
                current = parent;
            } else {
                break;
            }
        }
        return false;
    }

    private static boolean registryExpressionsUnproved(final BeanDefinitionRegistry registry) {
        final String[] names;
        try {
            names = registry.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
        if (names == null) {
            return true;
        }
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final String beanName : names) {
            if (beanName == null) {
                continue;
            }
            final BeanDefinition definition;
            try {
                definition = registry.getBeanDefinition(beanName);
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            if (definition != null && definitionValuesUnproved(definition, seen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean definitionValuesUnproved(final BeanDefinition definition, final Set<Object> seen) {
        if (!seen.add(definition)) {
            return false;
        }
        try {
            final MutablePropertyValues properties = definition.getPropertyValues();
            if (properties != null) {
                for (final PropertyValue property : properties.getPropertyValueList()) {
                    if (property != null && storedValueUnproved(property.getValue(), seen)) {
                        return true;
                    }
                }
            }
            final ConstructorArgumentValues arguments = definition.getConstructorArgumentValues();
            if (arguments != null && !arguments.isEmpty()) {
                final List<ConstructorArgumentValues.ValueHolder> holders =
                    new ArrayList<>(arguments.getGenericArgumentValues());
                holders.addAll(arguments.getIndexedArgumentValues().values());
                for (final ConstructorArgumentValues.ValueHolder holder : holders) {
                    if (holder != null && storedValueUnproved(holder.getValue(), seen)) {
                        return true;
                    }
                }
            }
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
        return false;
    }

    private static boolean storedValueUnproved(final Object value, final Set<Object> seen) {
        if (value == null || value instanceof BeanReference) {
            return false;
        }
        if (value instanceof Expression) {
            return true;
        }
        if (value instanceof String text) {
            return spelText(text);
        }
        if (value instanceof TypedStringValue typed) {
            return spelText(typed.getValue());
        }
        if (value instanceof PropertyValue property) {
            return storedValueUnproved(property.getValue(), seen);
        }
        if (value instanceof ConstructorArgumentValues.ValueHolder holder) {
            return storedValueUnproved(holder.getValue(), seen);
        }
        if (value instanceof BeanDefinition definition) {
            return definitionValuesUnproved(definition, seen);
        }
        if (value instanceof BeanDefinitionHolder holder) {
            return holder.getBeanDefinition() != null && storedValueUnproved(holder.getBeanDefinition(), seen);
        }
        if (value instanceof Map<?, ?> map) {
            if (!seen.add(map)) {
                return false;
            }
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                if (storedValueUnproved(entry.getKey(), seen) || storedValueUnproved(entry.getValue(), seen)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Iterable<?> items) {
            if (!seen.add(value)) {
                return false;
            }
            for (final Object item : items) {
                if (storedValueUnproved(item, seen)) {
                    return true;
                }
            }
            return false;
        }
        if (value.getClass().isArray()) {
            if (!seen.add(value)) {
                return false;
            }
            final int length = Array.getLength(value);
            for (int index = 0; index < length; index++) {
                if (storedValueUnproved(Array.get(value, index), seen)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean spelText(final String text) {
        if (text == null) {
            return false;
        }
        for (int index = 0; index < text.length() - 1; index++) {
            if (text.charAt(index) == '#' && text.charAt(index + 1) == '{') {
                return true;
            }
        }
        return false;
    }

    private static boolean factoryMethodCaptures(
        final Class<?> type, final String methodName, final BeanDefinitionRegistry registry
    ) {
        if (type == null || registry == null || !presentText(methodName)) {
            return false;
        }
        final String[] names;
        try {
            names = registry.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
        if (names == null) {
            return true;
        }
        for (final String beanName : names) {
            if (beanName != null && factoryCaptures(registry, beanName, type, methodName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean factoryCaptures(
        final BeanDefinitionRegistry registry, final String beanName, final Class<?> type, final String methodName
    ) {
        try {
            final BeanDefinition definition = registry.getBeanDefinition(beanName);
            if (definition == null || definition.isAbstract()) {
                return false;
            }
            final String factoryMethod = definition.getFactoryMethodName();
            if (!presentText(factoryMethod)) {
                return false;
            }
            final String factoryBean = definition.getFactoryBeanName();
            final String owner = presentText(factoryBean)
                ? owningClassName(registry, factoryBean) : definition.getBeanClassName();
            final byte[] bytes = presentText(owner) ? classFileBytes(type.getClassLoader(), owner) : null;
            if (bytes == null) {
                return true;
            }
            final boolean argumentGate = factoryArgumentCanBeController(definition, registry, type);
            return factoryOverloadsCapture(
                type.getClassLoader(), bytes, factoryMethod, type, methodName, argumentGate);
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
    }

    private static boolean factoryOverloadsCapture(
        final ClassLoader loader, final byte[] bytes, final String methodName, final Class<?> controller,
        final String changed, final boolean argumentGate
    ) {
        final Set<String> overridden = new LinkedHashSet<>();
        byte[] current = bytes;
        boolean sawCandidate = false;
        for (int depth = 0; depth < 8; depth++) {
            if (current == null) {
                return true;
            }
            final List<FactorySignature> signatures;
            final String superName;
            try {
                signatures = factorySignatures(current, methodName);
                superName = new ClassReader(current).getSuperName();
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            for (final FactorySignature signature : signatures) {
                if (overridden.contains(signature.descriptor()) || !concreteFactory(signature.access())) {
                    continue;
                }
                sawCandidate = true;
                if (argumentGate && !factoryDescriptorCanReceive(signature.descriptor(), controller)) {
                    return true;
                }
                if (factoryBodyCaptures(
                    current, methodName, signature.descriptor(), controller, changed, argumentGate)) {
                    return true;
                }
            }
            for (final FactorySignature signature : signatures) {
                overridden.add(signature.descriptor());
            }
            if (!presentText(superName) || "java/lang/Object".equals(superName)) {
                return !sawCandidate;
            }
            current = classFileBytes(loader, superName.replace('/', '.'));
        }
        return true;
    }

    private static List<FactorySignature> factorySignatures(final byte[] bytes, final String methodName) {
        final List<FactorySignature> found = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                if (methodName.equals(name) && descriptor != null) {
                    found.add(new FactorySignature(access, descriptor));
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return found;
    }

    private static boolean concreteFactory(final int access) {
        return (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0;
    }

    private static boolean factoryDescriptorClean(final String descriptor, final Class<?> controller) {
        return factoryHasNoArguments(descriptor)
            && !factoryDescriptorCanReceive(descriptor, controller)
            && !factoryReturnCanHold(controller, descriptor);
    }

    private static boolean factoryHasNoArguments(final String descriptor) {
        final int open = descriptor == null ? -1 : descriptor.indexOf('(');
        final int close = open < 0 ? -1 : descriptor.indexOf(')', open + 1);
        return open >= 0 && close == open + 1;
    }

    private static boolean factoryDescriptorCanReceive(final String descriptor, final Class<?> controller) {
        if (descriptor == null || controller == null) {
            return true;
        }
        final int end = descriptor.lastIndexOf(')');
        if (end < 0) {
            return true;
        }
        final String arguments = descriptor.substring(0, end);
        final String internal = controller.getName().replace('.', '/');
        return arguments.contains("L" + internal + ";") || arguments.contains("Ljava/lang/Object;");
    }

    private record FactorySignature(int access, String descriptor) {
    }

    private static boolean delegatedApplicationOwner(final String owner) {
        if (owner == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        return !owner.startsWith("java/")
            && !owner.startsWith("javax/")
            && !owner.startsWith("jdk/")
            && !owner.startsWith("sun/")
            && !owner.startsWith("com/sun/")
            && !owner.startsWith("org/springframework/")
            && !owner.startsWith("org/apache/commons/logging/")
            && !owner.startsWith("org/slf4j/")
            && !owner.startsWith("groovy/")
            && !owner.startsWith("org/codehaus/groovy/");
    }

    private static boolean factoryArgumentCanBeController(
        final BeanDefinition definition, final BeanDefinitionRegistry registry, final Class<?> type
    ) {
        final ConstructorArgumentValues values = definition.getConstructorArgumentValues();
        if (values == null || values.isEmpty()) {
            return false;
        }
        final List<ConstructorArgumentValues.ValueHolder> holders =
            new ArrayList<>(values.getGenericArgumentValues());
        holders.addAll(values.getIndexedArgumentValues().values());
        for (final ConstructorArgumentValues.ValueHolder holder : holders) {
            final Object value = holder == null ? null : holder.getValue();
            if (type.isInstance(value)) {
                return true;
            }
            if (value instanceof RuntimeBeanReference reference) {
                final String owner = owningClassName(registry, reference.getBeanName());
                if (type.getName().equals(owner) || !presentText(owner) || UNRESOLVED.equals(owner)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean factoryBodyCaptures(
        final byte[] bytes, final String methodName, final String targetDescriptor, final Class<?> controller,
        final String changed, final boolean argumentGate
    ) {
        final String controllerInternal = controller.getName().replace('.', '/');
        final boolean[] called = {false};
        final boolean[] stored = {false};
        final boolean[] constructed = {false};
        final boolean[] matched = {false};
        final boolean[] unread = {false};
        final boolean[] delegatedApplication = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor,
                    final String signature, final String[] exceptions
                ) {
                    if (!methodName.equals(name) || !targetDescriptor.equals(descriptor)
                        || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) {
                        return null;
                    }
                    matched[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(
                            final int opcode, final String owner, final String invoked, final String invokedDescriptor,
                            final boolean interfaceMethod
                        ) {
                            called[0] = called[0] || changed.equals(invoked);
                            if (argumentGate && callCanReceiveController(controller, owner, invokedDescriptor)) {
                                unread[0] = true;
                            }
                            if (delegatedApplicationOwner(owner)) {
                                unread[0] = true;
                                delegatedApplication[0] = true;
                            }
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode, final String owner, final String field, final String fieldDescriptor
                        ) {
                            if (opcode != Opcodes.PUTFIELD && opcode != Opcodes.PUTSTATIC) {
                                return;
                            }
                            if (called[0]) {
                                stored[0] = true;
                            }
                            if (argumentGate && referenceFieldCanHoldController(controller, fieldDescriptor)) {
                                unread[0] = true;
                            }
                        }

                        @Override
                        public void visitInsn(final int opcode) {
                            if (argumentGate && opcode == Opcodes.AASTORE) {
                                unread[0] = true;
                            }
                            if (called[0] && arrayStore(opcode)) {
                                stored[0] = true;
                            }
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String owner) {
                            if (opcode == Opcodes.NEW && controllerInternal.equals(owner)) {
                                constructed[0] = true;
                            }
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            unread[0] = true;
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String invoked, final String invokedDescriptor, final Handle bootstrap,
                            final Object... arguments
                        ) {
                            unread[0] = true;
                            called[0] = called[0] || changed.equals(invoked);
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
        if (!argumentGate && factoryDescriptorClean(targetDescriptor, controller)) {
            return matched[0] && (called[0] || constructed[0] || delegatedApplication[0]);
        }
        if (!argumentGate) {
            return matched[0] && (unread[0] || called[0] || constructed[0]);
        }
        return unread[0] || !matched[0] || called[0] || stored[0];
    }

    private static boolean factoryReturnCanHold(final Class<?> type, final String descriptor) {
        final Type returned = Type.getReturnType(descriptor);
        if (returned.getSort() != Type.OBJECT) {
            return false;
        }
        final String internal = returned.getInternalName();
        if ("java/lang/Object".equals(internal)) {
            return true;
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (internal.equals(current.getName().replace('.', '/'))) {
                return true;
            }
        }
        return false;
    }

    private static boolean callCanReceiveController(
        final Class<?> controller, final String owner, final String descriptor
    ) {
        if (typeCanHoldController(controller, internalToBinary(owner))) {
            return true;
        }
        if (!presentText(descriptor)) {
            return true;
        }
        try {
            for (final Type argument : Type.getArgumentTypes(descriptor)) {
                if (argument.getSort() == Type.OBJECT
                    && typeCanHoldController(controller, argument.getClassName())) {
                    return true;
                }
            }
        } catch (final RuntimeException exception) {
            return true;
        }
        return false;
    }

    private static String internalToBinary(final String internalName) {
        return internalName == null ? null : internalName.replace('/', '.');
    }

    private static boolean typeCanHoldController(final Class<?> controller, final String binaryName) {
        return controller != null && presentText(binaryName) && binaryName.charAt(0) != '['
            && namedType(controller, binaryName, 0);
    }

    private static boolean referenceFieldCanHoldController(final Class<?> controller, final String descriptor) {
        if (!presentText(descriptor)) {
            return false;
        }
        if (descriptor.charAt(0) == '[') {
            return arrayComponentCanHoldController(controller, descriptor);
        }
        if (descriptor.charAt(0) != 'L' || descriptor.charAt(descriptor.length() - 1) != ';') {
            return false;
        }
        return typeCanHoldController(
            controller, descriptor.substring(1, descriptor.length() - 1).replace('/', '.'));
    }

    private static boolean arrayComponentCanHoldController(final Class<?> controller, final String descriptor) {
        Type element;
        try {
            element = Type.getType(descriptor);
        } catch (final RuntimeException exception) {
            return true;
        }
        while (element.getSort() == Type.ARRAY) {
            element = element.getElementType();
        }
        if (element.getSort() != Type.OBJECT) {
            return false;
        }
        return typeCanHoldController(controller, element.getClassName());
    }

    private static boolean processorCaptures(
        final Class<?> type,
        final String methodName,
        final BeanDefinitionRegistry registry
    ) {
        if (registry == null) {
            return false;
        }
        if (type == null || !presentText(methodName)) {
            return true;
        }
        final Map<String, byte[]> processors = new LinkedHashMap<>();
        if (!collectProcessors(registry, type.getClassLoader(), processors)) {
            if (processorReject == null) {
                processorReject = "collect";
            }
            return true;
        }
        for (final Map.Entry<String, byte[]> processor : processors.entrySet()) {
            if (!processorMethodsProveAbsent(processor.getValue(), methodName, type, registry)) {
                processorReject = processor.getKey() + " " + processorReject;
                return true;
            }
        }
        return false;
    }

    private static boolean controllerSupplierUnproved(final Class<?> type, final BeanDefinitionRegistry registry) {
        if (type == null || registry == null) {
            return false;
        }
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current instanceof BeanDefinitionRegistry definitions) {
            if (!seen.add(definitions) || examined >= 8) {
                return true;
            }
            examined++;
            if (!suppliersLeaveActionProved(definitions, type)) {
                return true;
            }
            if (current instanceof HierarchicalBeanFactory hierarchy
                && hierarchy.getParentBeanFactory() instanceof BeanDefinitionRegistry parent) {
                current = parent;
            } else {
                break;
            }
        }
        return false;
    }

    private static boolean suppliersLeaveActionProved(
        final BeanDefinitionRegistry registry,
        final Class<?> type
    ) {
        final String[] names;
        try {
            names = registry.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        if (names == null) {
            return false;
        }
        for (final String beanName : names) {
            if (beanName == null) {
                continue;
            }
            final BeanDefinition definition;
            try {
                definition = registry.getBeanDefinition(beanName);
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (definition == null) {
                continue;
            }
            try {
                if (definition.isAbstract()) {
                    continue;
                }
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            final String[] className = {null};
            final String[] declaredType = {null};
            final Object[] supplier = {null};
            if (!readDefinedType(registry, definition, type.getClassLoader(), className, declaredType, supplier)) {
                return false;
            }
            if (supplier[0] == null) {
                continue;
            }
            if (typeCanHoldController(type, className[0]) || typeCanHoldController(type, declaredType[0])) {
                return false;
            }
            final boolean targetKnown = presentText(className[0]) || presentText(declaredType[0]);
            if (!targetKnown && (!supplierBodyReadable(supplier[0])
                || !supplierReturnProvedUnrelated(type, supplier[0]))) {
                return false;
            }
        }
        return true;
    }

    private static boolean supplierBodyReadable(final Object supplier) {
        if (supplier == null) {
            return false;
        }
        try {
            return currentBytes(supplier.getClass()) != null;
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static boolean collectProcessors(
        final BeanDefinitionRegistry registry,
        final ClassLoader loader,
        final Map<String, byte[]> processors
    ) {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current instanceof BeanDefinitionRegistry definitions) {
            if (!seen.add(definitions) || examined >= 8) {
                return false;
            }
            examined++;
            if (!collectRegisteredProcessors(definitions, processors)
                || !collectDefinedProcessors(definitions, loader, processors)) {
                return false;
            }
            if (current instanceof HierarchicalBeanFactory hierarchy
                && hierarchy.getParentBeanFactory() instanceof BeanDefinitionRegistry parent) {
                current = parent;
            } else {
                break;
            }
        }
        return true;
    }

    private static boolean collectRegisteredProcessors(
        final BeanDefinitionRegistry registry,
        final Map<String, byte[]> processors
    ) {
        if (!(registry instanceof AbstractBeanFactory factory)) {
            return false;
        }
        final List<?> registered;
        try {
            registered = factory.getBeanPostProcessors();
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        if (registered == null) {
            return false;
        }
        for (final Object processor : registered) {
            if (processor == null) {
                return false;
            }
            final Class<?> processorType = processor.getClass();
            final byte[] bytes = currentBytes(processorType);
            if (bytes == null) {
                processorReject = "bytes " + processorType.getName();
                return false;
            }
            processors.putIfAbsent(processorType.getName().replace('.', '/'), bytes);
        }
        return true;
    }

    private static boolean collectDefinedProcessors(
        final BeanDefinitionRegistry registry,
        final ClassLoader loader,
        final Map<String, byte[]> processors
    ) {
        final String[] names;
        try {
            names = registry.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        if (names == null) {
            return false;
        }
        for (final String name : names) {
            if (name == null) {
                continue;
            }
            final BeanDefinition definition;
            try {
                definition = registry.getBeanDefinition(name);
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (definition == null) {
                continue;
            }
            try {
                if (definition.isAbstract()) {
                    continue;
                }
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!addDefinedProcessor(registry, definition, loader, processors)) {
                return false;
            }
        }
        return true;
    }

    private static boolean addDefinedProcessor(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root,
        final ClassLoader loader,
        final Map<String, byte[]> processors
    ) {
        String className = null;
        String declaredTypeName = null;
        String factoryMethodName = null;
        String factoryBeanName = null;
        Object instanceSupplier = null;
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (className == null) {
                final boolean[] failed = {false};
                final String localClass = readBeanClassName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localClass)) {
                    className = localClass;
                }
            }
            if (factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localMethod = readFactoryMethodName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localMethod)) {
                    factoryMethodName = localMethod;
                }
            }
            if (declaredTypeName == null && factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localType = readExplicitProductType(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (localType != null) {
                    declaredTypeName = localType;
                }
            }
            if (instanceSupplier == null) {
                final boolean[] failed = {false};
                final Object supplier = readInstanceSupplier(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (supplier != null) {
                    instanceSupplier = supplier;
                }
            }
            if (factoryBeanName == null) {
                final boolean[] failed = {false};
                final String localFactoryBean = readFactoryBeanName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localFactoryBean)) {
                    factoryBeanName = localFactoryBean;
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!presentText(parentName)) {
                break;
            }
            if (!seenParents.add(parentName)) {
                return false;
            }
            final BeanDefinition parent = registeredDefinition(registry, parentName);
            if (parent == null) {
                return false;
            }
            current = parent;
        }
        if (UNRESOLVED.equals(className) || UNRESOLVED.equals(declaredTypeName)) {
            return false;
        }
        if (presentText(factoryMethodName)) {
            return factoryProductIsNotProcessor(
                registry, className, factoryBeanName, factoryMethodName, loader);
        }
        final String candidate = presentText(className) ? className : declaredTypeName;
        if (!presentText(candidate)) {
            return instanceSupplier == null;
        }
        final byte[] bytes = classFileBytes(loader, candidate);
        if (bytes == null) {
            return false;
        }
        final int kind = processorKind(bytes, loader, new LinkedHashSet<>());
        if (kind == 2) {
            return false;
        }
        if (kind == 1) {
            processors.putIfAbsent(candidate.replace('.', '/'), bytes);
        }
        return true;
    }

    private static boolean factoryProductIsNotProcessor(
        final BeanDefinitionRegistry registry,
        final String className,
        final String factoryBeanName,
        final String factoryMethodName,
        final ClassLoader loader
    ) {
        final Set<String> owners = new LinkedHashSet<>();
        if (presentText(factoryBeanName)) {
            final String factoryClass = owningClassName(registry, factoryBeanName);
            if (presentText(factoryClass) && !UNRESOLVED.equals(factoryClass)) {
                owners.add(factoryClass);
            } else if (!presentText(className)) {
                return false;
            }
        }
        if (presentText(className)) {
            owners.add(className);
        }
        String agreed = null;
        for (final String owner : owners) {
            final String resolved = declaredFactoryReturn(owner, factoryMethodName, loader);
            if ("".equals(resolved) || (agreed != null && resolved != null && !agreed.equals(resolved))) {
                return false;
            }
            if (resolved != null) {
                agreed = resolved;
            }
        }
        if (agreed == null || "java.lang.Object".equals(agreed)) {
            return false;
        }
        final byte[] bytes = classFileBytes(loader, agreed);
        final int access = bytes == null ? -1 : classAccessFlags(bytes);
        if (access < 0 || (access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) != 0) {
            return false;
        }
        return processorKind(bytes, loader, new LinkedHashSet<>()) == 0;
    }

    private static String declaredFactoryReturn(
        final String binaryName,
        final String methodName,
        final ClassLoader loader
    ) {
        String internal = binaryName == null ? null : binaryName.replace('.', '/');
        final Set<String> seen = new LinkedHashSet<>();
        for (int depth = 0; depth < 8 && presentText(internal) && !"java/lang/Object".equals(internal)
            && seen.add(internal); depth++) {
            final byte[] bytes = classFileBytes(loader, internal.replace('/', '.'));
            if (bytes == null) {
                return "";
            }
            final String[] superName = {null};
            final String[] resolved = {null};
            final boolean[] failed = {false};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(final int version, final int access, final String name,
                        final String signature, final String superNameValue, final String[] interfaces) {
                        superName[0] = superNameValue;
                    }

                    @Override
                    public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions) {
                        if (!methodName.equals(name)
                            || (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) {
                            return null;
                        }
                        final String typeName = objectReturnName(descriptor);
                        if (!presentText(typeName) || (resolved[0] != null && !resolved[0].equals(typeName))) {
                            failed[0] = true;
                        } else {
                            resolved[0] = typeName;
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return "";
            }
            if (failed[0]) {
                return "";
            }
            if (resolved[0] != null) {
                return resolved[0];
            }
            internal = superName[0];
        }
        return null;
    }

    private static int processorKind(final byte[] bytes, final ClassLoader loader, final Set<String> seen) {
        if (bytes == null) {
            return 2;
        }
        final String[] internalName = {null};
        final String[] superName = {null};
        final String[][] interfaces = {null};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superNameValue,
                    final String[] interfaceNames
                ) {
                    internalName[0] = name;
                    superName[0] = superNameValue;
                    interfaces[0] = interfaceNames;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return 2;
        }
        if (internalName[0] == null) {
            return 2;
        }
        if (!seen.add(internalName[0])) {
            return 0;
        }
        if (seen.size() > 32) {
            return 2;
        }
        if (BEAN_POST_PROCESSOR.equals(internalName[0]) || instantiationAwareName(internalName[0])) {
            return 1;
        }
        if (interfaces[0] != null) {
            for (final String interfaceName : interfaces[0]) {
                if (BEAN_POST_PROCESSOR.equals(interfaceName) || instantiationAwareName(interfaceName)) {
                    return 1;
                }
                if (interfaceName == null) {
                    return 2;
                }
                final byte[] interfaceBytes = classFileBytes(loader, interfaceName.replace('/', '.'));
                if (interfaceBytes == null) {
                    if (!excludedName(interfaceName.replace('/', '.'))) {
                        return 2;
                    }
                    continue;
                }
                final int nested = processorKind(interfaceBytes, loader, seen);
                if (nested != 0) {
                    return nested;
                }
            }
        }
        if (superName[0] == null || "java/lang/Object".equals(superName[0])) {
            return 0;
        }
        final byte[] superBytes = classFileBytes(loader, superName[0].replace('/', '.'));
        if (superBytes == null) {
            return excludedName(superName[0].replace('/', '.')) ? 0 : 2;
        }
        return processorKind(superBytes, loader, seen);
    }

    private static boolean instantiationAwareName(final String internalName) {
        return INSTANTIATION_AWARE_PROCESSOR.equals(internalName)
            || SMART_INSTANTIATION_AWARE_PROCESSOR.equals(internalName);
    }

    private static boolean processorMethodsProveAbsent(
        final byte[] bytes,
        final String target,
        final Class<?> controller,
        final BeanDefinitionRegistry registry
    ) {
        final ClassLoader loader = controller == null ? null : controller.getClassLoader();
        final Map<String, byte[]> hierarchy = new LinkedHashMap<>();
        if (!loadHierarchy(bytes, loader, hierarchy) || hierarchy.isEmpty()) {
            processorReject = "hierarchy";
            return false;
        }
        final boolean smart = implementsSmartInstantiation(hierarchy, loader);
        final boolean instantiationAware = smart || implementsInstantiationAware(hierarchy, loader);
        final boolean merged = implementsMergedBeanProcessor(hierarchy, loader);
        final List<String> names = new ArrayList<>();
        final List<String> descriptors = new ArrayList<>();
        names.add("postProcessBeforeInitialization");
        descriptors.add(BEFORE_INIT_DESCRIPTOR);
        names.add("postProcessAfterInitialization");
        descriptors.add(BEFORE_INIT_DESCRIPTOR);
        if (instantiationAware) {
            names.add("postProcessBeforeInstantiation");
            descriptors.add(BEFORE_INSTANTIATION_DESCRIPTOR);
            names.add("postProcessAfterInstantiation");
            descriptors.add(AFTER_INSTANTIATION_DESCRIPTOR);
            names.add("postProcessProperties");
            descriptors.add(PROPERTIES_DESCRIPTOR);
        }
        if (smart) {
            names.add("getEarlyBeanReference");
            descriptors.add(BEFORE_INIT_DESCRIPTOR);
            names.add("determineCandidateConstructors");
            descriptors.add(CANDIDATE_CONSTRUCTORS_DESCRIPTOR);
            names.add("determineBeanType");
            descriptors.add(BEAN_TYPE_DESCRIPTOR);
            names.add("predictBeanType");
            descriptors.add(BEAN_TYPE_DESCRIPTOR);
        }
        if (merged) {
            names.add("postProcessMergedBeanDefinition");
            descriptors.add(MERGED_DEFINITION_DESCRIPTOR);
        }
        final ArrayDeque<String> pending = new ArrayDeque<>();
        for (int index = 0; index < names.size(); index++) {
            final String key = findCallback(hierarchy, loader, names.get(index), descriptors.get(index));
            if (key == null) {
                processorReject = "callback " + names.get(index);
                return false;
            }
            pending.add(key + '\0' + callbackBeanMask(names.get(index)));
        }
        final Set<String> seen = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            if (seen.size() >= DEPENDENCY_BOUND) {
                return false;
            }
            final String key = pending.removeFirst();
            if (!seen.add(key)) {
                continue;
            }
            final int first = key.indexOf('\0');
            final int second = key.indexOf('\0', first + 1);
            final int third = second < 0 ? -1 : key.indexOf('\0', second + 1);
            if (first < 0 || second < 0 || third < 0) {
                return false;
            }
            final String owner = key.substring(0, first);
            final String method = key.substring(first + 1, second);
            final String descriptor = key.substring(second + 1, third);
            final int beanMask;
            try {
                beanMask = Integer.parseInt(key.substring(third + 1));
            } catch (final NumberFormatException exception) {
                return false;
            }
            final byte[] ownerBytes = methodOwnerBytes(hierarchy, owner, method, descriptor, loader);
            if (ownerBytes == null) {
                if (processorReject == null) {
                    processorReject = "owner " + key;
                }
                return false;
            }
            if ("determineCandidateConstructors".equals(method) && excludedFramework(owner)) {
                final int touch = frameworkConstructorTouch(ownerBytes, method, descriptor, controller, loader);
                if (touch < 0) {
                    if (processorReject == null) {
                        processorReject = "scan " + key;
                    }
                    return false;
                }
                if (touch == 0) {
                    continue;
                }
            }
            if (!scanProcessorMethod(ownerBytes, method, descriptor, target, hierarchy, loader, pending,
                beanMask, controller, owner, registry)) {
                if (processorReject == null) {
                    processorReject = "scan " + key;
                }
                return false;
            }
        }
        return true;
    }

    private static boolean loadHierarchy(
        final byte[] start,
        final ClassLoader loader,
        final Map<String, byte[]> hierarchy
    ) {
        byte[] current = start;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            final String[] internalName = {null};
            final String[] superName = {null};
            try {
                new ClassReader(current).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version,
                        final int access,
                        final String name,
                        final String signature,
                        final String superNameValue,
                        final String[] interfaces
                    ) {
                        internalName[0] = name;
                        superName[0] = superNameValue;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (internalName[0] == null || hierarchy.containsKey(internalName[0])) {
                return internalName[0] != null;
            }
            hierarchy.put(internalName[0], current);
            if (superName[0] == null || "java/lang/Object".equals(superName[0])) {
                return true;
            }
            current = classFileBytes(loader, superName[0].replace('/', '.'));
            if (current == null) {
                return excludedName(superName[0].replace('/', '.'));
            }
        }
        return !hierarchy.isEmpty();
    }

    private static boolean implementsInstantiationAware(
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader
    ) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        for (final byte[] bytes : hierarchy.values()) {
            pending.addAll(interfaceNames(bytes));
        }
        final Set<String> seen = new LinkedHashSet<>();
        while (!pending.isEmpty() && seen.size() < 32) {
            final String interfaceName = pending.removeFirst();
            if (interfaceName == null || !seen.add(interfaceName)) {
                continue;
            }
            if (instantiationAwareName(interfaceName)) {
                return true;
            }
            final byte[] bytes = classFileBytes(loader, interfaceName.replace('/', '.'));
            if (bytes == null) {
                if (!excludedName(interfaceName.replace('/', '.'))) {
                    return true;
                }
                continue;
            }
            pending.addAll(interfaceNames(bytes));
        }
        return seen.size() >= 32;
    }

    private static boolean implementsSmartInstantiation(
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader
    ) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        for (final byte[] bytes : hierarchy.values()) {
            pending.addAll(interfaceNames(bytes));
        }
        final Set<String> seen = new LinkedHashSet<>();
        while (!pending.isEmpty() && seen.size() < 32) {
            final String interfaceName = pending.removeFirst();
            if (interfaceName == null || !seen.add(interfaceName)) {
                continue;
            }
            if (SMART_INSTANTIATION_AWARE_PROCESSOR.equals(interfaceName)) {
                return true;
            }
            final byte[] bytes = classFileBytes(loader, interfaceName.replace('/', '.'));
            if (bytes == null) {
                continue;
            }
            pending.addAll(interfaceNames(bytes));
        }
        return false;
    }

    private static boolean implementsMergedBeanProcessor(
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader
    ) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        for (final byte[] bytes : hierarchy.values()) {
            final List<String> names = interfaceNames(bytes);
            if (names.contains(null)) {
                return true;
            }
            pending.addAll(names);
        }
        final Set<String> seen = new LinkedHashSet<>();
        for (int depth = 0; depth < 8 && !pending.isEmpty(); depth++) {
            final int level = pending.size();
            for (int index = 0; index < level; index++) {
                final String interfaceName = pending.removeFirst();
                if (interfaceName == null) {
                    return true;
                }
                if (!seen.add(interfaceName)) {
                    continue;
                }
                if (MERGED_BEAN_DEFINITION_PROCESSOR.equals(interfaceName)) {
                    return true;
                }
                final byte[] bytes = classFileBytes(loader, interfaceName.replace('/', '.'));
                if (bytes == null) {
                    return true;
                }
                final List<String> parents = interfaceNames(bytes);
                if (parents.contains(null)) {
                    return true;
                }
                pending.addAll(parents);
            }
        }
        return !pending.isEmpty();
    }

    private static List<String> interfaceNames(final byte[] bytes) {
        final List<String> names = new ArrayList<>();
        if (bytes == null) {
            return names;
        }
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superName,
                    final String[] interfaces
                ) {
                    if (interfaces != null) {
                        Collections.addAll(names, interfaces);
                    }
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            names.add(null);
        }
        return names;
    }

    private static String findCallback(
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final String method,
        final String descriptor
    ) {
        String bridge = null;
        for (final Map.Entry<String, byte[]> entry : hierarchy.entrySet()) {
            final int access = declaredMethodAccess(entry.getValue(), method, descriptor);
            if (access < 0 || (access & Opcodes.ACC_ABSTRACT) != 0) {
                continue;
            }
            final String key = entry.getKey() + '\0' + method + '\0' + descriptor;
            if ((access & Opcodes.ACC_BRIDGE) != 0) {
                if (bridge == null) {
                    bridge = key;
                }
                continue;
            }
            return key;
        }
        if (bridge != null) {
            return bridge;
        }
        final Set<String> seen = new LinkedHashSet<>();
        final ArrayDeque<String> pending = new ArrayDeque<>();
        for (final byte[] bytes : hierarchy.values()) {
            pending.addAll(interfaceNames(bytes));
        }
        while (!pending.isEmpty() && seen.size() < 32) {
            final String interfaceName = pending.removeFirst();
            if (interfaceName == null || !seen.add(interfaceName)) {
                if (interfaceName == null) {
                    return null;
                }
                continue;
            }
            final byte[] bytes = classFileBytes(loader, interfaceName.replace('/', '.'));
            if (bytes == null) {
                if (!excludedName(interfaceName.replace('/', '.'))) {
                    return null;
                }
                continue;
            }
            final int access = declaredMethodAccess(bytes, method, descriptor);
            if (access >= 0 && (access & Opcodes.ACC_ABSTRACT) == 0) {
                return interfaceName + '\0' + method + '\0' + descriptor;
            }
            pending.addAll(interfaceNames(bytes));
        }
        return null;
    }

    private static int declaredMethodAccess(final byte[] bytes, final String method, final String descriptor) {
        final int[] access = {-1};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int flags,
                    final String name,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (access[0] < 0 && method.equals(name) && descriptor.equals(methodDescriptor)) {
                        access[0] = flags;
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return -2;
        }
        return access[0];
    }

    private static byte[] methodOwnerBytes(
        final Map<String, byte[]> hierarchy,
        final String owner,
        final String method,
        final String descriptor,
        final ClassLoader loader
    ) {
        String current = owner;
        final Set<String> seen = new LinkedHashSet<>();
        while (presentText(current) && seen.add(current) && seen.size() <= 8) {
            final byte[] bytes = hierarchy.containsKey(current)
                ? hierarchy.get(current)
                : classFileBytes(loader, current.replace('/', '.'));
            if (bytes == null) {
                return null;
            }
            final int access = declaredMethodAccess(bytes, method, descriptor);
            if (access == -2) {
                return null;
            }
            if (access >= 0 && (access & Opcodes.ACC_ABSTRACT) == 0) {
                return bytes;
            }
            final String parent = superInternalName(bytes);
            if (parent == null || "java/lang/Object".equals(parent)) {
                return null;
            }
            current = parent;
        }
        return null;
    }

    private static String superInternalName(final byte[] bytes) {
        final String[] superName = {null};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superNameValue,
                    final String[] interfaces
                ) {
                    superName[0] = superNameValue;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
        return superName[0];
    }

    private static boolean scanProcessorMethod(
        final byte[] bytes,
        final String method,
        final String descriptor,
        final String target,
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final ArrayDeque<String> pending,
        final int beanMask,
        final Class<?> controller,
        final String caller,
        final BeanDefinitionRegistry registry
    ) {
        final boolean[] found = {false};
        final boolean[] rejected = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (!method.equals(name) || !descriptor.equals(methodDescriptor)
                        || (access & Opcodes.ACC_ABSTRACT) != 0) {
                        return null;
                    }
                    found[0] = true;
                    final List<ProcessorOp> program = new ArrayList<>();
                    final List<ProcessorHandler> handlers = new ArrayList<>();
                    final Map<Label, Integer> labels = new IdentityHashMap<>();
                    return new MethodVisitor(Opcodes.ASM9) {
                        private void add(
                            final int opcode, final int argument, final String owner, final String invoked,
                            final String invokedDescriptor, final Label jump
                        ) {
                            final ProcessorOp op = new ProcessorOp();
                            op.opcode = opcode;
                            op.argument = argument;
                            op.owner = owner;
                            op.name = invoked;
                            op.descriptor = invokedDescriptor;
                            op.jump = jump;
                            program.add(op);
                        }

                        @Override
                        public void visitInsn(final int opcode) {
                            add(opcode, 0, null, null, null, null);
                        }

                        @Override
                        public void visitIntInsn(final int opcode, final int operand) {
                            add(opcode, operand, null, null, null, null);
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int variable) {
                            add(opcode, variable, null, null, null, null);
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            add(opcode, 0, type, null, null, null);
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode, final String owner, final String field, final String fieldDescriptor
                        ) {
                            add(opcode, 0, owner, field, fieldDescriptor, null);
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label jump) {
                            add(opcode, 0, null, null, null, jump);
                        }

                        @Override
                        public void visitLabel(final Label label) {
                            labels.put(label, program.size());
                        }

                        @Override
                        public void visitTryCatchBlock(
                            final Label start, final Label end, final Label handler, final String type
                        ) {
                            final ProcessorHandler recorded = new ProcessorHandler();
                            recorded.start = start;
                            recorded.end = end;
                            recorded.handler = handler;
                            handlers.add(recorded);
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            if (value instanceof String text && text.equals(target)) {
                                processorReject = "ldc " + text;
                                rejected[0] = true;
                            }
                            add(Opcodes.LDC, value instanceof Long || value instanceof Double ? 2 : 1,
                                null, null, null, null);
                        }

                        @Override
                        public void visitIincInsn(final int variable, final int increment) {
                            add(Opcodes.IINC, variable, null, null, null, null);
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String invokedName, final String invokedDescriptor, final Handle bootstrap,
                            final Object... arguments
                        ) {
                            if (indyCaptures(invokedName, bootstrap, arguments, target)) {
                                processorReject = "indy " + invokedName + " "
                                    + (bootstrap == null ? "null" : bootstrap.getOwner() + "." + bootstrap.getName());
                                rejected[0] = true;
                            }
                            add(Opcodes.INVOKEDYNAMIC, 0, bootstrap == null ? null : bootstrap.getOwner(),
                                invokedName, invokedDescriptor, null);
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode, final String owner, final String invokedName,
                            final String invokedDescriptor, final boolean interfaceMethod
                        ) {
                            if (namesTarget(invokedName, target) || reflectiveDispatch(owner, invokedName)) {
                                processorReject = "call " + owner + "." + invokedName + invokedDescriptor;
                                rejected[0] = true;
                            }
                            add(opcode, 0, owner, invokedName, invokedDescriptor, null);
                        }

                        @Override
                        public void visitTableSwitchInsn(
                            final int minimum, final int maximum, final Label defaultLabel, final Label... jumps
                        ) {
                            rejected[0] = true;
                            processorReject = "flow switch";
                        }

                        @Override
                        public void visitLookupSwitchInsn(
                            final Label defaultLabel, final int[] keys, final Label[] jumps
                        ) {
                            rejected[0] = true;
                            processorReject = "flow switch";
                        }

                        @Override
                        public void visitMultiANewArrayInsn(final String arrayDescriptor, final int dimensions) {
                            add(Opcodes.MULTIANEWARRAY, dimensions, null, null, arrayDescriptor, null);
                        }

                        @Override
                        public void visitEnd() {
                            if (!rejected[0] && !proveProcessorFlow(program, handlers, labels, beanMask, hierarchy,
                                loader, pending, controller, caller, registry)) {
                                rejected[0] = true;
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        return found[0] && !rejected[0];
    }

    private static int callbackBeanMask(final String name) {
        return switch (name) {
            case "postProcessBeforeInitialization", "postProcessAfterInitialization",
                "postProcessAfterInstantiation", "getEarlyBeanReference" -> 1 << 1;
            case "postProcessProperties" -> 1 << 2;
            default -> 0;
        };
    }

    private static boolean proveProcessorFlow(
        final List<ProcessorOp> program,
        final List<ProcessorHandler> handlers,
        final Map<Label, Integer> labels,
        final int beanMask,
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final ArrayDeque<String> pending,
        final Class<?> controller,
        final String caller,
        final BeanDefinitionRegistry registry
    ) {
        if (program.isEmpty()) {
            return handlers.isEmpty();
        }
        for (final ProcessorOp op : program) {
            if (op.jump == null) {
                continue;
            }
            final Integer index = labels.get(op.jump);
            if (index == null) {
                processorReject = "flow";
                return false;
            }
            op.jumpIndex = index;
        }
        for (final ProcessorHandler handler : handlers) {
            final Integer start = labels.get(handler.start);
            final Integer end = labels.get(handler.end);
            final Integer handle = labels.get(handler.handler);
            if (start == null || end == null || handle == null) {
                processorReject = "flow";
                return false;
            }
            handler.startIndex = start;
            handler.endIndex = end;
            handler.handlerIndex = handle;
        }
        final int[][] entry = new int[program.size()][];
        final ArrayDeque<Integer> work = new ArrayDeque<>();
        entry[0] = initialFlow(beanMask);
        work.add(0);
        int steps = 0;
        while (!work.isEmpty()) {
            if (++steps > 8192) {
                processorReject = "flow bound";
                return false;
            }
            final int index = work.removeFirst();
            final ProcessorOp op = program.get(index);
            final int[] flow = entry[index].clone();
            if (flow[0] < 0) {
                processorReject = "flow";
                return false;
            }
            reachHandlers(index, flow, handlers, entry, work);
            final int opcode = op.opcode;
            if (opcode == Opcodes.IFEQ || opcode == Opcodes.IFNE) {
                final int tag = pop(flow);
                if (tag < 0) {
                    processorReject = "flow " + opcode;
                    return false;
                }
                final int whenZero = opcode == Opcodes.IFEQ ? op.jumpIndex : index + 1;
                final int whenOne = opcode == Opcodes.IFEQ ? index + 1 : op.jumpIndex;
                if (tag == NOT_INSTANCE) {
                    reach(entry, work, whenZero, flow);
                } else if (tag == IS_INSTANCE) {
                    reach(entry, work, whenOne, flow);
                } else {
                    reach(entry, work, index + 1, flow);
                    reach(entry, work, op.jumpIndex, flow);
                }
                continue;
            }
            if (!applyProcessorOp(flow, op, hierarchy, loader, pending, controller, caller, registry)) {
                if (processorReject == null) {
                    processorReject = "flow " + op.opcode;
                }
                return false;
            }
            if (opcode == Opcodes.GOTO) {
                reach(entry, work, op.jumpIndex, flow);
            } else if (branch(opcode)) {
                reach(entry, work, index + 1, flow);
                reach(entry, work, op.jumpIndex, flow);
            } else if (!terminal(opcode)) {
                reach(entry, work, index + 1, flow);
            }
        }
        return true;
    }

    private static void reachHandlers(
        final int index,
        final int[] at,
        final List<ProcessorHandler> handlers,
        final int[][] entry,
        final ArrayDeque<Integer> work
    ) {
        for (final ProcessorHandler handler : handlers) {
            if (index < handler.startIndex || index >= handler.endIndex) {
                continue;
            }
            final int[] exceptional = at.clone();
            exceptional[0] = 0;
            if (!push(exceptional, NOT_BEAN)) {
                exceptional[0] = -1;
            }
            reach(entry, work, handler.handlerIndex, exceptional);
        }
    }

    private static void reach(final int[][] entry, final ArrayDeque<Integer> work, final int index, final int[] flow) {
        if (index < 0 || index >= entry.length) {
            return;
        }
        if (entry[index] == null) {
            entry[index] = flow.clone();
            work.add(index);
            return;
        }
        if (entry[index][0] != flow[0]) {
            entry[index][0] = -1;
            work.add(index);
            return;
        }
        boolean changed = false;
        for (int slot = 1; slot < entry[index].length; slot++) {
            if (slot >= 1 + FLOW_LOCALS + entry[index][0] && slot >= 1 + FLOW_LOCALS) {
                continue;
            }
            final int merged = mergeFlowTag(entry[index][slot], flow[slot]);
            if (merged != entry[index][slot]) {
                entry[index][slot] = merged;
                changed = true;
            }
        }
        if (changed) {
            work.add(index);
        }
    }

    private static int[] initialFlow(final int beanMask) {
        final int[] flow = new int[1 + FLOW_LOCALS + FLOW_STACK];
        for (int slot = 0; slot < FLOW_LOCALS; slot++) {
            flow[1 + slot] = ((beanMask >>> slot) & 1) != 0 ? BEAN : NOT_BEAN;
        }
        return flow;
    }

    private static boolean applyProcessorOp(
        final int[] flow,
        final ProcessorOp op,
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final ArrayDeque<String> pending,
        final Class<?> controller,
        final String caller,
        final BeanDefinitionRegistry registry
    ) {
        final int opcode = op.opcode;
        if (flow[0] < 0) {
            return false;
        }
        if (opcode == Opcodes.NOP || opcode == Opcodes.IINC || opcode == Opcodes.GOTO || opcode == Opcodes.RETURN) {
            return true;
        }
        if (opcode == Opcodes.ALOAD) {
            final int tag = localTag(flow, op.argument);
            return tag >= 0 && push(flow, tag);
        }
        if (opcode == Opcodes.ASTORE) {
            final int tag = pop(flow);
            return tag >= 0 && store(flow, op.argument, tag);
        }
        if (opcode == Opcodes.ISTORE || opcode == Opcodes.FSTORE) {
            return pop(flow) >= 0 && store(flow, op.argument, NOT_BEAN);
        }
        if (opcode == Opcodes.LSTORE || opcode == Opcodes.DSTORE) {
            return pop(flow) >= 0 && pop(flow) >= 0 && store(flow, op.argument, NOT_BEAN);
        }
        if (opcode == Opcodes.ILOAD || opcode == Opcodes.FLOAD || opcode == Opcodes.ACONST_NULL
            || (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5)
            || (opcode >= Opcodes.FCONST_0 && opcode <= Opcodes.FCONST_2)
            || opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
            return push(flow, NOT_BEAN);
        }
        if (opcode == Opcodes.NEW) {
            return push(flow, controllerRelation(op.owner, controller, loader) > 0 ? MAYBE_BEAN : NOT_BEAN);
        }
        if (opcode == Opcodes.NEWARRAY) {
            return pop(flow) >= 0 && push(flow, NOT_BEAN | (SAFE_COMPONENT << COMPONENT_SHIFT));
        }
        if (opcode == Opcodes.ANEWARRAY) {
            return pop(flow) >= 0 && push(flow, NOT_BEAN | (referenceComponent(op.owner, controller) << COMPONENT_SHIFT));
        }
        if (opcode == Opcodes.LDC) {
            return push(flow, NOT_BEAN) && (op.argument == 1 || push(flow, NOT_BEAN));
        }
        if (opcode == Opcodes.LCONST_0 || opcode == Opcodes.LCONST_1 || opcode == Opcodes.DCONST_0
            || opcode == Opcodes.DCONST_1 || opcode == Opcodes.LLOAD || opcode == Opcodes.DLOAD) {
            return push(flow, NOT_BEAN) && push(flow, NOT_BEAN);
        }
        if (opcode == Opcodes.CHECKCAST) {
            return flow[0] > 0;
        }
        if (opcode == Opcodes.INSTANCEOF) {
            final int tag = pop(flow);
            return tag >= 0 && push(flow, instanceTag(controller, tag, op.owner));
        }
        if (opcode == Opcodes.ARRAYLENGTH) {
            return pop(flow) >= 0 && push(flow, NOT_BEAN);
        }
        if (opcode == Opcodes.GETFIELD) {
            return pop(flow) >= 0 && push(flow, loadedValue(op.descriptor, controller), fieldSlots(op.descriptor));
        }
        if (opcode == Opcodes.GETSTATIC) {
            return push(flow, loadedValue(op.descriptor, controller), fieldSlots(op.descriptor));
        }
        if (opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) {
            final int value = pop(flow);
            if (value < 0 || (fieldSlots(op.descriptor) == 2 && pop(flow) < 0)) {
                return false;
            }
            if (opcode == Opcodes.PUTFIELD && pop(flow) < 0) {
                return false;
            }
            if (storedBean(value)) {
                processorReject = "flow " + opcode;
                return false;
            }
            return true;
        }
        if (opcode == Opcodes.POP || opcode == Opcodes.MONITORENTER || opcode == Opcodes.MONITOREXIT
            || opcode == Opcodes.ATHROW || opcode == Opcodes.IRETURN || opcode == Opcodes.FRETURN
            || opcode == Opcodes.ARETURN || singleBranch(opcode)) {
            return pop(flow) >= 0;
        }
        if (opcode == Opcodes.POP2 || opcode == Opcodes.LRETURN || opcode == Opcodes.DRETURN || pairBranch(opcode)) {
            return pop(flow) >= 0 && pop(flow) >= 0;
        }
        if (opcode == Opcodes.DUP) {
            final int tag = pop(flow);
            return tag >= 0 && push(flow, tag) && push(flow, tag);
        }
        if (opcode == Opcodes.DUP_X1) {
            final int top = pop(flow);
            final int next = pop(flow);
            return top >= 0 && next >= 0 && push(flow, top) && push(flow, next) && push(flow, top);
        }
        if (opcode == Opcodes.SWAP) {
            final int top = pop(flow);
            final int next = pop(flow);
            return top >= 0 && next >= 0 && push(flow, top) && push(flow, next);
        }
        if (opcode == Opcodes.AALOAD) {
            if (pop(flow) < 0) {
                return false;
            }
            final int array = pop(flow);
            return array >= 0 && push(flow, array >>> COMPONENT_SHIFT == SAFE_COMPONENT ? NOT_BEAN : MAYBE_BEAN);
        }
        if (opcode == Opcodes.IALOAD || opcode == Opcodes.FALOAD
            || opcode == Opcodes.BALOAD || opcode == Opcodes.CALOAD || opcode == Opcodes.SALOAD) {
            return pop(flow) >= 0 && pop(flow) >= 0 && push(flow, NOT_BEAN);
        }
        if (opcode == Opcodes.AASTORE) {
            final int value = pop(flow);
            if (value < 0 || pop(flow) < 0 || pop(flow) < 0) {
                return false;
            }
            if (storedBean(value)) {
                processorReject = "flow " + opcode;
                return false;
            }
            return true;
        }
        if (opcode == Opcodes.IASTORE || opcode == Opcodes.FASTORE
            || opcode == Opcodes.BASTORE || opcode == Opcodes.CASTORE || opcode == Opcodes.SASTORE) {
            return pop(flow) >= 0 && pop(flow) >= 0 && pop(flow) >= 0;
        }
        if ((opcode >= Opcodes.IADD && opcode <= Opcodes.DREM) || (opcode >= Opcodes.INEG && opcode <= Opcodes.LXOR)
            || (opcode >= Opcodes.I2L && opcode <= Opcodes.I2S) || (opcode >= Opcodes.LCMP && opcode <= Opcodes.DCMPG)) {
            return binary(flow, opcode);
        }
        if (opcode == Opcodes.MULTIANEWARRAY) {
            return popSlots(flow, op.argument) && push(flow, loadedValue(op.descriptor, controller));
        }
        if (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKESPECIAL || opcode == Opcodes.INVOKESTATIC
            || opcode == Opcodes.INVOKEINTERFACE || opcode == Opcodes.INVOKEDYNAMIC) {
            final Type[] types = Type.getArgumentTypes(op.descriptor);
            final int[] args = new int[types.length];
            final int[] receiver = {NOT_BEAN};
            if (!popInvoke(flow, opcode, op.owner, op.descriptor, types, receiver, args, loader, controller)) {
                return false;
            }
            return enqueueProcessorCallee(opcode, op.owner, op.name, op.descriptor, receiver[0], args, hierarchy,
                loader, pending, controller, caller, registry);
        }
        processorReject = "flow " + opcode;
        return false;
    }

    private static boolean popInvoke(
        final int[] flow, final int opcode, final String owner, final String descriptor, final Type[] types,
        final int[] receiver, final int[] args, final ClassLoader loader, final Class<?> controller
    ) {
        int sp = flow[0];
        for (int index = types.length - 1; index >= 0; index--) {
            final int size = types[index].getSize();
            if (sp < size) {
                return false;
            }
            sp -= size;
            args[index] = flow[1 + FLOW_LOCALS + sp] & 7;
        }
        if (opcode != Opcodes.INVOKESTATIC && opcode != Opcodes.INVOKEDYNAMIC) {
            if (sp < 1) {
                return false;
            }
            receiver[0] = flow[1 + FLOW_LOCALS + --sp] & 7;
        }
        flow[0] = sp;
        final int ret = descriptor == null ? 0 : Type.getArgumentsAndReturnSizes(descriptor) & 3;
        boolean tainted = receiver[0] != NOT_BEAN;
        boolean carried = false;
        for (final int arg : args) {
            tainted = tainted || arg != NOT_BEAN;
            carried = carried || arg == BEAN || arg == MAYBE_BEAN;
        }
        final boolean application = ret == 1 && tainted && applicationOwner(owner, loader);
        final int result = application || (ret == 1 && carried && carriedReturn(descriptor, controller))
            ? MAYBE_BEAN : NOT_BEAN;
        for (int slot = 0; slot < ret; slot++) {
            if (!push(flow, slot == 0 ? result : NOT_BEAN)) {
                return false;
            }
        }
        return true;
    }

    private static boolean carriedReturn(final String descriptor, final Class<?> controller) {
        final Type returned = descriptor == null ? null : Type.getReturnType(descriptor);
        return returned != null && returned.getSort() == Type.OBJECT
            && fieldLoadTag(returned.getDescriptor(), controller) != NOT_BEAN;
    }

    private static int loadedValue(final String descriptor, final Class<?> controller) {
        final int component = arrayComponent(descriptor, controller);
        return component == 0 ? fieldLoadTag(descriptor, controller) : component << COMPONENT_SHIFT;
    }

    private static int referenceComponent(final String internal, final Class<?> controller) {
        final int component = internal == null || internal.isEmpty() ? 0
            : arrayComponent(internal.charAt(0) == '[' ? "[" + internal : "[L" + internal + ";", controller);
        return component == 0 ? 2 : component;
    }

    private static int arrayComponent(final String descriptor, final Class<?> controller) {
        if (descriptor == null || descriptor.length() < 2 || descriptor.charAt(0) != '[') {
            return 0;
        }
        if (descriptor.charAt(1) != 'L') {
            return SAFE_COMPONENT;
        }
        final int end = descriptor.indexOf(';');
        return end < 3 || fieldLoadTag(descriptor.substring(1, end + 1), controller) != NOT_BEAN
            ? 2 : SAFE_COMPONENT;
    }

    private static int mergeFlowTag(final int left, final int right) {
        if (left == right) {
            return left;
        }
        return (left & 7) != (right & 7) ? MAYBE_BEAN
            : (left & 7) == NOT_BEAN ? NOT_BEAN | (2 << COMPONENT_SHIFT) : left & 7;
    }

    private static boolean enqueueProcessorCallee(
        final int opcode,
        final String owner,
        final String name,
        final String descriptor,
        final int receiver,
        final int[] arguments,
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final ArrayDeque<String> pending,
        final Class<?> controller,
        final String caller,
        final BeanDefinitionRegistry registry
    ) {
        if (owner == null || name == null || descriptor == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        final int mask = calleeMask(opcode, receiver, arguments, descriptor);
        final String key = owner + '\0' + name + '\0' + descriptor + '\0' + mask;
        if (hierarchy.containsKey(owner)) {
            return enqueueHierarchyBodies(opcode, owner, name, descriptor, mask, hierarchy, loader, pending);
        }
        final boolean application = applicationOwner(owner, loader);
        final byte[] bytes = classFileBytes(loader, owner.replace('/', '.'));
        final int access = bytes == null ? -1 : declaredMethodAccess(bytes, name, descriptor);
        if (access == -2) {
            return false;
        }
        if (openApplicationDispatch(opcode, owner, bytes, access, name, descriptor, loader)) {
            processorReject = "call " + owner + "." + name + descriptor;
            return false;
        }
        final boolean virtualAbstract = opcode == Opcodes.INVOKEINTERFACE
            || (access >= 0 && (access & Opcodes.ACC_ABSTRACT) != 0);
        if (!virtualAbstract) {
            if (receiver == BEAN && opcode != Opcodes.INVOKESTATIC && opcode != Opcodes.INVOKEDYNAMIC
                && enqueueApplicationOverride(name, descriptor, mask, loader, pending, controller)) {
                return true;
            }
            if (!application) {
                if (receiver == NOT_BEAN && !beanArgument(arguments)) {
                    return true;
                }
                if (receiver == MAYBE_BEAN || maybeArgument(arguments)) {
                    processorReject = "call " + owner + "." + name + descriptor;
                    return false;
                }
                return enqueueExternalTarget(opcode, owner, name, descriptor, receiver, arguments, mask,
                    loader, pending, controller);
            }
            if (bytes == null) {
                return false;
            }
            pending.add(key);
            return true;
        }
        if (receiver == BEAN && enqueueApplicationOverride(name, descriptor, mask, loader, pending, controller)) {
            return true;
        }
        if (receiver == BEAN && !application) {
            return true;
        }
        final boolean body = access >= 0 && (access & Opcodes.ACC_ABSTRACT) == 0;
        if (body) {
            pending.add(key);
        }
        if (application) {
            return enqueueApplicationImplementations(owner, name, descriptor, mask, hierarchy, loader, pending)
                || body;
        }
        if (receiver != NOT_BEAN || beanArgument(arguments)) {
            if (excludedFramework(caller) && excludedFramework(owner)) {
                return enqueueNamedApplicationSubtypes(registry, owner, name, descriptor, mask, loader, pending);
            }
            processorReject = "call " + owner + "." + name + descriptor;
            return false;
        }
        return true;
    }

    private static boolean excludedFramework(final String internalName) {
        return internalName != null && !internalName.isEmpty() && internalName.charAt(0) != '['
            && excludedName(internalName.replace('/', '.'));
    }

    private static boolean enqueueApplicationImplementations(
        final String owner,
        final String name,
        final String descriptor,
        final int mask,
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final ArrayDeque<String> pending
    ) {
        final Set<String> refs = new LinkedHashSet<>();
        for (final byte[] bytes : hierarchy.values()) {
            if (!collectTypeInsns(bytes, loader, refs)) {
                return false;
            }
        }
        boolean found = false;
        for (final String internal : refs) {
            final byte[] bytes = classFileBytes(loader, internal.replace('/', '.'));
            if (bytes == null || !implementsOwner(bytes, owner, loader)) {
                continue;
            }
            final byte[] impl = methodOwnerBytes(new LinkedHashMap<>(), internal, name, descriptor, loader);
            if (impl == null) {
                continue;
            }
            final String implName = new ClassReader(impl).getClassName();
            if (!applicationOwner(implName, loader)) {
                continue;
            }
            pending.add(implName + '\0' + name + '\0' + descriptor + '\0' + mask);
            found = true;
        }
        return found;
    }

    private static boolean collectTypeInsns(
        final byte[] bytes, final ClassLoader loader, final Set<String> into
    ) {
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access, final String name, final String descriptor, final String signature,
                    final String[] exceptions
                ) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            if (type != null && !type.isEmpty() && type.charAt(0) != '['
                                && applicationOwner(type, loader)) {
                                into.add(type);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return true;
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static boolean implementsOwner(final byte[] bytes, final String owner, final ClassLoader loader) {
        try {
            if (owner.equals(new ClassReader(bytes).getClassName())) {
                return true;
            }
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        for (final String iface : interfaceNames(bytes)) {
            if (owner.equals(iface)) {
                return true;
            }
        }
        final String parent = superInternalName(bytes);
        if (parent == null || "java/lang/Object".equals(parent)) {
            return false;
        }
        final byte[] superBytes = classFileBytes(loader, parent.replace('/', '.'));
        return superBytes != null && implementsOwner(superBytes, owner, loader);
    }

    private static boolean applicationOwner(final String internalName, final ClassLoader loader) {
        if (internalName == null || internalName.isEmpty() || internalName.charAt(0) == '[') {
            return false;
        }
        final String binary = internalName.replace('/', '.');
        if (excludedName(binary)) {
            return false;
        }
        final ClassLoader source = loader == null ? ControllerRefreshEvidence.class.getClassLoader() : loader;
        final java.net.URL resource = source.getResource(internalName + ".class");
        return resource == null || !"jar".equals(resource.getProtocol());
    }

    private static int calleeMask(final int opcode, final int receiver, final int[] arguments, final String descriptor) {
        int mask = 0;
        int local = opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.INVOKEDYNAMIC ? 0 : 1;
        if (local == 1 && receiver != NOT_BEAN) {
            mask |= 1;
        }
        final Type[] types = Type.getArgumentTypes(descriptor);
        for (int index = 0; index < types.length && index < arguments.length; index++) {
            if (arguments[index] != NOT_BEAN && local < FLOW_LOCALS) {
                mask |= 1 << local;
            }
            local += types[index].getSize();
        }
        return mask;
    }

    private static boolean enqueueHierarchyBodies(
        final int opcode,
        final String owner,
        final String name,
        final String descriptor,
        final int mask,
        final Map<String, byte[]> hierarchy,
        final ClassLoader loader,
        final ArrayDeque<String> pending
    ) {
        final byte[] ownerBytes = hierarchy.get(owner);
        final int classAccess = ownerBytes == null ? -1 : classAccessFlags(ownerBytes);
        if (classAccess < 0) {
            return false;
        }
        final byte[] declared = methodOwnerBytes(hierarchy, owner, name, descriptor, loader);
        final int access = declared == null ? -1 : declaredMethodAccess(declared, name, descriptor);
        if (access == -2 || access < 0) {
            return false;
        }
        final boolean bound = opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.INVOKEDYNAMIC
            || opcode == Opcodes.INVOKESPECIAL
            || (access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) != 0
            || (classAccess & Opcodes.ACC_FINAL) != 0;
        if (bound || (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKEINTERFACE)) {
            return enqueueDeclaredBody(declared, owner, name, descriptor, mask, hierarchy, pending);
        }
        boolean found = false;
        for (final Map.Entry<String, byte[]> entry : hierarchy.entrySet()) {
            final int flags = declaredMethodAccess(entry.getValue(), name, descriptor);
            if (flags == -2) {
                return false;
            }
            if (flags >= 0 && (flags & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0) {
                pending.add(entry.getKey() + '\0' + name + '\0' + descriptor + '\0' + mask);
                found = true;
            }
        }
        if (!found) {
            return enqueueDeclaredBody(declared, owner, name, descriptor, mask, hierarchy, pending);
        }
        return true;
    }

    private static boolean enqueueDeclaredBody(
        final byte[] declared,
        final String owner,
        final String name,
        final String descriptor,
        final int mask,
        final Map<String, byte[]> hierarchy,
        final ArrayDeque<String> pending
    ) {
        String target = owner;
        if (declared != null) {
            try {
                final String implName = new ClassReader(declared).getClassName();
                if (hierarchy.containsKey(implName)) {
                    target = implName;
                }
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
        }
        pending.add(target + '\0' + name + '\0' + descriptor + '\0' + mask);
        return true;
    }

    private static boolean enqueueNamedApplicationSubtypes(
        final BeanDefinitionRegistry registry,
        final String owner,
        final String name,
        final String descriptor,
        final int mask,
        final ClassLoader loader,
        final ArrayDeque<String> pending
    ) {
        if (registry == null || owner == null) {
            return false;
        }
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = registry;
        int examined = 0;
        while (current instanceof BeanDefinitionRegistry definitions) {
            if (!seen.add(definitions) || examined >= 8) {
                return false;
            }
            examined++;
            if (!enqueueDefinedSubtypes(definitions, owner, name, descriptor, mask, loader, pending)) {
                return false;
            }
            if (current instanceof HierarchicalBeanFactory hierarchy
                && hierarchy.getParentBeanFactory() instanceof BeanDefinitionRegistry parent) {
                current = parent;
            } else {
                break;
            }
        }
        return true;
    }

    private static boolean enqueueDefinedSubtypes(
        final BeanDefinitionRegistry registry,
        final String owner,
        final String name,
        final String descriptor,
        final int mask,
        final ClassLoader loader,
        final ArrayDeque<String> pending
    ) {
        final String[] names;
        try {
            names = registry.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        if (names == null) {
            return false;
        }
        for (final String beanName : names) {
            if (beanName == null) {
                continue;
            }
            final BeanDefinition definition;
            try {
                definition = registry.getBeanDefinition(beanName);
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (definition == null) {
                continue;
            }
            try {
                definition.isAbstract();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            final String[] className = {null};
            final String[] declaredType = {null};
            final Object[] supplier = {null};
            if (!readDefinedType(registry, definition, loader, className, declaredType, supplier)) {
                return false;
            }
            final String candidate = presentText(className[0]) ? className[0] : declaredType[0];
            if (!presentText(candidate)) {
                if (supplier[0] != null) {
                    return false;
                }
                continue;
            }
            if (excludedName(candidate)) {
                if (supplier[0] != null) {
                    return false;
                }
                continue;
            }
            final byte[] bytes = classFileBytes(loader, candidate);
            if (bytes == null) {
                return false;
            }
            if (!applicationOwner(candidate.replace('.', '/'), loader) || !implementsOwner(bytes, owner, loader)) {
                continue;
            }
            final String internal = candidate.replace('.', '/');
            final byte[] impl = methodOwnerBytes(new LinkedHashMap<>(), internal, name, descriptor, loader);
            if (impl == null) {
                return false;
            }
            final String implName;
            try {
                implName = new ClassReader(impl).getClassName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!applicationOwner(implName, loader)) {
                continue;
            }
            pending.add(implName + '\0' + name + '\0' + descriptor + '\0' + mask);
        }
        return true;
    }

    private static boolean enqueueExternalTarget(
        final int opcode, final String owner, final String name, final String descriptor, final int receiver,
        final int[] arguments, final int mask, final ClassLoader loader, final ArrayDeque<String> pending,
        final Class<?> controller
    ) {
        if (receiver != NOT_BEAN && opcode != Opcodes.INVOKESTATIC && opcode != Opcodes.INVOKEDYNAMIC
            && enqueueApplicationOverride(name, descriptor, mask, loader, pending, controller)) {
            return true;
        }
        final byte[] bytes = classFileBytes(loader, owner.replace('/', '.'));
        final int access = bytes == null ? -1 : declaredMethodAccess(bytes, name, descriptor);
        if (access < 0) {
            processorReject = "call " + owner + "." + name + descriptor;
            return false;
        }
        if ((access & Opcodes.ACC_NATIVE) != 0) {
            if (beanCarryingArgument(arguments)) {
                processorReject = "call " + owner + "." + name + descriptor;
                return false;
            }
            return true;
        }
        pending.add(owner + '\0' + name + '\0' + descriptor + '\0' + mask);
        return true;
    }

    private static boolean enqueueApplicationOverride(
        final String name, final String descriptor, final int mask, final ClassLoader loader,
        final ArrayDeque<String> pending, final Class<?> controller
    ) {
        if (controller == null) {
            return false;
        }
        final byte[] impl = methodOwnerBytes(new LinkedHashMap<>(), controller.getName().replace('.', '/'), name,
            descriptor, loader);
        if (impl == null) {
            return false;
        }
        final String implName = new ClassReader(impl).getClassName();
        if (!applicationOwner(implName, loader)) {
            return false;
        }
        pending.add(implName + '\0' + name + '\0' + descriptor + '\0' + mask);
        return true;
    }

    private static boolean maybeArgument(final int[] arguments) {
        if (arguments == null) {
            return false;
        }
        for (final int argument : arguments) {
            if (argument == MAYBE_BEAN) {
                return true;
            }
        }
        return false;
    }

    private static boolean storedBean(final int tag) {
        final int kind = tag & 7;
        return kind == BEAN || kind == MAYBE_BEAN;
    }

    private static boolean openApplicationDispatch(
        final int opcode,
        final String owner,
        final byte[] bytes,
        final int methodAccess,
        final String name,
        final String descriptor,
        final ClassLoader loader
    ) {
        if (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKEINTERFACE) {
            return false;
        }
        if (!applicationOwner(owner, loader)) {
            return false;
        }
        if (bytes == null) {
            return true;
        }
        final int classAccess = classAccessFlags(bytes);
        if (classAccess >= 0 && (classAccess & Opcodes.ACC_FINAL) != 0) {
            return false;
        }
        int resolvedAccess = methodAccess;
        if (resolvedAccess < 0) {
            final byte[] ownerBytes = methodOwnerBytes(new LinkedHashMap<>(), owner, name, descriptor, loader);
            resolvedAccess = ownerBytes == null ? -1 : declaredMethodAccess(ownerBytes, name, descriptor);
            if (ownerBytes != null && resolvedAccess >= 0) {
                final int ownerAccess = classAccessFlags(ownerBytes);
                if (ownerAccess >= 0 && (ownerAccess & Opcodes.ACC_FINAL) != 0) {
                    return false;
                }
            }
        }
        return resolvedAccess < 0
            || (resolvedAccess & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) == 0;
    }

    private static int classAccessFlags(final byte[] bytes) {
        final int[] flags = {-1};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superName,
                    final String[] interfaces
                ) {
                    flags[0] = access;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return -1;
        }
        return flags[0];
    }

    private static int frameworkConstructorTouch(
        final byte[] bytes,
        final String method,
        final String descriptor,
        final Class<?> controller,
        final ClassLoader loader
    ) {
        final int[] touch = {0};
        final boolean[] found = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (!method.equals(name) || !descriptor.equals(methodDescriptor)
                        || (access & Opcodes.ACC_ABSTRACT) != 0) {
                        return null;
                    }
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        private void note(final int relation) {
                            if (relation < 0) {
                                touch[0] = -1;
                            } else if (relation > 0 && touch[0] == 0) {
                                touch[0] = 1;
                            }
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            if (opcode == Opcodes.NEW) {
                                note(controllerRelation(type, controller, loader));
                            }
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String invokedName,
                            final String invokedDescriptor,
                            final Handle bootstrap,
                            final Object... bootstrapArguments
                        ) {
                            note(-1);
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode,
                            final String owner,
                            final String fieldName,
                            final String fieldDescriptor
                        ) {
                            if (opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC
                                || opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) {
                                note(-1);
                            }
                        }
                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String invokedName,
                            final String invokedDescriptor,
                            final boolean interfaceMethod
                        ) {
                            if (applicationOwner(owner, loader)
                                || controllerRelation(owner, controller, loader) == 1) {
                                note(1);
                            } else if (!provedLoggingCall(owner, invokedName, invokedDescriptor)) {
                                note(-1);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return -1;
        }
        return found[0] ? touch[0] : -1;
    }

    private static boolean provedLoggingCall(final String owner, final String name, final String descriptor) {
        if (!"org/apache/commons/logging/Log".equals(owner) || !loggingMethod(name) || descriptor == null) {
            return false;
        }
        try {
            for (final Type argument : Type.getArgumentTypes(descriptor)) {
                final int sort = argument.getSort();
                if (sort == Type.OBJECT) {
                    if (!"java/lang/String".equals(argument.getInternalName())) {
                        return false;
                    }
                } else if (sort == Type.ARRAY || sort == Type.METHOD) {
                    return false;
                }
            }
            return true;
        } catch (final RuntimeException exception) {
            return false;
        }
    }

    private static boolean loggingMethod(final String name) {
        return "isWarnEnabled".equals(name) || "isDebugEnabled".equals(name) || "isInfoEnabled".equals(name)
            || "isErrorEnabled".equals(name) || "isTraceEnabled".equals(name) || "warn".equals(name)
            || "debug".equals(name) || "info".equals(name) || "error".equals(name) || "trace".equals(name);
    }

    private static int controllerRelation(
        final String internalName,
        final Class<?> controller,
        final ClassLoader loader
    ) {
        if (!presentText(internalName) || controller == null) {
            return -1;
        }
        if (internalName.charAt(0) == '[') {
            return 0;
        }
        final String target = controller.getName().replace('.', '/');
        String current = internalName;
        final Set<String> seen = new LinkedHashSet<>();
        for (int depth = 0; depth < 8 && seen.add(current); depth++) {
            if (target.equals(current)) {
                return 1;
            }
            if ("java/lang/Object".equals(current) || excludedName(current.replace('/', '.'))) {
                return 0;
            }
            final byte[] typeBytes = classFileBytes(loader, current.replace('/', '.'));
            if (typeBytes == null) {
                return -1;
            }
            final String parent = superInternalName(typeBytes);
            if (!presentText(parent)) {
                return -1;
            }
            current = parent;
        }
        return -1;
    }

    private static int instanceTag(final Class<?> type, final int tag, final String internal) {
        final int kind = tag & 7;
        if ((kind != BEAN && kind != MAYBE_BEAN) || type == null || internal == null || internal.isEmpty()
            || internal.charAt(0) == '[') {
            return NOT_BEAN;
        }
        if (kind == BEAN && namedType(type, internal.replace('/', '.'), 0)) {
            return IS_INSTANCE;
        }
        return NOT_BEAN;
    }

    private static boolean namedType(final Class<?> type, final String binary, final int depth) {
        if (type == null || depth > 32) {
            return false;
        }
        if (binary.equals(type.getName())) {
            return true;
        }
        for (final Class<?> face : type.getInterfaces()) {
            if (namedType(face, binary, depth + 1)) {
                return true;
            }
        }
        return namedType(type.getSuperclass(), binary, depth + 1);
    }

    private static boolean beanArgument(final int[] arguments) {
        if (arguments == null) {
            return false;
        }
        for (final int argument : arguments) {
            if (argument != NOT_BEAN) {
                return true;
            }
        }
        return false;
    }

    private static boolean beanCarryingArgument(final int[] arguments) {
        if (arguments == null) {
            return false;
        }
        for (final int argument : arguments) {
            final int kind = argument & 7;
            if (kind == BEAN || kind == MAYBE_BEAN) {
                return true;
            }
        }
        return false;
    }

    private static int fieldLoadTag(final String descriptor, final Class<?> controller) {
        if (!presentText(descriptor)) {
            return MAYBE_BEAN;
        }
        if (descriptor.charAt(0) != 'L') {
            return NOT_BEAN;
        }
        if (descriptor.charAt(descriptor.length() - 1) != ';' || controller == null || descriptor.length() < 3) {
            return MAYBE_BEAN;
        }
        final String binary = descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        if (!presentText(binary)) {
            return MAYBE_BEAN;
        }
        return hierarchyContains(controller, binary) ? MAYBE_BEAN : NOT_BEAN;
    }

    private static int fieldSlots(final String descriptor) {
        return descriptor != null && (descriptor.startsWith("J") || descriptor.startsWith("D")) ? 2 : 1;
    }

    private static boolean push(final int[] flow, final int tag) {
        return push(flow, tag, 1);
    }

    private static boolean push(final int[] flow, final int tag, final int slots) {
        for (int slot = 0; slot < slots; slot++) {
            if (flow[0] >= FLOW_STACK) {
                return false;
            }
            flow[1 + FLOW_LOCALS + flow[0]++] = tag;
        }
        return true;
    }

    private static int pop(final int[] flow) {
        if (flow[0] <= 0) {
            return -1;
        }
        return flow[1 + FLOW_LOCALS + --flow[0]];
    }

    private static boolean popSlots(final int[] flow, final int slots) {
        for (int slot = 0; slot < slots; slot++) {
            if (pop(flow) < 0) {
                return false;
            }
        }
        return true;
    }

    private static int localTag(final int[] flow, final int slot) {
        return slot < 0 || slot >= FLOW_LOCALS ? -1 : flow[1 + slot];
    }

    private static boolean store(final int[] flow, final int slot, final int tag) {
        if (slot < 0 || slot >= FLOW_LOCALS) {
            return false;
        }
        flow[1 + slot] = tag;
        return true;
    }

    private static boolean binary(final int[] flow, final int opcode) {
        final int kind = opcode - Opcodes.IADD;
        if (opcode >= Opcodes.INEG && opcode <= Opcodes.DNEG) {
            final int width = opcode == Opcodes.LNEG || opcode == Opcodes.DNEG ? 2 : 1;
            return popSlots(flow, width) && push(flow, NOT_BEAN, width);
        }
        if (opcode >= Opcodes.ISHL && opcode <= Opcodes.LUSHR) {
            final int width = (opcode - Opcodes.ISHL) % 2 == 0 ? 1 : 2;
            return pop(flow) >= 0 && popSlots(flow, width) && push(flow, NOT_BEAN, width);
        }
        if (opcode >= Opcodes.IAND && opcode <= Opcodes.LXOR) {
            final int width = (opcode - Opcodes.IAND) % 2 == 0 ? 1 : 2;
            return popSlots(flow, width * 2) && push(flow, NOT_BEAN, width);
        }
        if (opcode >= Opcodes.I2L && opcode <= Opcodes.I2S) {
            final int consume = switch (opcode) {
                case Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F -> 2;
                default -> 1;
            };
            final int produce = switch (opcode) {
                case Opcodes.I2L, Opcodes.I2D, Opcodes.F2L, Opcodes.F2D, Opcodes.L2D, Opcodes.D2L -> 2;
                default -> 1;
            };
            return popSlots(flow, consume) && push(flow, NOT_BEAN, produce);
        }
        if (opcode >= Opcodes.LCMP && opcode <= Opcodes.DCMPG) {
            final int width = opcode == Opcodes.LCMP || opcode >= Opcodes.DCMPL ? 2 : 1;
            return popSlots(flow, width * 2) && push(flow, NOT_BEAN);
        }
        if (kind < 0 || kind > 19) {
            return false;
        }
        final int form = kind % 4;
        final int width = form == 1 || form == 3 ? 2 : 1;
        return popSlots(flow, width * 2) && push(flow, NOT_BEAN, width);
    }

    private static boolean singleBranch(final int opcode) {
        return (opcode >= Opcodes.IFEQ && opcode <= Opcodes.IFLE) || opcode == Opcodes.IFNULL
            || opcode == Opcodes.IFNONNULL;
    }

    private static boolean pairBranch(final int opcode) {
        return opcode >= Opcodes.IF_ICMPEQ && opcode <= Opcodes.IF_ACMPNE;
    }

    private static boolean branch(final int opcode) {
        return singleBranch(opcode) || pairBranch(opcode);
    }

    private static boolean terminal(final int opcode) {
        return (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) || opcode == Opcodes.ATHROW;
    }

    private static final class ProcessorOp {
        private int opcode;
        private int argument;
        private String owner;
        private String name;
        private String descriptor;
        private Label jump;
        private int jumpIndex = -1;
    }

    private static final class ProcessorHandler {
        private Label start;
        private Label end;
        private Label handler;
        private int startIndex = -1;
        private int endIndex = -1;
        private int handlerIndex = -1;
    }

    private static boolean indyCaptures(
        final String name,
        final Handle bootstrap,
        final Object[] arguments,
        final String target
    ) {
        if (namesTarget(name, target) || (bootstrap != null && namesTarget(bootstrap.getName(), target))) {
            return true;
        }
        if (arguments != null) {
            for (final Object argument : arguments) {
                if (argument instanceof String text && text.equals(target)) {
                    return true;
                }
                if (argument instanceof Handle handle && (namesTarget(handle.getName(), target)
                    || (handle.getOwner() != null && !handle.getName().startsWith("<")
                        && !excludedName(handle.getOwner().replace('/', '.'))))) {
                    return true;
                }
                if (argument instanceof ConstantDynamic) {
                    return true;
                }
            }
        }
        if (bootstrap == null || bootstrap.getOwner() == null
            || !excludedName(bootstrap.getOwner().replace('/', '.')) || arguments == null) {
            return true;
        }
        for (final Object argument : arguments) {
            if (!(argument instanceof String || argument instanceof Integer || argument instanceof Long
                || argument instanceof Float || argument instanceof Double || argument instanceof Type
                || argument instanceof Handle || argument instanceof Byte || argument instanceof Short
                || argument instanceof Character || argument instanceof Boolean)) {
                return true;
            }
        }
        return false;
    }

    private static boolean namesTarget(final String name, final String target) {
        return name != null && target != null && target.equals(name) && !name.startsWith("<");
    }

    private static boolean reflectiveDispatch(final String owner, final String name) {
        if (owner == null || name == null) {
            return true;
        }
        if ("java/lang/reflect/Method".equals(owner) && ("invoke".equals(name) || "invokeExact".equals(name))) {
            return true;
        }
        if ("java/lang/Class".equals(owner) && ("getMethod".equals(name) || "getDeclaredMethod".equals(name)
            || "getMethods".equals(name) || "getDeclaredMethods".equals(name)
            || "getField".equals(name) || "getDeclaredField".equals(name))) {
            return true;
        }
        if ("java/lang/invoke/MethodHandle".equals(owner) && ("invoke".equals(name) || "invokeExact".equals(name)
            || "invokeWithArguments".equals(name))) {
            return true;
        }
        return owner.startsWith("java/lang/invoke/MethodHandles");
    }

    private static byte[] classFileBytes(final ClassLoader loader, final String binaryName) {
        if (!presentText(binaryName) || binaryName.charAt(0) == '[') {
            return null;
        }
        final String internal = binaryName.replace('.', '/');
        byte[] bytes = resourceBytes(loader, internal + ".class");
        if (bytes == null) {
            bytes = frameworkBytes(internal, loader);
        }
        if (bytes == null && loader != null) {
            final Class<?> loaded = new RedefinitionService().findLoadedClass(binaryName, loader).orElse(null);
            if (loaded != null) {
                bytes = currentBytes(loaded);
            }
        }
        return bytes;
    }

    private static boolean addedMethodProved(final Class<?> type, final StoredMethod now) {
        if (now.writesInstanceField || !now.representable) {
            return false;
        }
        final String name = now.name;
        if ("<init>".equals(name) || "<clinit>".equals(name) || METADATA_GETTERS.contains(name)
            || "afterPropertiesSet".equals(name) || singletonCallback(now.access, name, now.descriptor)
            || now.lifecycle) {
            return false;
        }
        return !frameworkCallback(type, name, now.descriptor);
    }

    private static boolean frameworkCallback(final Class<?> type, final String name, final String descriptor) {
        final String arguments = argumentDescriptor(descriptor);
        if (type == null || arguments == null || unloadedApplicationSignature(type.getClassLoader(), descriptor)) {
            return true;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (excluded(current) && declaresMatchingArguments(current, name, arguments)) {
                return true;
            }
        }
        final ArrayDeque<Class<?>> interfaces = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            Collections.addAll(interfaces, current.getInterfaces());
        }
        while (!interfaces.isEmpty()) {
            final Class<?> candidate = interfaces.removeFirst();
            if (!seen.add(candidate)) {
                continue;
            }
            if (excluded(candidate) && declaresMatchingArguments(candidate, name, arguments)) {
                return true;
            }
            Collections.addAll(interfaces, candidate.getInterfaces());
        }
        return false;
    }

    private static boolean declaresMatchingArguments(
        final Class<?> type,
        final String name,
        final String arguments
    ) {
        final byte[] bytes = readableClassBytes(type);
        if (bytes == null || name == null) {
            return true;
        }
        final boolean[] found = {false};
        final boolean[] unreadable = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String methodName,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (name.equals(methodName) && arguments.equals(argumentDescriptor(methodDescriptor))) {
                        found[0] = true;
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            unreadable[0] = true;
        }
        return unreadable[0] || found[0];
    }

    private static byte[] readableClassBytes(final Class<?> type) {
        final byte[] current = currentBytes(type);
        if (current != null) {
            return current;
        }
        final String file = type.getName();
        final int dot = file.lastIndexOf('.');
        try (InputStream input = type.getResourceAsStream((dot < 0 ? file : file.substring(dot + 1)) + ".class")) {
            return input == null ? null : input.readAllBytes();
        } catch (final IOException exception) {
            return null;
        }
    }

    private static String argumentDescriptor(final String descriptor) {
        if (descriptor == null) {
            return null;
        }
        final int open = descriptor.indexOf('(');
        final int close = descriptor.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return null;
        }
        return descriptor.substring(open + 1, close);
    }

    private static boolean unloadedApplicationSignature(final ClassLoader loader, final String descriptor) {
        try {
            for (final Type argument : Type.getArgumentTypes(descriptor)) {
                if (unloadedApplicationType(loader, argument)) {
                    return true;
                }
            }
            return unloadedApplicationType(loader, Type.getReturnType(descriptor));
        } catch (final RuntimeException exception) {
            return true;
        }
    }

    private static boolean unloadedApplicationType(final ClassLoader loader, final Type type) {
        if (type == null) {
            return true;
        }
        return switch (type.getSort()) {
            case Type.VOID, Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT, Type.LONG, Type.FLOAT,
                Type.DOUBLE -> false;
            case Type.ARRAY -> unloadedApplicationType(loader, type.getElementType());
            case Type.OBJECT -> {
                final String binary = type.getClassName();
                if (excludedName(binary)) {
                    yield false;
                }
                yield loader == null || new RedefinitionService().findLoadedClass(binary, loader).isEmpty();
            }
            default -> true;
        };
    }

    private static Map<String, StoredMethod> storedMethods(final byte[] bytes, final ClassLoader loader) {
        try {
            final Map<String, StoredMethod> methods = new LinkedHashMap<>();
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    final boolean[] invoke = {false};
                    final boolean[] writesInstanceField = {false};
                    final boolean[] representable = {true};
                    final boolean[] lifecycle = {false};
                    final StringBuilder body = new StringBuilder();
                    final Map<Label, Integer> labels = new IdentityHashMap<>();
                    final int[] nextLabel = {0};
                    return new MethodVisitor(Opcodes.ASM9) {
                        private int label(final Label label) {
                            if (label == null) {
                                representable[0] = false;
                                return -1;
                            }
                            final Integer existing = labels.get(label);
                            if (existing != null) {
                                return existing;
                            }
                            final int assigned = nextLabel[0]++;
                            labels.put(label, assigned);
                            return assigned;
                        }

                        @Override
                        public AnnotationVisitor visitAnnotation(final String annotation, final boolean visible) {
                            if (initializationRootAnnotation(loader, annotation)) {
                                lifecycle[0] = true;
                            }
                            return null;
                        }

                        @Override
                        public AnnotationVisitor visitTypeAnnotation(
                            final int typeRef,
                            final org.objectweb.asm.TypePath typePath,
                            final String annotationDescriptor,
                            final boolean visible
                        ) {
                            representable[0] = false;
                            return null;
                        }

                        @Override
                        public AnnotationVisitor visitParameterAnnotation(
                            final int parameter,
                            final String annotationDescriptor,
                            final boolean visible
                        ) {
                            if (injectionOrLifecycle(annotationDescriptor)) {
                                lifecycle[0] = true;
                            }
                            return null;
                        }

                        @Override
                        public void visitAttribute(final org.objectweb.asm.Attribute attribute) {
                            representable[0] = false;
                        }

                        @Override
                        public void visitFrame(
                            final int type,
                            final int numLocal,
                            final Object[] local,
                            final int numStack,
                            final Object[] stack
                        ) {
                            representable[0] = false;
                        }

                        @Override
                        public void visitInsn(final int opcode) {
                            if (arrayStore(opcode)) {
                                writesInstanceField[0] = true;
                            }
                            body.append(opcode).append(';');
                        }

                        @Override
                        public void visitIntInsn(final int opcode, final int operand) {
                            body.append(opcode).append(':').append(operand).append(';');
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int variable) {
                            body.append(opcode).append(':').append(variable).append(';');
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            body.append(opcode).append(':').append(type).append(';');
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode,
                            final String owner,
                            final String field,
                            final String fieldDescriptor
                        ) {
                            if (opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) {
                                writesInstanceField[0] = true;
                            }
                            body.append(opcode).append(':').append(owner).append('.').append(field)
                                .append(fieldDescriptor).append(';');
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String method,
                            final String methodDescriptor,
                            final boolean interfaceMethod
                        ) {
                            invoke[0] = true;
                            body.append(opcode).append(':').append(owner).append('.').append(method)
                                .append(methodDescriptor).append(':').append(interfaceMethod).append(';');
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String method,
                            final String methodDescriptor,
                            final Handle bootstrap,
                            final Object... arguments
                        ) {
                            invoke[0] = true;
                            body.append("indy:").append(method).append(methodDescriptor).append('@')
                                .append(renderHandle(bootstrap, representable)).append('[');
                            if (arguments == null) {
                                representable[0] = false;
                            } else {
                                for (final Object argument : arguments) {
                                    body.append(renderConstant(argument, representable)).append(',');
                                }
                            }
                            body.append("];");
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            body.append(opcode).append(":L").append(label(label)).append(';');
                        }

                        @Override
                        public void visitLabel(final Label label) {
                            body.append("label:L").append(label(label)).append(';');
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            body.append("ldc:").append(renderConstant(value, representable)).append(';');
                        }

                        @Override
                        public void visitIincInsn(final int variable, final int increment) {
                            body.append("iinc:").append(variable).append(':').append(increment).append(';');
                        }

                        @Override
                        public void visitTableSwitchInsn(
                            final int minimum,
                            final int maximum,
                            final Label defaultLabel,
                            final Label... switchLabels
                        ) {
                            body.append("tableswitch:").append(minimum).append(':').append(maximum)
                                .append(":L").append(label(defaultLabel));
                            if (switchLabels == null) {
                                representable[0] = false;
                            } else {
                                for (final Label switchLabel : switchLabels) {
                                    body.append(":L").append(label(switchLabel));
                                }
                            }
                            body.append(';');
                        }

                        @Override
                        public void visitLookupSwitchInsn(
                            final Label defaultLabel,
                            final int[] keys,
                            final Label[] switchLabels
                        ) {
                            body.append("lookupswitch:L").append(label(defaultLabel));
                            if (keys == null || switchLabels == null || keys.length != switchLabels.length) {
                                representable[0] = false;
                            } else {
                                for (int index = 0; index < keys.length; index++) {
                                    body.append(':').append(keys[index]).append(":L")
                                        .append(label(switchLabels[index]));
                                }
                            }
                            body.append(';');
                        }

                        @Override
                        public void visitMultiANewArrayInsn(final String arrayDescriptor, final int dimensions) {
                            body.append("multianewarray:").append(arrayDescriptor).append(':')
                                .append(dimensions).append(';');
                        }

                        @Override
                        public AnnotationVisitor visitInsnAnnotation(
                            final int typeRef,
                            final org.objectweb.asm.TypePath typePath,
                            final String annotationDescriptor,
                            final boolean visible
                        ) {
                            representable[0] = false;
                            return null;
                        }

                        @Override
                        public void visitTryCatchBlock(
                            final Label start,
                            final Label end,
                            final Label handler,
                            final String type
                        ) {
                            body.append("try:L").append(label(start))
                                .append(":L").append(label(end))
                                .append(":L").append(label(handler))
                                .append(':').append(type == null ? "*" : type).append(';');
                        }

                        @Override
                        public AnnotationVisitor visitTryCatchAnnotation(
                            final int typeRef,
                            final org.objectweb.asm.TypePath typePath,
                            final String annotationDescriptor,
                            final boolean visible
                        ) {
                            representable[0] = false;
                            return null;
                        }

                        @Override
                        public void visitLocalVariable(
                            final String variableName,
                            final String variableDescriptor,
                            final String variableSignature,
                            final Label start,
                            final Label end,
                            final int index
                        ) {
                            representable[0] = false;
                        }

                        @Override
                        public AnnotationVisitor visitLocalVariableAnnotation(
                            final int typeRef,
                            final org.objectweb.asm.TypePath typePath,
                            final Label[] start,
                            final Label[] end,
                            final int[] index,
                            final String annotationDescriptor,
                            final boolean visible
                        ) {
                            representable[0] = false;
                            return null;
                        }

                        @Override
                        public void visitLineNumber(final int line, final Label start) {
                            representable[0] = false;
                        }

                        @Override
                        public void visitMaxs(final int maxStack, final int maxLocals) {
                            body.append("max:").append(maxStack).append(':').append(maxLocals).append(';');
                        }

                        @Override
                        public void visitEnd() {
                            methods.put(name + '\0' + (descriptor == null ? "" : descriptor), new StoredMethod(
                                name, descriptor, access, body.toString(), invoke[0], lifecycle[0],
                                writesInstanceField[0], representable[0]));
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return methods;
        } catch (final RuntimeException exception) {
            return null;
        }
    }

    private static String renderHandle(final Handle handle, final boolean[] representable) {
        if (handle == null) {
            representable[0] = false;
            return "?";
        }
        return handle.getTag() + ":" + handle.getOwner() + "." + handle.getName() + handle.getDesc()
            + ":" + handle.isInterface();
    }

    private static String renderConstant(final Object value, final boolean[] representable) {
        if (value instanceof String text) {
            return "s:" + text.length() + ":" + text;
        }
        if (value instanceof Integer || value instanceof Long
            || value instanceof Float || value instanceof Double) {
            return value.getClass().getName() + ":" + value;
        }
        if (value instanceof Type type) {
            return "type:" + type.getDescriptor();
        }
        if (value instanceof Handle handle) {
            return "handle:" + renderHandle(handle, representable);
        }
        if (value instanceof ConstantDynamic dynamic) {
            final StringBuilder rendered = new StringBuilder("constantdynamic:").append(dynamic.getName())
                .append(dynamic.getDescriptor()).append('@')
                .append(renderHandle(dynamic.getBootstrapMethod(), representable)).append('[');
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                rendered.append(renderConstant(dynamic.getBootstrapMethodArgument(index), representable)).append(',');
            }
            return rendered.append(']').toString();
        }
        representable[0] = false;
        return "?";
    }

    private record StoredMethod(
        String name,
        String descriptor,
        int access,
        String body,
        boolean invoke,
        boolean lifecycle,
        boolean writesInstanceField,
        boolean representable
    ) {
        private boolean sameShape(final StoredMethod other) {
            return representable && other.representable
                && access == other.access && invoke == other.invoke && lifecycle == other.lifecycle
                && writesInstanceField == other.writesInstanceField
                && body.equals(other.body);
        }
    }

    private static boolean instanceFieldStoredInInitializer(final ClassBody leaf) {
        return leaf != null && leaf.initializerBody.contains("181:");
    }

    static void rememberCompanionSnapshots(final Class<?> type) {
        if (type == null) {
            return;
        }
        rememberSuperclassSnapshots(type);
        rememberInterfaceSnapshots(type);
        final ClassBody body = read(currentBytes(type), type.getClassLoader());
        if (body == null) {
            return;
        }
        final Set<String> companions = new LinkedHashSet<>();
        for (final String getter : METADATA_GETTERS) {
            companions.addAll(body.companions(getter));
            for (final String dependency : body.callees(getter)) {
                companions.addAll(body.companions(dependency));
            }
        }
        final InitView init = readInit(type);
        if (!init.unprovable) {
            companions.addAll(init.companions);
        }
        final ArrayDeque<String> pending = new ArrayDeque<>(companions);
        final ArrayDeque<String> pendingOwners = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        final Set<String> seenOwners = new LinkedHashSet<>();
        final String ownerInternal = type.getName().replace('.', '/');
        while (!pending.isEmpty() || !pendingOwners.isEmpty()) {
            if (seen.size() + seenOwners.size() >= DEPENDENCY_BOUND) {
                break;
            }
            if (!pendingOwners.isEmpty()) {
                final String ownerMethod = pendingOwners.removeFirst();
                if (!seenOwners.add(ownerMethod)) {
                    continue;
                }
                pending.addAll(body.companions(ownerMethod));
                pendingOwners.addAll(body.callees(ownerMethod));
                continue;
            }
            final String companion = pending.removeFirst();
            if (!seen.add(companion)) {
                continue;
            }
            final byte[] bytes = previousCompanionBytes(type, companion);
            if (bytes == null) {
                continue;
            }
            COMPANION_SNAPSHOTS.put(companionSnapshotKey(type, companion), bytes.clone());
            final CompanionCalls calls = readCompanionCalls(
                bytes, ownerInternal, controllerAliases(body), holderTypesOf(type));
            if (calls != null) {
                pending.addAll(calls.companions());
                pendingOwners.addAll(calls.ownerMethods());
                pendingOwners.addAll(calls.namedDispatches());
            }
        }
    }

    private static byte[] previousCompanionBytes(final Class<?> type, final String companion) {
        final Class<?> loaded = loadedCompanion(type == null ? null : type.getClassLoader(), companion);
        if (loaded != null) {
            final byte[] observed = definedBytes(loaded);
            if (observed != null) {
                return observed;
            }
        }
        final ClassLoader loader = type == null ? null : type.getClassLoader();
        return resourceBytes(loader, companion + ".class");
    }

    private static Class<?> loadedCompanion(final ClassLoader loader, final String internalName) {
        if (loader == null || internalName == null || internalName.isEmpty()) {
            return null;
        }
        return new RedefinitionService().findLoadedClass(internalName.replace('/', '.'), loader).orElse(null);
    }

    private static String companionSnapshotPrefix(final Class<?> type) {
        return type.getName() + '\0' + System.identityHashCode(type) + '\0';
    }

    private static String companionSnapshotKey(final Class<?> type, final String companion) {
        return companionSnapshotPrefix(type) + companion;
    }

    static void clearCompanionSnapshots() {
        COMPANION_SNAPSHOTS.clear();
        SUPERCLASS_SNAPSHOTS.clear();
        INTERFACE_SNAPSHOTS.clear();
    }

    private static void rememberSuperclassSnapshots(final Class<?> type) {
        if (type == null) {
            return;
        }
        final ClassLoader loader = type.getClassLoader();
        for (Class<?> current = type.getSuperclass(); current != null && current != Object.class;
            current = current.getSuperclass()) {
            if (frameworkBoundary(current, loader)) {
                break;
            }
            final byte[] bytes = currentBytes(current);
            if (bytes != null) {
                SUPERCLASS_SNAPSHOTS.put(superclassSnapshotKey(current), bytes.clone());
            }
        }
    }

    private static final class SavedSuperclassBody {
        private static final SavedSuperclassBody UNPROVABLE = new SavedSuperclassBody(null, false);
        private static final SavedSuperclassBody NOT_APPLICATION = new SavedSuperclassBody(null, true);

        private final String body;
        private final boolean notApplication;
        private final boolean proved;

        private SavedSuperclassBody(final String body, final boolean notApplication) {
            this.body = body;
            this.notApplication = notApplication;
            this.proved = body != null;
        }

        private static SavedSuperclassBody proved(final String body) {
            return new SavedSuperclassBody(body, false);
        }
    }

    private static SavedSuperclassBody savedSuperclassBody(final Class<?> type, final String name) {
        if (type == null || name == null) {
            return SavedSuperclassBody.UNPROVABLE;
        }
        final ClassLoader loader = type.getClassLoader();
        for (Class<?> current = type.getSuperclass(); current != null && current != Object.class;
            current = current.getSuperclass()) {
            if (frameworkBoundary(current, loader)) {
                return SavedSuperclassBody.NOT_APPLICATION;
            }
            final byte[] now = currentBytes(current);
            final ClassBody nowBody = now == null ? null : read(now, current.getClassLoader());
            if (nowBody == null) {
                return SavedSuperclassBody.UNPROVABLE;
            }
            if (!nowBody.bodies.containsKey(name)) {
                continue;
            }
            final byte[] before = SUPERCLASS_SNAPSHOTS.get(superclassSnapshotKey(current));
            if (before == null) {
                return SavedSuperclassBody.UNPROVABLE;
            }
            final ClassBody beforeBody = read(before, current.getClassLoader());
            if (beforeBody == null || !beforeBody.bodies.containsKey(name) || beforeBody.unprovable(name)) {
                return SavedSuperclassBody.UNPROVABLE;
            }
            return SavedSuperclassBody.proved(beforeBody.body(name));
        }
        return SavedSuperclassBody.NOT_APPLICATION;
    }

    private static boolean superclassInitializerChanged(final Class<?> type) {
        if (type == null) {
            return false;
        }
        final ClassLoader loader = type.getClassLoader();
        for (Class<?> current = type.getSuperclass(); current != null && current != Object.class;
            current = current.getSuperclass()) {
            if (frameworkBoundary(current, loader)) {
                break;
            }
            final byte[] before = SUPERCLASS_SNAPSHOTS.get(superclassSnapshotKey(current));
            if (before == null) {
                continue;
            }
            final byte[] now = currentBytes(current);
            final ClassBody nowBody = now == null ? null : read(now, current.getClassLoader());
            final ClassBody beforeBody = read(before, current.getClassLoader());
            if (nowBody == null || beforeBody == null || nowBody.initializerUnprovable || beforeBody.initializerUnprovable
                || !nowBody.initializerBody.equals(beforeBody.initializerBody)) {
                return true;
            }
        }
        return false;
    }

    private static String superclassSnapshotKey(final Class<?> type) {
        return type.getName() + '\0' + System.identityHashCode(type);
    }

    private static void rememberInterfaceSnapshots(final Class<?> type) {
        if (type == null) {
            return;
        }
        final ClassLoader loader = type.getClassLoader();
        final ArrayDeque<Class<?>> interfaces = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current != type && frameworkBoundary(current, loader)) {
                break;
            }
            Collections.addAll(interfaces, current.getInterfaces());
        }
        while (!interfaces.isEmpty()) {
            final Class<?> candidate = interfaces.removeFirst();
            if (!seen.add(candidate)) {
                continue;
            }
            Collections.addAll(interfaces, candidate.getInterfaces());
            if (frameworkBoundary(candidate, loader)) {
                continue;
            }
            final byte[] bytes = currentBytes(candidate);
            if (bytes != null) {
                INTERFACE_SNAPSHOTS.put(interfaceSnapshotKey(candidate), bytes.clone());
            }
        }
    }

    private static String interfaceSnapshotKey(final Class<?> type) {
        return type.getName() + '\0' + System.identityHashCode(type);
    }

    private static boolean interfaceLifecycleChanged(final Class<?> type, final InitView current) {
        if (type == null || current == null || current.externalLifecycle.isEmpty()) {
            return false;
        }
        for (final String dependency : current.externalLifecycle) {
            if (interfaceDependencyChanged(type, dependency)) {
                return true;
            }
        }
        return false;
    }

    private static boolean interfaceDependencyChanged(final Class<?> type, final String dependency) {
        final int split = dependency == null ? -1 : dependency.indexOf('\0');
        if (split <= 0 || split >= dependency.length() - 1) {
            return true;
        }
        final Class<?> candidate = interfaceByInternalName(type, dependency.substring(0, split));
        if (candidate == null) {
            return true;
        }
        if (frameworkBoundary(candidate, type.getClassLoader())) {
            return false;
        }
        final String methodName = dependency.substring(split + 1);
        final byte[] now = currentBytes(candidate);
        final ClassBody nowBody = now == null ? null : read(now, candidate.getClassLoader());
        if (nowBody == null || !nowBody.bodies.containsKey(methodName) || nowBody.unprovable(methodName)) {
            return true;
        }
        final byte[] before = INTERFACE_SNAPSHOTS.get(interfaceSnapshotKey(candidate));
        if (before == null) {
            return true;
        }
        final ClassBody beforeBody = read(before, candidate.getClassLoader());
        if (beforeBody == null || !beforeBody.bodies.containsKey(methodName) || beforeBody.unprovable(methodName)) {
            return true;
        }
        return !nowBody.body(methodName).equals(beforeBody.body(methodName));
    }

    private static Class<?> interfaceByInternalName(final Class<?> type, final String internalName) {
        if (type == null || internalName == null || internalName.isEmpty()) {
            return null;
        }
        final String binary = internalName.replace('/', '.');
        final ClassLoader loader = type.getClassLoader();
        final ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current != type && frameworkBoundary(current, loader)) {
                break;
            }
            Collections.addAll(pending, current.getInterfaces());
        }
        while (!pending.isEmpty()) {
            final Class<?> candidate = pending.removeFirst();
            if (!seen.add(candidate)) {
                continue;
            }
            if (binary.equals(candidate.getName())) {
                return candidate;
            }
            Collections.addAll(pending, candidate.getInterfaces());
        }
        return null;
    }

    static Map<String, byte[]> companionSnapshots(final Class<?> type) {
        if (type == null) {
            return Map.of();
        }
        final String prefix = companionSnapshotPrefix(type);
        final Map<String, byte[]> copied = new LinkedHashMap<>();
        synchronized (COMPANION_SNAPSHOTS) {
            COMPANION_SNAPSHOTS.forEach((key, bytes) -> {
                if (key.startsWith(prefix) && bytes != null) {
                    copied.put(key.substring(prefix.length()), bytes.clone());
                }
            });
        }
        return Map.copyOf(copied);
    }

    static byte[] snapshotBytes(final Class<?> type) {
        final byte[] defined = definedBytes(type);
        return defined != null ? defined : resourceBytes(type);
    }

    static byte[] resourceBytes(final Class<?> type) {
        if (type == null) {
            return null;
        }
        return resourceBytes(type.getClassLoader(), type.getName().replace('.', '/') + ".class");
    }

    private static byte[] resourceBytes(final ClassLoader loader, final String resource) {
        final InputStream input = loader == null
            ? ClassLoader.getSystemResourceAsStream(resource)
            : loader.getResourceAsStream(resource);
        if (input == null) {
            return null;
        }
        try (InputStream stream = input) {
            return stream.readAllBytes();
        } catch (final IOException exception) {
            return null;
        }
    }

    static byte[] returningConstant(final byte[] original, final String methodName, final String constant) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!methodName.equals(name) || descriptor == null || !descriptor.startsWith("()")) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitLdcInsn(constant);
                delegate.visitInsn(Opcodes.ARETURN);
                delegate.visitMaxs(1, (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static boolean getterChanged(
        final Class<?> type,
        final ClassBody current,
        final ClassBody previous,
        final String name
    ) {
        final String currentGetter = current.getter(name);
        if (currentGetter == null) {
            return false;
        }
        final String previousGetter = previous.getter(name);
        if (previousGetter == null || !currentGetter.equals(previousGetter)) {
            return true;
        }
        if (current.unprovable(name) || previous.unprovable(name)) {
            return true;
        }
        final boolean[] unprovable = {false};
        final List<String> currentDeps = expand(current.callees(name), current.callees, unprovable);
        if (unprovable[0] || systemPropertyDependency(current, name, currentDeps)) {
            return true;
        }
        unprovable[0] = false;
        final List<String> previousDeps = expand(previous.callees(name), previous.callees, unprovable);
        if (unprovable[0] || systemPropertyDependency(previous, name, previousDeps)) {
            return true;
        }
        final Set<String> names = new LinkedHashSet<>();
        names.addAll(currentDeps);
        names.addAll(previousDeps);
        for (final String dependency : names) {
            if (current.unprovable(dependency) || previous.unprovable(dependency)
                || !current.body(dependency).equals(previous.body(dependency))) {
                return true;
            }
        }
        final Set<String> companions = new LinkedHashSet<>();
        companions.addAll(current.companions(name));
        companions.addAll(previous.companions(name));
        for (final String dependency : names) {
            companions.addAll(current.companions(dependency));
            companions.addAll(previous.companions(dependency));
        }
        return companionUnproved(type, current, previous, companions);
    }

    private static boolean systemPropertyDependency(
        final ClassBody body,
        final String name,
        final List<String> dependencies
    ) {
        if (reachesSystemProperties(body, name)) {
            return true;
        }
        for (final String dependency : dependencies) {
            if (reachesSystemProperties(body, dependency)) {
                return true;
            }
        }
        return false;
    }

    private static boolean reachesSystemProperties(final ClassBody body, final String method) {
        if (body == null || method == null || body.callSites() == null) {
            return true;
        }
        for (final Map.Entry<String, List<CallSite>> entry : body.callSites().entrySet()) {
            final String key = entry.getKey();
            if (key == null) {
                return true;
            }
            final int split = key.indexOf('\0');
            final String methodName = split < 0 ? key : key.substring(0, split);
            if (!method.equals(methodName)) {
                continue;
            }
            final List<CallSite> calls = entry.getValue();
            if (calls == null) {
                return true;
            }
            for (final CallSite site : calls) {
                if (site == null || unprovableJdkInitializer(site)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean companionUnproved(
        final Class<?> type,
        final ClassBody current,
        final ClassBody previous,
        final Set<String> companions
    ) {
        if (companions.isEmpty()) {
            return false;
        }
        if (type == null || current == null || previous == null) {
            return true;
        }
        final String ownerInternal = type.getName().replace('.', '/');
        final Set<String> holders = holderTypesOf(type);
        final ArrayDeque<String> pendingCompanions = new ArrayDeque<>();
        final ArrayDeque<String> pendingOwners = new ArrayDeque<>();
        final Set<String> seenCompanions = new LinkedHashSet<>();
        final Set<String> seenOwners = new LinkedHashSet<>();
        if (!enqueueCompanions(ownerInternal, pendingCompanions, companions)) {
            return true;
        }
        while (!pendingCompanions.isEmpty() || !pendingOwners.isEmpty()) {
            if (seenCompanions.size() + seenOwners.size() >= DEPENDENCY_BOUND) {
                return true;
            }
            if (!pendingOwners.isEmpty()) {
                final String ownerMethod = pendingOwners.removeFirst();
                if (!seenOwners.add(ownerMethod)) {
                    continue;
                }
                if (!enqueueCompanions(ownerInternal, pendingCompanions, current.companions(ownerMethod))
                    || !enqueueCompanions(ownerInternal, pendingCompanions, previous.companions(ownerMethod))) {
                    return true;
                }
                pendingOwners.addAll(current.callees(ownerMethod));
                pendingOwners.addAll(previous.callees(ownerMethod));
                continue;
            }
            final String companion = pendingCompanions.removeFirst();
            if (!seenCompanions.add(companion)) {
                continue;
            }
            final byte[] now = resourceBytes(type.getClassLoader(), companion + ".class");
            final byte[] before = COMPANION_SNAPSHOTS.get(companionSnapshotKey(type, companion));
            if (now == null || before == null || !Arrays.equals(now, before)) {
                return true;
            }
            final CompanionCalls nowCalls = readCompanionCalls(
                now, ownerInternal, controllerAliases(current), holders);
            final CompanionCalls beforeCalls = readCompanionCalls(
                before, ownerInternal, controllerAliases(previous), holders);
            if (nowCalls == null || beforeCalls == null) {
                return true;
            }
            pendingOwners.addAll(nowCalls.ownerMethods());
            pendingOwners.addAll(beforeCalls.ownerMethods());
            enqueueNamed(current, previous, nowCalls.namedDispatches(), pendingOwners);
            enqueueNamed(current, previous, beforeCalls.namedDispatches(), pendingOwners);
            if (!enqueueCompanions(ownerInternal, pendingCompanions, nowCalls.companions())
                || !enqueueCompanions(ownerInternal, pendingCompanions, beforeCalls.companions())) {
                return true;
            }
        }
        return ownerMethodsUnproved(current, previous, seenOwners);
    }

    private static boolean enqueueCompanions(
        final String ownerInternal,
        final ArrayDeque<String> pending,
        final java.util.Collection<String> companions
    ) {
        for (final String companion : companions) {
            if (!companionOf(ownerInternal, companion)) {
                return false;
            }
            pending.add(companion);
        }
        return true;
    }

    private static boolean ownerMethodsUnproved(
        final ClassBody current,
        final ClassBody previous,
        final Set<String> roots
    ) {
        if (roots.isEmpty()) {
            return false;
        }
        final boolean[] unprovable = {false};
        final List<String> currentDeps = expand(List.copyOf(roots), current.callees(), unprovable);
        if (unprovable[0]) {
            return true;
        }
        unprovable[0] = false;
        final List<String> previousDeps = expand(List.copyOf(roots), previous.callees(), unprovable);
        if (unprovable[0]) {
            return true;
        }
        final Set<String> names = new LinkedHashSet<>();
        names.addAll(currentDeps);
        names.addAll(previousDeps);
        for (final String name : names) {
            if (!current.bodies().containsKey(name) || !previous.bodies().containsKey(name)
                || current.unprovable(name) || previous.unprovable(name)
                || !current.body(name).equals(previous.body(name))) {
                return true;
            }
        }
        return false;
    }

    private record CompanionCalls(Set<String> ownerMethods, Set<String> namedDispatches, Set<String> companions) {
    }

    private record CallSite(
        String owner,
        String name,
        String descriptor,
        int opcode,
        long controllerArguments,
        boolean controllerReceiver
    ) {
    }

    private record Target(ClassBody body, String key) {
    }

    private static ReferenceFlow companionControllerFlow(
        final int access,
        final String descriptor,
        final String ownerInternal,
        final long extraSlots,
        final Set<String> holderTypes
    ) {
        final ReferenceFlow flow = new ReferenceFlow(false, Set.of(), ownerInternal, holderTypes, null);
        if (descriptor != null && ownerInternal != null) {
            int slot = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            for (final Type argument : Type.getArgumentTypes(descriptor)) {
                if (argument.getSort() == Type.OBJECT && ownerInternal.equals(argument.getInternalName())) {
                    flow.markController(slot);
                }
                slot += argument.getSize();
            }
        }
        for (int slot = 0; slot < 63; slot++) {
            if ((extraSlots & (1L << slot)) != 0L) {
                flow.markController(slot);
            }
        }
        final boolean instance = (access & Opcodes.ACC_STATIC) == 0;
        if (instance) {
            flow.markOther(0);
        }
        flow.seedArrayParameters(instance, descriptor);
        flow.demoteObjectParameters(instance, descriptor);
        return flow;
    }

    private static Map<String, Long> controllerAliases(final ClassBody body) {
        final Map<String, Long> masks = new LinkedHashMap<>();
        if (body == null) {
            return masks;
        }
        for (final List<CallSite> sites : body.callSites().values()) {
            for (final CallSite site : sites) {
                if (site.controllerArguments() == 0L || site.owner() == null || site.name() == null
                    || site.descriptor() == null) {
                    continue;
                }
                final String key = site.owner() + '\0' + site.name() + '\0' + site.descriptor();
                masks.merge(key, site.controllerArguments(), (left, right) -> left | right);
            }
        }
        return masks;
    }

    private static void enqueueNamed(
        final ClassBody current,
        final ClassBody previous,
        final Set<String> names,
        final ArrayDeque<String> pending
    ) {
        if (names == null || current == null || previous == null) {
            return;
        }
        for (final String name : names) {
            if (current.bodies().containsKey(name) || previous.bodies().containsKey(name)) {
                pending.add(name);
            }
        }
    }

    private static CompanionCalls readCompanionCalls(
        final byte[] bytes,
        final String ownerInternal,
        final Map<String, Long> aliases,
        final Set<String> holderTypes
    ) {
        try {
            final Set<String> names = new LinkedHashSet<>();
            final Set<String> named = new LinkedHashSet<>();
            final Set<String> companions = new LinkedHashSet<>();
            final boolean[] unreadable = {false};
            final String[] companionName = {""};
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superName,
                    final String[] interfaces
                ) {
                    companionName[0] = name == null ? "" : name;
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    final long extra = aliases.getOrDefault(
                        companionName[0] + '\0' + name + '\0' + descriptor, 0L);
                    return new MethodVisitor(Opcodes.ASM9) {
                        private final ReferenceFlow flow = companionControllerFlow(
                            access, descriptor, ownerInternal, extra, holderTypes);

                        @Override
                        public void visitEnd() {
                            flow.finish();
                            if (flow.tracksController() && (flow.lost() || flow.controllerEscaped())) {
                                unreadable[0] = true;
                            }
                        }

                        @Override
                        public void visitInsn(final int opcode) {
                            flow.insn(opcode);
                        }

                        @Override
                        public void visitIntInsn(final int opcode, final int operand) {
                            flow.intInsn(opcode, operand);
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int variable) {
                            flow.varInsn(opcode, variable);
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String method,
                            final String methodDescriptor,
                            final boolean interfaceMethod
                        ) {
                            final boolean passedController = flow.definiteControllerPassed(
                                opcode, owner, method, methodDescriptor);
                            if (flow.unknownReferenceConsumed() && jdkOrSpringOwner(owner)) {
                                unreadable[0] = true;
                            }
                            note(owner, method, passedController);
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            flow.typeInsn(opcode, type);
                            if (companionOf(ownerInternal, type)) {
                                companions.add(type);
                            }
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode,
                            final String owner,
                            final String field,
                            final String fieldDescriptor
                        ) {
                            flow.field(opcode, fieldDescriptor);
                            if (companionOf(ownerInternal, owner)) {
                                companions.add(owner);
                            }
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String method,
                            final String methodDescriptor,
                            final Handle bootstrap,
                            final Object... arguments
                        ) {
                            if (methodDescriptor != null) {
                                flow.definiteControllerPassed(
                                    Opcodes.INVOKESTATIC,
                                    bootstrap == null ? null : bootstrap.getOwner(),
                                    bootstrap == null ? null : bootstrap.getName(),
                                    methodDescriptor);
                            } else {
                                flow.applyInvoke(Opcodes.INVOKESTATIC, null);
                            }
                            if (bootstrap == null || arguments == null) {
                                unreadable[0] = true;
                                return;
                            }
                            if (!exemptRuntimeBootstrap(ownerInternal, bootstrap, arguments)
                                && (flow.argumentReceivedController() || flow.lost()
                                    || flow.controllerAliasUnprovable() || flow.unknownReferenceConsumed())) {
                                unreadable[0] = true;
                            }
                            note(bootstrap.getOwner(), bootstrap.getName(), false);
                            for (final Object argument : arguments) {
                                noteValue(argument, 0);
                            }
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            flow.jump(opcode, label);
                        }

                        @Override
                        public void visitTableSwitchInsn(
                            final int minimum,
                            final int maximum,
                            final Label defaultLabel,
                            final Label... labels
                        ) {
                            forwardSwitch(defaultLabel, labels);
                        }

                        @Override
                        public void visitLookupSwitchInsn(
                            final Label defaultLabel,
                            final int[] keys,
                            final Label[] labels
                        ) {
                            forwardSwitch(defaultLabel, labels);
                        }

                        private void forwardSwitch(final Label defaultLabel, final Label[] labels) {
                            if (defaultLabel == null || labels == null) {
                                flow.forceLost();
                                unreadable[0] = true;
                                return;
                            }
                            for (final Label label : labels) {
                                if (label == null) {
                                    flow.forceLost();
                                    unreadable[0] = true;
                                    return;
                                }
                            }
                            flow.switchInsn(defaultLabel, labels);
                        }

                        @Override
                        public void visitLabel(final Label label) {
                            flow.label(label);
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            flow.ldc(value);
                            noteValue(value, 0);
                        }

                        private void note(final String owner, final String method, final boolean passedController) {
                            if (owner == null || method == null) {
                                unreadable[0] = true;
                                return;
                            }
                            if (indirectInvocation(owner) || reflectiveInvocation(owner, method)) {
                                unreadable[0] = true;
                                return;
                            }
                            if (ownerInternal.equals(owner)) {
                                if (!method.startsWith("<")) {
                                    names.add(method);
                                }
                                return;
                            }
                            if (companionOf(ownerInternal, owner)) {
                                companions.add(owner);
                                return;
                            }
                            if (passedController && jdkOrSpringOwner(owner)) {
                                unreadable[0] = true;
                                return;
                            }
                            if (applicationTarget(ownerInternal, owner) && !"<clinit>".equals(method)) {
                                unreadable[0] = true;
                            }
                        }

                        private void noteValue(final Object value, final int depth) {
                            if (value instanceof String text) {
                                if (isMethodName(text)) {
                                    named.add(text);
                                    named.add(propertyAccessor("get", text));
                                    named.add(propertyAccessor("is", text));
                                }
                            } else if (value instanceof Handle handle) {
                                if (handle.getOwner() == null || handle.getName() == null) {
                                    unreadable[0] = true;
                                    return;
                                }
                                note(handle.getOwner(), handle.getName(), false);
                            } else if (value instanceof ConstantDynamic dynamic) {
                                if (depth > 4 || dynamic.getBootstrapMethod() == null) {
                                    unreadable[0] = true;
                                    return;
                                }
                                note(dynamic.getBootstrapMethod().getOwner(), dynamic.getBootstrapMethod().getName(), false);
                                for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                                    noteValue(dynamic.getBootstrapMethodArgument(index), depth + 1);
                                }
                                if (dynamic.getDescriptor() != null && dynamic.getDescriptor().contains("String")) {
                                    unreadable[0] = true;
                                }
                            } else if (value != null && !(value instanceof Number) && !(value instanceof Type)
                                && !(value instanceof Boolean) && !(value instanceof Character)) {
                                unreadable[0] = true;
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return unreadable[0] ? null : new CompanionCalls(Set.copyOf(names), Set.copyOf(named), Set.copyOf(companions));
        } catch (final RuntimeException exception) {
            return null;
        }
    }

    private static List<String> expand(
        final List<String> roots,
        final Map<String, List<String>> callees,
        final boolean[] unprovable
    ) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        for (final String root : roots) {
            if (UNRESOLVED.equals(root)) {
                unprovable[0] = true;
                return List.of();
            }
            pending.add(root);
        }
        while (!pending.isEmpty()) {
            if (seen.size() >= DEPENDENCY_BOUND) {
                unprovable[0] = true;
                return List.of();
            }
            final String name = pending.removeFirst();
            if (!seen.add(name)) {
                continue;
            }
            final List<String> next = callees.get(name);
            if (next == null) {
                unprovable[0] = true;
                return List.of();
            }
            for (final String callee : next) {
                if (UNRESOLVED.equals(callee)) {
                    unprovable[0] = true;
                    return List.of();
                }
                pending.add(callee);
            }
        }
        return List.copyOf(seen);
    }

    private static ClassBody readHierarchy(final Class<?> type) {
        ClassBody merged = null;
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            final ClassBody body = read(currentBytes(current), current.getClassLoader());
            if (body == null) {
                return merged == null ? null : merged.asUnreadable();
            }
            merged = merged == null ? body : merged.withInheritedGetters(body);
        }
        return merged;
    }

    private static InitView readInit(final Class<?> type) {
        return readInit(type, Set.of());
    }

    private static InitView readInit(final Class<?> type, final Set<String> configuredLifecycle) {
        final ClassLoader loader = type.getClassLoader();
        final Set<String> leafHolders = holderTypesOf(type);
        ClassBody leaf = null;
        final List<ClassBody> hierarchy = new ArrayList<>();
        final List<ClassBody> supers = new ArrayList<>();
        boolean unprovable = false;
        boolean initializerPresent = false;
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current != type && frameworkBoundary(current, loader)) {
                break;
            }
            final ClassBody body = read(currentBytes(current), current.getClassLoader(),
                current == type ? null : leafHolders);
            if (body == null) {
                unprovable = true;
                break;
            }
            hierarchy.add(body);
            if (current == type) {
                leaf = body;
            } else {
                supers.add(body);
            }
            initializerPresent |= body.initializerPresent;
            if (body.initializerUnprovable) {
                unprovable = true;
                break;
            }
        }
        if (leaf == null) {
            return new InitView(null, List.of(), Set.of(), true, false, Set.of(), Set.of());
        }
        if (unprovable) {
            return new InitView(leaf, List.copyOf(supers), Set.of(), true, initializerPresent, Set.of(), Set.of());
        }
        final Set<String> reachable = new LinkedHashSet<>();
        final Set<String> companions = new LinkedHashSet<>();
        final Set<String> externalLifecycle = new LinkedHashSet<>();
        final boolean[] expansionUnprovable = {false};
        expandInheritedInitialization(type, hierarchy, reachable, companions, externalLifecycle,
            expansionUnprovable, configuredLifecycle);
        if (expansionUnprovable[0]) {
            return new InitView(leaf, List.copyOf(supers), Set.of(), true, initializerPresent, Set.of(), Set.of());
        }
        return new InitView(leaf, List.copyOf(supers), Set.copyOf(reachable), false, initializerPresent,
            Set.copyOf(companions), Set.copyOf(externalLifecycle));
    }

    private static void expandInheritedInitialization(
        final Class<?> type,
        final List<ClassBody> hierarchy,
        final Set<String> reachable,
        final Set<String> companions,
        final Set<String> externalLifecycle,
        final boolean[] unprovable,
        final Set<String> configuredLifecycle
    ) {
        final ArrayDeque<Target> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        for (final ClassBody body : hierarchy) {
            companions.addAll(body.companions("<init>"));
            companions.addAll(body.companions("<clinit>"));
            seedInitializers(body, hierarchy, pending, unprovable, type.getClassLoader());
            if (unprovable[0]) {
                return;
            }
        }
        seedInterfaceLifecycle(type, hierarchy, pending, unprovable);
        if (unprovable[0]) {
            return;
        }
        if (!seedFrameworkLifecycle(type, hierarchy, pending)) {
            unprovable[0] = true;
            return;
        }
        seedConfiguredLifecycle(type, hierarchy, configuredLifecycle, pending, unprovable);
        if (unprovable[0]) {
            return;
        }
        final ClassLoader loader = type.getClassLoader();
        while (!pending.isEmpty()) {
            if (seen.size() >= DEPENDENCY_BOUND) {
                unprovable[0] = true;
                return;
            }
            final Target target = pending.removeFirst();
            final String id = target.body().internalName() + '\0' + target.key();
            if (!seen.add(id)) {
                continue;
            }
            final int split = target.key().indexOf('\0');
            final String methodName = split < 0 ? target.key() : target.key().substring(0, split);
            if (methodName.startsWith("<")) {
                continue;
            }
            if (target.body().unprovable(methodName)) {
                unprovable[0] = true;
                return;
            }
            if (!hierarchyOwns(hierarchy, target.body())) {
                externalLifecycle.add(target.body().internalName() + '\0' + methodName);
                for (final CallSite site : target.body().callSites().getOrDefault(target.key(), List.of())) {
                    enqueueExternalSite(site, target.body(), hierarchy, pending, unprovable, loader);
                    if (unprovable[0]) {
                        return;
                    }
                }
                continue;
            }
            reachable.add(id);
            companions.addAll(target.body().companions(methodName));
            for (final CallSite site : target.body().callSites().getOrDefault(target.key(), List.of())) {
                enqueueSite(site, target.body(), hierarchy, pending, unprovable, loader);
                if (unprovable[0]) {
                    return;
                }
            }
        }
    }

    private static void seedInterfaceLifecycle(
        final Class<?> type,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable
    ) {
        if (type == null) {
            return;
        }
        final ClassLoader loader = type.getClassLoader();
        final ArrayDeque<Class<?>> interfaces = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current != type && frameworkBoundary(current, loader)) {
                break;
            }
            Collections.addAll(interfaces, current.getInterfaces());
        }
        while (!interfaces.isEmpty()) {
            final Class<?> candidate = interfaces.removeFirst();
            if (!seen.add(candidate)) {
                continue;
            }
            Collections.addAll(interfaces, candidate.getInterfaces());
            if (excluded(candidate)) {
                continue;
            }
            final byte[] bytes = currentBytes(candidate);
            final ClassBody body = bytes == null ? null : read(bytes, candidate.getClassLoader());
            if (body == null) {
                if (unreadLifecycleUnprovable(candidate)) {
                    unprovable[0] = true;
                    return;
                }
                continue;
            }
            for (final String key : body.lifecycleKeys()) {
                final Integer access = body.methodAccess().get(key);
                if (access == null || (access & Opcodes.ACC_ABSTRACT) != 0 || (access & Opcodes.ACC_STATIC) != 0) {
                    continue;
                }
                if (hierarchyDeclares(hierarchy, key)) {
                    continue;
                }
                final int split = key.indexOf('\0');
                final String methodName = split < 0 ? key : key.substring(0, split);
                if (body.unprovable(methodName)) {
                    unprovable[0] = true;
                    return;
                }
                pending.add(new Target(body, key));
            }
        }
    }

    private static boolean unreadLifecycleUnprovable(final Class<?> candidate) {
        try {
            for (final java.lang.reflect.Method method : candidate.getDeclaredMethods()) {
                if (!method.isDefault()) {
                    continue;
                }
                if ("afterPropertiesSet".equals(method.getName())
                    || singletonCallback(method.getModifiers(), method.getName(), Type.getMethodDescriptor(method))
                    || instanceSetter(method.getModifiers(), method.getName(), Type.getMethodDescriptor(method))
                    || reflectiveLifecycleAnnotation(method)) {
                    return true;
                }
            }
            return false;
        } catch (final RuntimeException | LinkageError exception) {
            return !excluded(candidate);
        }
    }

    private static boolean reflectiveLifecycleAnnotation(final java.lang.reflect.Method method) {
        for (final java.lang.annotation.Annotation annotation : method.getDeclaredAnnotations()) {
            final String name = annotation.annotationType().getName();
            if (name.endsWith("PostConstruct") || name.endsWith("PreDestroy") || name.endsWith(".Inject")
                || name.endsWith(".Autowired") || name.endsWith(".Resource") || name.endsWith(".Value")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hierarchyDeclares(final List<ClassBody> hierarchy, final String key) {
        for (final ClassBody body : hierarchy) {
            if (body.methodAccess().containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hierarchyOwns(final List<ClassBody> hierarchy, final ClassBody body) {
        final String name = body.internalName();
        for (final ClassBody candidate : hierarchy) {
            if (candidate == body || candidate.internalName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static void seedInitializers(
        final ClassBody body,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable,
        final ClassLoader loader
    ) {
        for (final Map.Entry<String, List<CallSite>> entry : body.callSites().entrySet()) {
            final int split = entry.getKey().indexOf('\0');
            final String methodName = split < 0 ? entry.getKey() : entry.getKey().substring(0, split);
            if (!"<init>".equals(methodName) && !"<clinit>".equals(methodName)) {
                continue;
            }
            for (final CallSite site : entry.getValue()) {
                enqueueSite(site, body, hierarchy, pending, unprovable, loader);
                if (unprovable[0]) {
                    return;
                }
            }
        }
        for (final String key : body.lifecycleKeys()) {
            pending.add(new Target(body, key));
        }
    }

    private static void seedConfiguredLifecycle(
        final Class<?> type,
        final List<ClassBody> hierarchy,
        final Set<String> names,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable
    ) {
        if (names == null || names.isEmpty() || hierarchy == null) {
            return;
        }
        for (final String name : names) {
            if (name == null || name.isEmpty() || name.charAt(0) == '<') {
                continue;
            }
            final int dot = name.lastIndexOf('.');
            final boolean qualified = dot > 0 && dot < name.length() - 1;
            final String methodName = qualified ? name.substring(dot + 1) : name;
            final String declaringClass = qualified ? name.substring(0, dot) : null;
            if (methodName.isEmpty() || methodName.charAt(0) == '<') {
                unprovable[0] = true;
                return;
            }
            if (!seedNamedLifecycle(type, hierarchy, declaringClass, methodName, pending, unprovable)) {
                unprovable[0] = true;
                return;
            }
            if (unprovable[0]) {
                return;
            }
        }
    }

    private static boolean seedNamedLifecycle(
        final Class<?> type,
        final List<ClassBody> hierarchy,
        final String declaringClass,
        final String methodName,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable
    ) {
        final boolean namedClass = declaringClass != null && hierarchyDeclaresClass(hierarchy, declaringClass);
        if (configuredStaticLifecycle(hierarchy, declaringClass, methodName)) {
            unprovable[0] = true;
            return false;
        }
        boolean seeded = false;
        if (declaringClass == null) {
            for (final ClassBody body : hierarchy) {
                seeded |= enqueueConfiguredMethod(body, methodName, pending, true);
            }
        } else if (namedClass) {
            seeded = enqueueFromNamedClass(hierarchy, declaringClass, methodName, pending);
        }
        if (!seeded) {
            final String interfaceName = namedClass || declaringClass == null ? null : declaringClass;
            seeded = seedInterfaceConfigured(type, hierarchy, interfaceName, methodName, pending, unprovable);
        }
        if (unprovable[0]) {
            return false;
        }
        return declaringClass == null || seeded;
    }

    private static boolean configuredStaticLifecycle(
        final List<ClassBody> hierarchy,
        final String declaringClass,
        final String methodName
    ) {
        if (hierarchy == null || methodName == null || methodName.isEmpty()) {
            return false;
        }
        boolean inScope = declaringClass == null;
        for (final ClassBody body : hierarchy) {
            if (!inScope) {
                if (body == null || !declaringClass.equals(binaryName(body))) {
                    continue;
                }
                inScope = true;
            }
            if (matchingStaticLifecycle(body, methodName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean enqueueFromNamedClass(
        final List<ClassBody> hierarchy,
        final String declaringClass,
        final String methodName,
        final ArrayDeque<Target> pending
    ) {
        int declaringIndex = -1;
        for (int index = 0; index < hierarchy.size(); index++) {
            if (declaringClass.equals(binaryName(hierarchy.get(index)))) {
                declaringIndex = index;
                break;
            }
        }
        if (declaringIndex < 0) {
            return false;
        }
        boolean seeded = false;
        for (int index = 0; index <= declaringIndex; index++) {
            seeded |= enqueueConfiguredMethod(hierarchy.get(index), methodName, pending, true);
        }
        if (seeded) {
            return true;
        }
        for (int index = declaringIndex + 1; index < hierarchy.size(); index++) {
            if (enqueueConfiguredMethod(hierarchy.get(index), methodName, pending, true)) {
                return true;
            }
        }
        return false;
    }

    private static boolean seedInterfaceConfigured(
        final Class<?> type,
        final List<ClassBody> hierarchy,
        final String declaringClass,
        final String methodName,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable
    ) {
        if (type == null) {
            return false;
        }
        boolean seeded = false;
        final ClassLoader loader = type.getClassLoader();
        final ArrayDeque<Class<?>> interfaces = new ArrayDeque<>();
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current != type && frameworkBoundary(current, loader)) {
                break;
            }
            Collections.addAll(interfaces, current.getInterfaces());
        }
        while (!interfaces.isEmpty()) {
            final Class<?> candidate = interfaces.removeFirst();
            if (!seen.add(candidate)) {
                continue;
            }
            Collections.addAll(interfaces, candidate.getInterfaces());
            if (excluded(candidate)) {
                continue;
            }
            if (declaringClass != null && !declaringClass.equals(candidate.getName())) {
                continue;
            }
            final byte[] bytes = currentBytes(candidate);
            final ClassBody body = bytes == null ? null : read(bytes, candidate.getClassLoader());
            if (body == null) {
                if (interfaceDeclaresConfigured(candidate, methodName)) {
                    unprovable[0] = true;
                    return false;
                }
                continue;
            }
            seeded |= enqueueConfiguredMethod(body, methodName, pending, false);
        }
        return seeded;
    }

    private static boolean interfaceDeclaresConfigured(final Class<?> candidate, final String methodName) {
        try {
            for (final java.lang.reflect.Method method : candidate.getDeclaredMethods()) {
                if (method.isDefault() && methodName.equals(method.getName())) {
                    return true;
                }
            }
            return false;
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
    }

    private static boolean enqueueConfiguredMethod(
        final ClassBody body,
        final String methodName,
        final ArrayDeque<Target> pending,
        final boolean allowPrivate
    ) {
        boolean seeded = false;
        for (final Map.Entry<String, Integer> entry : body.methodAccess().entrySet()) {
            final int split = entry.getKey().indexOf('\0');
            final String declared = split < 0 ? entry.getKey() : entry.getKey().substring(0, split);
            if (!methodName.equals(declared)) {
                continue;
            }
            final int access = entry.getValue();
            if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE
                | Opcodes.ACC_SYNTHETIC)) != 0) {
                continue;
            }
            if (!allowPrivate && (access & Opcodes.ACC_PRIVATE) != 0) {
                continue;
            }
            pending.add(new Target(body, entry.getKey()));
            seeded = true;
        }
        return seeded;
    }

    private static boolean matchingStaticLifecycle(final ClassBody body, final String methodName) {
        if (body == null || methodName == null) {
            return false;
        }
        for (final Map.Entry<String, Integer> entry : body.methodAccess().entrySet()) {
            final int split = entry.getKey().indexOf('\0');
            final String declared = split < 0 ? entry.getKey() : entry.getKey().substring(0, split);
            if (!methodName.equals(declared)) {
                continue;
            }
            final String descriptor = split < 0 ? "" : entry.getKey().substring(split + 1);
            if (!descriptor.isEmpty() && !descriptor.startsWith("()")) {
                continue;
            }
            final int access = entry.getValue();
            if ((access & Opcodes.ACC_STATIC) == 0
                || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean hierarchyDeclaresClass(final List<ClassBody> hierarchy, final String binaryName) {
        for (final ClassBody body : hierarchy) {
            if (binaryName.equals(binaryName(body))) {
                return true;
            }
        }
        return false;
    }

    private static String binaryName(final ClassBody body) {
        final String internal = body.internalName();
        return internal == null ? "" : internal.replace('/', '.');
    }

    private static void enqueueExternalSite(
        final CallSite site,
        final ClassBody caller,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable,
        final ClassLoader loader
    ) {
        if (site.owner() != null && site.name() != null && site.descriptor() != null
            && caller.internalName() != null && site.owner().equals(caller.internalName())
            && !site.name().startsWith("<")) {
            final Target override = hierarchyOverride(hierarchy, site.name() + '\0' + site.descriptor());
            if (override != null) {
                pending.add(override);
                return;
            }
        }
        enqueueSite(site, caller, hierarchy, pending, unprovable, loader);
    }

    private static void enqueueSite(
        final CallSite site,
        final ClassBody caller,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending,
        final boolean[] unprovable,
        final ClassLoader loader
    ) {
        if (site.owner() == null || site.name() == null || site.descriptor() == null) {
            unprovable[0] = true;
            return;
        }
        if (site.name().startsWith("<")) {
            if ("<init>".equals(site.name())) {
                if (externalApplicationInit(caller, site.owner(), hierarchy)) {
                    unprovable[0] = true;
                } else if (frameworkSuperInit(site)
                    && !enqueueFrameworkSuperCallbacks(site, hierarchy, pending, loader)) {
                    unprovable[0] = true;
                } else if (jdkConstructorReaches(site)) {
                    unprovable[0] = true;
                }
            }
            return;
        }
        if (companionOf(caller.internalName(), site.owner())) {
            return;
        }
        if (excludedName(site.owner().replace('/', '.'))) {
            if (frameworkSuperclassCall(site)) {
                if (site.opcode() == Opcodes.INVOKEINTERFACE) {
                    final Target implementation = hierarchyOverride(
                        hierarchy, site.name() + '\0' + site.descriptor());
                    if (implementation != null) {
                        pending.add(implementation);
                        return;
                    }
                }
                if (!followFrameworkInstance(site.owner(), site.name() + '\0' + site.descriptor(), loader, hierarchy,
                    pending, new LinkedHashSet<>(), true)) {
                    unprovable[0] = true;
                }
            } else if (applicationCallbackInterface(site) || jdkInitializationUnproved(site, caller, loader)) {
                unprovable[0] = true;
            }
            return;
        }
        final Target target = resolveCall(site, hierarchy);
        if (target == null) {
            unprovable[0] = true;
            return;
        }
        pending.add(target);
    }

    private static boolean applicationCallbackInterface(final CallSite site) {
        if (site.opcode() != Opcodes.INVOKEINTERFACE || site.owner() == null) {
            return false;
        }
        final String owner = site.owner();
        return "java/util/Comparator".equals(owner)
            || "java/lang/Runnable".equals(owner)
            || "java/util/concurrent/Callable".equals(owner)
            || owner.startsWith("java/util/function/");
    }

    private static boolean unprovableJdkInitializer(final CallSite site) {
        if (site.owner() == null || site.name() == null || site.descriptor() == null || site.name().isEmpty()
            || site.name().charAt(0) == '<' || !jdkOwner(site.owner())) {
            return false;
        }
        return jdkInitializerReachesApplication(site.owner(), site.name(), site.descriptor(), new LinkedHashSet<>());
    }

    private static boolean jdkConstructorReaches(final CallSite site) {
        return site.owner() != null && site.descriptor() != null && jdkOwner(site.owner())
            && !"java/lang/Object".equals(site.owner())
            && jdkMethodReachesApplication(site.owner(), "<init>", site.descriptor(), new LinkedHashSet<>());
    }

    private static boolean jdkInitializationUnproved(
        final CallSite site, final ClassBody caller, final ClassLoader loader) {
        if (site.opcode() != Opcodes.INVOKEINTERFACE
            && (site.opcode() != Opcodes.INVOKEVIRTUAL || !overridableOrAbstract(site))) {
            return unprovableJdkInitializer(site);
        }
        final String concrete = provedNew(caller, site, loader);
        if (concrete == null || !jdkOwner(concrete)) {
            return true;
        }
        final MethodBody implementation = methodBody(concrete, site.name(), site.descriptor(),
            ClassLoader.getPlatformClassLoader());
        return implementation == null || implementation.dynamic()
            || (implementation.access() & Opcodes.ACC_ABSTRACT) != 0
            || jdkMethodReachesApplication(concrete, site.name(), site.descriptor(), new LinkedHashSet<>(),
                true, false);
    }

    private static boolean overridableOrAbstract(final CallSite site) {
        final MethodBody body = methodBody(site.owner(), site.name(), site.descriptor(),
            ClassLoader.getPlatformClassLoader());
        return body == null || (body.access() & Opcodes.ACC_ABSTRACT) != 0
            || applicationOverridable(site.owner(), site.name(), site.descriptor());
    }

    private static String provedNew(final ClassBody caller, final CallSite site, final ClassLoader loader) {
        if (caller == null || caller.callSites() == null || site.owner() == null || site.descriptor() == null) {
            return null;
        }
        String key = null;
        int match = 0;
        for (final Map.Entry<String, List<CallSite>> entry : caller.callSites().entrySet()) {
            match = 0;
            for (final CallSite other : entry.getValue()) {
                if (other == site) {
                    key = entry.getKey();
                    break;
                }
                if (other.opcode() == site.opcode() && site.owner().equals(other.owner())
                    && site.name().equals(other.name()) && site.descriptor().equals(other.descriptor())) {
                    match++;
                }
            }
            if (key != null) {
                break;
            }
        }
        if (key == null) {
            return null;
        }
        final int split = key.indexOf('\0');
        final String body = caller.body(split < 0 ? key : key.substring(0, split));
        final String marker = site.opcode() + ":" + site.owner() + "." + site.name() + site.descriptor()
            + ":" + (site.opcode() == Opcodes.INVOKEINTERFACE) + ";";
        int at = -1;
        int seen = 0;
        for (int from = 0; body != null && from < body.length();) {
            final int found = body.indexOf(marker, from);
            if (found < 0) {
                break;
            }
            if (seen++ == match) {
                at = found;
                break;
            }
            from = found + marker.length();
        }
        if (at <= 0) {
            return null;
        }
        int needed = 1;
        for (final Type argument : Type.getArgumentTypes(site.descriptor())) {
            needed += argument.getSize();
        }
        int cursor = at;
        String source = null;
        while (needed > 0 && cursor > 0 && body.charAt(cursor - 1) == ';') {
            final int start = producerStart(body, cursor - 1);
            if (start < 0) {
                return null;
            }
            needed -= body.startsWith("ldc:j:", start) || body.startsWith("ldc:d:", start) ? 2 : 1;
            if (needed == 0) {
                source = body.substring(start, cursor);
            }
            cursor = start;
        }
        if (source != null && source.startsWith("187:")) {
            final int typeEnd = source.indexOf(';');
            return typeEnd > 4 ? source.substring(4, typeEnd) : null;
        }
        if (source == null || (!source.startsWith("178:") && !source.startsWith("180:"))) {
            return null;
        }
        final int desc = fieldDescriptor(source);
        final String field = desc > 4 ? source.substring(4, desc) : null;
        final int dot = field == null ? -1 : field.lastIndexOf('.');
        if (dot <= 0) {
            return null;
        }
        final ClassBody host = field.startsWith(caller.internalName() + ".") ? caller
            : read(frameworkBytes(field.substring(0, dot), loader), loader);
        if (host == null) {
            return null;
        }
        final String init = host.body("<clinit>") + host.body("<init>");
        return allocatedType(host, init, field, loader);
    }

    private static int producerStart(final String body, final int endSemi) {
        final int neu = body.lastIndexOf("187:", endSemi);
        if (neu >= 0 && newEndsAt(body, neu, endSemi)) {
            return neu;
        }
        final int ldc = body.lastIndexOf("ldc:", endSemi);
        if (ldc >= 0 && textEnd(body, ldc) == endSemi) {
            return ldc;
        }
        final int field = Math.max(body.lastIndexOf("178:", endSemi), body.lastIndexOf("180:", endSemi));
        return field >= 0 && textEnd(body, field) == endSemi ? field : -1;
    }

    private static boolean newEndsAt(final String body, final int neu, final int endSemi) {
        final int typeEnd = body.indexOf(';', neu + 4);
        if (typeEnd <= neu || typeEnd >= endSemi) {
            return false;
        }
        final String type = body.substring(neu + 4, typeEnd);
        final String idiom = "187:" + type + ";89;183:" + type + ".<init>";
        if (!body.startsWith(idiom, neu)) {
            return false;
        }
        final int flag = body.indexOf(':', neu + idiom.length());
        if (flag < 0 || flag > endSemi) {
            return false;
        }
        if (body.startsWith(":false;", flag)) {
            return flag + 6 == endSemi;
        }
        return body.startsWith(":true;", flag) && flag + 5 == endSemi;
    }

    private static int textEnd(final String body, final int start) {
        if (body.startsWith("ldc:s:", start)) {
            final int mark = body.indexOf(':', start + 6);
            return mark < 0 ? -1 : mark + 1 + Integer.parseInt(body.substring(start + 6, mark));
        }
        if (body.startsWith("ldc:", start)) {
            return body.indexOf(';', start + 4);
        }
        final String token = body.substring(start);
        final int desc = fieldDescriptor(token);
        if (desc < 0) {
            return -1;
        }
        int end = desc;
        while (end < token.length() && token.charAt(end) == '[') {
            end++;
        }
        if (end < token.length() && token.charAt(end) == 'L') {
            end = token.indexOf(';', end);
            if (end < 0) {
                return -1;
            }
        }
        return start + end + 1;
    }

    private static int fieldDescriptor(final String token) {
        final int dot = token.indexOf('.');
        if (dot < 0) {
            return -1;
        }
        for (int index = dot + 1; index < token.length(); index++) {
            final char ch = token.charAt(index);
            if (ch == 'L' || ch == '[' || ("BCDFIJSZ".indexOf(ch) >= 0 && index + 1 < token.length()
                && token.charAt(index + 1) == ';')) {
                return index;
            }
        }
        return -1;
    }

    private static String allocatedType(
        final ClassBody host,
        final String init,
        final String field,
        final ClassLoader loader
    ) {
        String foundType = null;
        for (int from = 0; from < init.length();) {
            final int neu = init.indexOf("187:", from);
            if (neu < 0) {
                break;
            }
            final int typeEnd = init.indexOf(';', neu + 4);
            if (typeEnd < 0) {
                break;
            }
            final String type = init.substring(neu + 4, typeEnd);
            final String idiom = "187:" + type + ";89;183:" + type + ".<init>";
            final int tail = init.startsWith(idiom, neu) ? init.indexOf(":false;", neu + idiom.length()) : -1;
            if (tail > neu && tail < neu + idiom.length() + 48 && storesField(init, tail + 7, field)) {
                foundType = foundType == null || foundType.equals(type) ? type : "";
            }
            from = typeEnd + 1;
        }
        if (foundType == null || foundType.isEmpty() || !jdkOwner(foundType) || fieldStores(host, field) != 1
            || !declaredFinalField(field, loader)) {
            return null;
        }
        return foundType;
    }

    private static boolean declaredFinalField(final String field, final ClassLoader loader) {
        if (field == null) {
            return false;
        }
        final int dot = field.lastIndexOf('.');
        if (dot <= 0 || dot >= field.length() - 1) {
            return false;
        }
        final String fieldName = field.substring(dot + 1);
        String internal = field.substring(0, dot);
        final Set<String> seen = new LinkedHashSet<>();
        for (int depth = 0; depth < 8 && internal != null && !internal.isEmpty() && internal.charAt(0) != '['
            && !"java/lang/Object".equals(internal) && seen.add(internal); depth++) {
            final byte[] bytes = fieldOwnerBytes(internal, loader);
            if (bytes == null) {
                return false;
            }
            final int[] access = {-1};
            final String[] superName = {null};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version,
                        final int flags,
                        final String name,
                        final String signature,
                        final String superNameValue,
                        final String[] interfaces
                    ) {
                        superName[0] = superNameValue;
                    }

                    @Override
                    public org.objectweb.asm.FieldVisitor visitField(
                        final int flags,
                        final String name,
                        final String descriptor,
                        final String signature,
                        final Object value
                    ) {
                        if (access[0] < 0 && fieldName.equals(name)) {
                            access[0] = flags;
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException exception) {
                return false;
            }
            if (access[0] >= 0) {
                return (access[0] & Opcodes.ACC_FINAL) != 0;
            }
            internal = superName[0];
        }
        return false;
    }

    private static byte[] fieldOwnerBytes(final String internalName, final ClassLoader loader) {
        final byte[] resources = frameworkBytes(internalName, loader);
        if (resources != null) {
            return resources;
        }
        if (loader == null || internalName == null || internalName.isEmpty()) {
            return null;
        }
        final Class<?> loaded = new RedefinitionService()
            .findLoadedClass(internalName.replace('/', '.'), loader)
            .orElse(null);
        return loaded == null ? null : currentBytes(loaded);
    }

    private static boolean storesField(final String body, final int at, final String field) {
        if ((!body.startsWith("179:" + field, at) && !body.startsWith("181:" + field, at)) || field == null) {
            return false;
        }
        final int next = at + 4 + field.length();
        return next < body.length() && descriptorStart(body.charAt(next));
    }

    private static int fieldStores(final ClassBody host, final String field) {
        int puts = 0;
        if (host.bodies() == null || field == null) {
            return 0;
        }
        for (final Map.Entry<String, String> entry : host.bodies().entrySet()) {
            if (entry.getKey().indexOf('\0') >= 0 || entry.getValue() == null) {
                continue;
            }
            final String body = entry.getValue();
            for (final String opcode : List.of("179:", "181:")) {
                final String token = opcode + field;
                for (int from = 0; from < body.length();) {
                    final int put = body.indexOf(token, from);
                    if (put < 0) {
                        break;
                    }
                    final int next = put + token.length();
                    if (next < body.length() && descriptorStart(body.charAt(next))) {
                        puts++;
                    }
                    from = put + token.length();
                }
            }
        }
        return puts;
    }

    private static boolean descriptorStart(final char next) {
        return next == 'L' || next == '[' || "BCDFIJSZ".indexOf(next) >= 0;
    }

    private static boolean systemPropertiesDispatch(final String owner, final String name) {
        return "java/lang/System".equals(owner) && ("getProperty".equals(name) || "getProperties".equals(name)
            || "setProperty".equals(name) || "clearProperty".equals(name));
    }

    private static boolean jdkInitializerReachesApplication(
        final String owner,
        final String name,
        final String descriptor,
        final Set<String> seen
    ) {
        if (owner == null || name == null || descriptor == null || name.isEmpty() || name.charAt(0) == '<'
            || !jdkOwner(owner)) {
            return false;
        }
        return jdkMethodReachesApplication(owner, name, descriptor, seen);
    }

    private static boolean jdkMethodReachesApplication(
        final String owner,
        final String name,
        final String descriptor,
        final Set<String> seen
    ) {
        return jdkMethodReachesApplication(owner, name, descriptor, seen, false, false);
    }

    private static boolean jdkMethodReachesApplication(
        final String owner,
        final String name,
        final String descriptor,
        final Set<String> seen,
        final boolean exactConcrete,
        final boolean constructingThrowable
    ) {
        if (owner == null || name == null || descriptor == null || name.isEmpty() || !jdkOwner(owner)
            || (name.charAt(0) == '<' && !"<init>".equals(name))) {
            return false;
        }
        if (systemPropertiesDispatch(owner, name)) {
            return true;
        }
        final String id = owner + '\0' + name + '\0' + descriptor;
        if (!seen.add(id) || seen.size() > 24) {
            return false;
        }
        final MethodBody body = methodBody(owner, name, descriptor, ClassLoader.getPlatformClassLoader());
        if (body == null || body.calls() == null) {
            return false;
        }
        for (final DirectCall call : body.calls()) {
            if (jdkCallReachesApplication(call, seen, exactConcrete, constructingThrowable)) {
                return true;
            }
        }
        return false;
    }

    private static boolean jdkCallReachesApplication(final DirectCall call, final Set<String> seen) {
        return jdkCallReachesApplication(call, seen, false, false);
    }

    private static boolean jdkCallReachesApplication(
        final DirectCall call,
        final Set<String> seen,
        final boolean exactConcrete,
        final boolean constructingThrowable
    ) {
        if (call == null || call.owner() == null || call.name() == null || call.descriptor() == null
            || call.name().isEmpty()) {
            return true;
        }
        if (call.owner().charAt(0) == '[') {
            return false;
        }
        if ("<init>".equals(call.name())) {
            if (!jdkOwner(call.owner()) || "java/lang/Object".equals(call.owner())) {
                return false;
            }
            final boolean throwable = constructingThrowable
                || (exactConcrete && throwableType(call.owner()));
            return jdkMethodReachesApplication(call.owner(), "<init>", call.descriptor(), seen,
                exactConcrete, throwable);
        }
        if (constructingThrowable && "fillInStackTrace".equals(call.name())) {
            return false;
        }
        if (call.name().charAt(0) == '<' || !jdkOwner(call.owner())) {
            return true;
        }
        if (call.opcode() == Opcodes.INVOKEINTERFACE) {
            return true;
        }
        if (call.opcode() == Opcodes.INVOKEVIRTUAL
            && applicationOverridable(call.owner(), call.name(), call.descriptor())) {
            return true;
        }
        return jdkMethodReachesApplication(call.owner(), call.name(), call.descriptor(), seen,
            exactConcrete, constructingThrowable);
    }

    private static boolean applicationOverridable(final String owner, final String name, final String descriptor) {
        if (owner == null || owner.isEmpty() || owner.charAt(0) == '['
            || (!owner.startsWith("java/") && !owner.startsWith("javax/"))) {
            return false;
        }
        final MethodBody body = methodBody(owner, name, descriptor, ClassLoader.getPlatformClassLoader());
        if (body == null) {
            return true;
        }
        final int access = body.access();
        if ((access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) != 0) {
            return false;
        }
        if ((access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) == 0) {
            return false;
        }
        final int classAccess = jdkClassAccess(owner);
        if (classAccess < 0) {
            return true;
        }
        return (classAccess & Opcodes.ACC_PUBLIC) != 0 && (classAccess & Opcodes.ACC_FINAL) == 0;
    }

    private static int jdkClassAccess(final String owner) {
        return JDK_CLASS_ACCESS.computeIfAbsent(owner, ControllerRefreshEvidence::readJdkClassAccess);
    }

    private static int readJdkClassAccess(final String owner) {
        final byte[] bytes = frameworkBytes(owner, ClassLoader.getPlatformClassLoader());
        if (bytes == null) {
            return -1;
        }
        final int[] flags = {-1};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superName,
                    final String[] interfaces
                ) {
                    flags[0] = access;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            return -1;
        }
        return flags[0];
    }

    private static boolean throwableType(final String owner) {
        String current = owner;
        for (int depth = 0; depth < 16 && current != null && !current.isEmpty(); depth++) {
            if ("java/lang/Throwable".equals(current)) {
                return true;
            }
            if ("java/lang/Object".equals(current)) {
                return false;
            }
            final String parent = JDK_SUPER_NAME.computeIfAbsent(current, ControllerRefreshEvidence::readJdkSuperName);
            if (parent == null || parent.isEmpty() || parent.equals(current)) {
                return false;
            }
            current = parent;
        }
        return false;
    }

    private static String readJdkSuperName(final String owner) {
        final byte[] bytes = frameworkBytes(owner, ClassLoader.getPlatformClassLoader());
        if (bytes == null) {
            return "";
        }
        final String[] superName = {""};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superNameValue,
                    final String[] interfaces
                ) {
                    superName[0] = superNameValue == null ? "" : superNameValue;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            return "";
        }
        return superName[0];
    }

    private static boolean externalApplicationInit(
        final ClassBody caller,
        final String owner,
        final List<ClassBody> hierarchy
    ) {
        if (owner == null || caller.internalName().equals(owner) || companionOf(caller.internalName(), owner)
            || !applicationTarget(caller.internalName(), owner)) {
            return false;
        }
        for (final ClassBody body : hierarchy) {
            if (owner.equals(body.internalName())) {
                return false;
            }
        }
        return true;
    }

    private static boolean frameworkSuperInit(final CallSite site) {
        if (site.opcode() != Opcodes.INVOKESPECIAL || !site.controllerReceiver() || site.owner() == null) {
            return false;
        }
        if ("java/lang/Object".equals(site.owner())) {
            return false;
        }
        return excludedName(site.owner().replace('/', '.'));
    }

    private static boolean enqueueFrameworkSuperCallbacks(
        final CallSite site,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending,
        final ClassLoader loader
    ) {
        final Set<String> seen = new LinkedHashSet<>();
        final Set<String> seenHelpers = new LinkedHashSet<>();
        String owner = site.owner();
        String descriptor = site.descriptor();
        while (owner != null && !"java/lang/Object".equals(owner)) {
            if (!seen.add(owner + '\0' + descriptor) || seen.size() > 8) {
                return false;
            }
            final byte[] bytes = frameworkBytes(owner, loader);
            if (bytes == null) {
                return false;
            }
            final FrameworkInit init = readFrameworkInit(bytes, descriptor);
            if (init == null) {
                return false;
            }
            final List<String> calls = init.lost() ? init.allVirtual() : init.onThis();
            for (final String key : calls) {
                final Target target = hierarchyOverride(hierarchy, frameworkMethodKey(key));
                if (target != null) {
                    pending.add(target);
                }
                if (!followFrameworkInstance(owner, key, loader, hierarchy, pending, seenHelpers, false)) {
                    return false;
                }
            }
            if (init.superOwner() == null || "java/lang/Object".equals(init.superOwner())) {
                return true;
            }
            owner = init.superOwner();
            descriptor = init.superDescriptor() == null ? "()V" : init.superDescriptor();
        }
        return true;
    }

    private static boolean frameworkSuperclassCall(final CallSite site) {
        if (site.owner() == null || "java/lang/Object".equals(site.owner()) || site.name() == null
            || site.name().startsWith("<") || jdkOwner(site.owner())) {
            return false;
        }
        if (!excludedName(site.owner().replace('/', '.'))) {
            return false;
        }
        if (site.opcode() == Opcodes.INVOKESPECIAL) {
            return true;
        }
        if (!site.controllerReceiver()) {
            return false;
        }
        return site.opcode() == Opcodes.INVOKEVIRTUAL || site.opcode() == Opcodes.INVOKEINTERFACE;
    }

    private static boolean followFrameworkInstance(
        final String startOwner,
        final String key,
        final ClassLoader loader,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending,
        final Set<String> seen,
        final boolean required
    ) {
        final FrameworkInvocation invocation = frameworkInvocation(key);
        if (invocation == null) {
            return !required;
        }
        String owner = invocation.special() ? invocation.owner() : startOwner;
        if (invocation.special() && (owner == null || owner.isEmpty())) {
            return false;
        }
        while (owner != null && !"java/lang/Object".equals(owner) && frameworkOwner(owner)) {
            final String id = owner + '\0' + invocation.methodKey();
            if (seen.contains(id)) {
                return true;
            }
            final byte[] bytes = frameworkBytes(owner, loader);
            if (bytes == null) {
                return false;
            }
            final FrameworkCalls body = readFrameworkCalls(bytes, invocation.name(), invocation.descriptor());
            if (body == null) {
                return false;
            }
            if (!body.declared()) {
                owner = body.superName();
                continue;
            }
            if (!seen.add(id) || seen.size() > DEPENDENCY_BOUND) {
                return false;
            }
            final List<String> calls = body.lost() ? body.allVirtual() : body.onThis();
            for (final String call : calls) {
                final Target target = hierarchyOverride(hierarchy, frameworkMethodKey(call));
                if (target != null) {
                    pending.add(target);
                }
                if (!followFrameworkInstance(owner, call, loader, hierarchy, pending, seen, false)) {
                    return false;
                }
            }
            return true;
        }
        if (owner != null && jdkOwner(owner)) {
            return !reachesApplicationOverride(owner, invocation.name(), invocation.descriptor(), loader,
                new LinkedHashSet<>());
        }
        return invocation.special() ? false : !required;
    }

    private static String frameworkCall(
        final int opcode, final String owner, final String name, final String descriptor
    ) {
        return opcode + "\0" + (owner == null ? "" : owner) + "\0" + name + "\0" + descriptor;
    }

    private static String frameworkMethodKey(final String key) {
        final FrameworkInvocation invocation = frameworkInvocation(key);
        return invocation == null ? key : invocation.methodKey();
    }

    private static FrameworkInvocation frameworkInvocation(final String key) {
        if (key == null) {
            return null;
        }
        final int first = key.indexOf('\0');
        if (first <= 0 || first >= key.length() - 1) {
            return null;
        }
        final int second = key.indexOf('\0', first + 1);
        if (second < 0) {
            final String name = key.substring(0, first);
            final String descriptor = key.substring(first + 1);
            if (name.isEmpty() || name.startsWith("<") || descriptor.isEmpty()) {
                return null;
            }
            return new FrameworkInvocation(false, null, name, descriptor);
        }
        final int third = key.indexOf('\0', second + 1);
        if (third <= second || third >= key.length() - 1) {
            return null;
        }
        final int opcode;
        try {
            opcode = Integer.parseInt(key.substring(0, first));
        } catch (final NumberFormatException exception) {
            return null;
        }
        final String name = key.substring(second + 1, third);
        final String descriptor = key.substring(third + 1);
        if (name.isEmpty() || name.startsWith("<") || descriptor.isEmpty()) {
            return null;
        }
        return new FrameworkInvocation(opcode == Opcodes.INVOKESPECIAL, key.substring(first + 1, second),
            name, descriptor);
    }

    private static boolean staticArgumentMightBeController(final Type argument, final int kind) {
        if (argument == null) {
            return true;
        }
        final int sort = argument.getSort();
        if (sort != Type.OBJECT && sort != Type.ARRAY && sort != Type.METHOD) {
            return false;
        }
        return kind != REF_NULL && kind != REF_STRING;
    }

    private static boolean instanceArgumentUnprovable(final Type argument, final int kind) {
        if (argument == null) {
            return true;
        }
        final int sort = argument.getSort();
        if (sort != Type.OBJECT && sort != Type.ARRAY && sort != Type.METHOD) {
            return false;
        }
        return kind == REF_THIS || kind == REF_UNKNOWN;
    }

    private static boolean dynamicInvocationUnprovable(
        final String methodDescriptor,
        final Handle bootstrap,
        final Object[] arguments,
        final IntSupplier popKind
    ) {
        boolean unprovable = false;
        final Type[] types = dynamicArgumentTypes(methodDescriptor);
        if (types == null) {
            unprovable = true;
        } else {
            for (int index = types.length - 1; index >= 0; index--) {
                if (dynamicArgumentMightBeController(types[index], popKind.getAsInt())) {
                    unprovable = true;
                }
            }
        }
        if (bootstrapCapturesApplication(bootstrap, arguments)) {
            unprovable = true;
        }
        return unprovable;
    }

    private static Type[] dynamicArgumentTypes(final String methodDescriptor) {
        if (methodDescriptor == null) {
            return null;
        }
        try {
            return Type.getArgumentTypes(methodDescriptor);
        } catch (final RuntimeException exception) {
            return null;
        }
    }

    private static boolean dynamicArgumentMightBeController(final Type argument, final int kind) {
        if (argument == null) {
            return true;
        }
        final int sort = argument.getSort();
        if (sort != Type.OBJECT && sort != Type.ARRAY) {
            return false;
        }
        if (sort == Type.OBJECT && "java/lang/String".equals(argument.getInternalName())) {
            return false;
        }
        return kind != REF_PRIMITIVE && kind != REF_NULL && kind != REF_STRING;
    }

    private static boolean bootstrapCapturesApplication(final Handle bootstrap, final Object[] arguments) {
        if (bootstrap == null || arguments == null || handleCallsApplication(bootstrap)) {
            return true;
        }
        for (final Object argument : arguments) {
            if (constantCallsApplication(argument, 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean handleCallsApplication(final Handle handle) {
        if (handle == null) {
            return true;
        }
        final String owner = handle.getOwner();
        final String name = handle.getName();
        if (owner == null || name == null || owner.isEmpty()) {
            return true;
        }
        if (owner.charAt(0) == '[') {
            return false;
        }
        if (name.startsWith("<") && !"<init>".equals(name) && !"<clinit>".equals(name)) {
            return true;
        }
        return !excludedName(owner.replace('/', '.'));
    }

    private static boolean constantCallsApplication(final Object value, final int depth) {
        if (depth > 4) {
            return true;
        }
        if (value instanceof Handle handle) {
            return handleCallsApplication(handle);
        }
        if (value instanceof ConstantDynamic dynamic) {
            final Handle bootstrap = dynamic.getBootstrapMethod();
            if (bootstrap == null || handleCallsApplication(bootstrap)) {
                return true;
            }
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                if (constantCallsApplication(dynamic.getBootstrapMethodArgument(index), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int returnedKind(final String descriptor) {
        final Type returned = Type.getReturnType(descriptor);
        final int sort = returned.getSort();
        if (sort == Type.VOID) {
            return -1;
        }
        if (sort != Type.OBJECT && sort != Type.ARRAY && sort != Type.METHOD) {
            return REF_PRIMITIVE;
        }
        if (sort == Type.OBJECT && "java/lang/String".equals(returned.getClassName())) {
            return REF_STRING;
        }
        return REF_UNKNOWN;
    }

    private static boolean primitiveDescriptor(final String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) {
            return false;
        }
        final char kind = descriptor.charAt(0);
        return kind != 'L' && kind != '[';
    }

    private static int loadedFieldKind(final String descriptor) {
        if (primitiveDescriptor(descriptor)) {
            return REF_PRIMITIVE;
        }
        if ("Ljava/lang/String;".equals(descriptor)) {
            return REF_STRING;
        }
        if (descriptor != null && !descriptor.isEmpty() && descriptor.charAt(0) == '[') {
            return REF_OTHER;
        }
        return REF_UNKNOWN;
    }

    private static boolean frameworkOwner(final String internalName) {
        return internalName != null && !jdkOwner(internalName) && excludedName(internalName.replace('/', '.'));
    }

    private static boolean seedFrameworkLifecycle(
        final Class<?> type,
        final List<ClassBody> hierarchy,
        final ArrayDeque<Target> pending
    ) {
        if (type == null) {
            return true;
        }
        final ClassLoader loader = type.getClassLoader();
        Class<?> framework = type.getSuperclass();
        while (framework != null && framework != Object.class && !frameworkBoundary(framework, loader)) {
            framework = framework.getSuperclass();
        }
        if (framework == null || framework == Object.class) {
            return true;
        }
        final Map<String, List<String>> calls = new LinkedHashMap<>();
        final Set<String> roots = new LinkedHashSet<>();
        final Set<String> staticUnsafe = new LinkedHashSet<>();
        final Set<String> seenClasses = new LinkedHashSet<>();
        while (framework != null && framework != Object.class) {
            if (!seenClasses.add(framework.getName()) || seenClasses.size() > 8) {
                return false;
            }
            final byte[] bytes = currentBytes(framework);
            if (bytes == null || !readFrameworkLifecycle(bytes, calls, roots, staticUnsafe)) {
                return false;
            }
            framework = framework.getSuperclass();
        }
        final ArrayDeque<String> queue = new ArrayDeque<>(roots);
        final Set<String> seen = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            if (seen.size() >= DEPENDENCY_BOUND) {
                return false;
            }
            final String key = queue.removeFirst();
            if (!seen.add(key)) {
                continue;
            }
            if (staticUnsafe.contains(key)) {
                return false;
            }
            for (final String call : calls.getOrDefault(key, List.of())) {
                final Target target = hierarchyOverride(hierarchy, call);
                if (target != null) {
                    pending.add(target);
                }
                if (calls.containsKey(call)) {
                    queue.add(call);
                }
            }
        }
        return true;
    }

    private static final class FrameworkKindScan {
        private boolean lost;
        private boolean staticUnprovable;
        private final ArrayDeque<Integer> stack = new ArrayDeque<>();
        private final Map<Integer, Integer> locals = new LinkedHashMap<>();

        private FrameworkKindScan() {
            locals.put(0, REF_THIS);
        }

        private boolean staticCallbackUnprovable() {
            return staticUnprovable;
        }

        private void lose() {
            lost = true;
        }

        private void insn(final int opcode) {
            switch (opcode) {
                case Opcodes.NOP, Opcodes.RETURN -> {
                }
                case Opcodes.ACONST_NULL -> pushKind(REF_NULL);
                case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> pushKind(REF_PRIMITIVE);
                case Opcodes.POP, Opcodes.ARETURN, Opcodes.IRETURN, Opcodes.FRETURN -> popKind();
                case Opcodes.DUP -> {
                    final int kind = popKind();
                    pushKind(kind);
                    pushKind(kind);
                }
                default -> lost = true;
            }
        }

        private void intInsn(final int opcode) {
            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                pushKind(REF_PRIMITIVE);
            } else {
                lost = true;
            }
        }

        private void varInsn(final int opcode, final int variable) {
            switch (opcode) {
                case Opcodes.ALOAD -> pushKind(locals.getOrDefault(variable, REF_OTHER));
                case Opcodes.ASTORE -> locals.put(variable, popKind());
                case Opcodes.ILOAD, Opcodes.FLOAD -> pushKind(REF_PRIMITIVE);
                case Opcodes.ISTORE, Opcodes.FSTORE -> popKind();
                default -> lost = true;
            }
        }

        private void typeInsn(final int opcode) {
            switch (opcode) {
                case Opcodes.NEW -> pushKind(REF_OTHER);
                case Opcodes.CHECKCAST -> {
                }
                case Opcodes.ANEWARRAY, Opcodes.INSTANCEOF -> {
                    popKind();
                    pushKind(REF_OTHER);
                }
                default -> lost = true;
            }
        }

        private void field(final int opcode, final String fieldDescriptor) {
            switch (opcode) {
                case Opcodes.GETSTATIC -> pushKind(loadedFieldKind(fieldDescriptor));
                case Opcodes.PUTSTATIC -> popKind();
                case Opcodes.GETFIELD -> {
                    popKind();
                    pushKind(loadedFieldKind(fieldDescriptor));
                }
                case Opcodes.PUTFIELD -> {
                    popKind();
                    popKind();
                }
                default -> lost = true;
            }
        }

        private void ldc(final Object value) {
            if (value instanceof Long || value instanceof Double) {
                lost = true;
                pushKind(REF_PRIMITIVE);
            } else if (value instanceof String) {
                pushKind(REF_STRING);
            } else if (value instanceof Integer || value instanceof Float || value instanceof Byte
                || value instanceof Short || value instanceof Boolean || value instanceof Character) {
                pushKind(REF_PRIMITIVE);
            } else {
                pushKind(REF_OTHER);
            }
        }

        private void invoke(final int opcode, final String methodDescriptor) {
            if (methodDescriptor == null) {
                lost = true;
                staticUnprovable = true;
                return;
            }
            final Type[] arguments = Type.getArgumentTypes(methodDescriptor);
            if (opcode == Opcodes.INVOKESTATIC) {
                for (int index = arguments.length - 1; index >= 0; index--) {
                    if (staticArgumentMightBeController(arguments[index], popKind())) {
                        staticUnprovable = true;
                    }
                }
            } else {
                for (int index = arguments.length - 1; index >= 0; index--) {
                    if (instanceArgumentUnprovable(arguments[index], popKind())) {
                        staticUnprovable = true;
                    }
                }
                if (!lost) {
                    final int receiver = popKind();
                    if (receiver == REF_UNKNOWN) {
                        staticUnprovable = true;
                    }
                }
            }
            final int returned = returnedKind(methodDescriptor);
            if (returned >= 0) {
                pushKind(returned);
            }
        }

        private int popKind() {
            if (lost || stack.isEmpty()) {
                lost = true;
                return REF_UNKNOWN;
            }
            return stack.removeFirst();
        }

        private void pushKind(final int kind) {
            if (!lost) {
                stack.addFirst(kind);
            }
        }
    }

    private static boolean readFrameworkLifecycle(
        final byte[] bytes,
        final Map<String, List<String>> calls,
        final Set<String> roots,
        final Set<String> staticUnsafe
    ) {
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (name == null || descriptor == null || name.startsWith("<")
                        || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
                        return null;
                    }
                    final String key = name + '\0' + descriptor;
                    final boolean setter = "afterPropertiesSet".equals(name)
                        || singletonCallback(access, name, descriptor)
                        || instanceSetter(access, name, descriptor);
                    final boolean[] annotated = {false};
                    final List<String> invoked = new ArrayList<>();
                    final FrameworkKindScan scan = new FrameworkKindScan();
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(final String annotation, final boolean visible) {
                            if (injectionOrLifecycle(annotation)) {
                                annotated[0] = true;
                            }
                            return null;
                        }

                        @Override
                        public void visitInsn(final int opcode) {
                            scan.insn(opcode);
                        }

                        @Override
                        public void visitIntInsn(final int opcode, final int operand) {
                            scan.intInsn(opcode);
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int variable) {
                            scan.varInsn(opcode, variable);
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            scan.typeInsn(opcode);
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode,
                            final String owner,
                            final String field,
                            final String fieldDescriptor
                        ) {
                            scan.field(opcode, fieldDescriptor);
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String method,
                            final String methodDescriptor,
                            final boolean interfaceMethod
                        ) {
                            scan.invoke(opcode, methodDescriptor);
                            if (opcode == Opcodes.INVOKESTATIC || method == null || methodDescriptor == null
                                || method.startsWith("<")) {
                                return;
                            }
                            invoked.add(method + '\0' + methodDescriptor);
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            scan.lose();
                        }

                        @Override
                        public void visitTableSwitchInsn(
                            final int minimum,
                            final int maximum,
                            final Label defaultLabel,
                            final Label... labels
                        ) {
                            scan.lose();
                        }

                        @Override
                        public void visitLookupSwitchInsn(
                            final Label defaultLabel,
                            final int[] keys,
                            final Label[] labels
                        ) {
                            scan.lose();
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            scan.ldc(value);
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String method,
                            final String methodDescriptor,
                            final Handle bootstrap,
                            final Object... arguments
                        ) {
                            if (dynamicInvocationUnprovable(methodDescriptor, bootstrap, arguments, scan::popKind)) {
                                scan.staticUnprovable = true;
                            }
                            scan.lose();
                        }

                        @Override
                        public void visitMultiANewArrayInsn(final String descriptor, final int dimensions) {
                            scan.lose();
                        }

                        @Override
                        public void visitTryCatchBlock(
                            final Label start,
                            final Label end,
                            final Label handler,
                            final String type
                        ) {
                            scan.lose();
                        }

                        @Override
                        public void visitEnd() {
                            if (scan.staticCallbackUnprovable()) {
                                staticUnsafe.add(key);
                            }
                            final List<String> prior = calls.get(key);
                            if (prior == null) {
                                calls.put(key, List.copyOf(invoked));
                            } else if (!invoked.isEmpty()) {
                                final Set<String> union = new LinkedHashSet<>(prior);
                                union.addAll(invoked);
                                calls.put(key, List.copyOf(union));
                            }
                            if (setter || annotated[0]) {
                                roots.add(key);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return true;
        } catch (final RuntimeException exception) {
            return false;
        }
    }

    private static Target hierarchyOverride(final List<ClassBody> hierarchy, final String key) {
        final int split = key.indexOf('\0');
        final String name = split < 0 ? key : key.substring(0, split);
        if (name.isEmpty() || name.startsWith("<")) {
            return null;
        }
        for (final ClassBody body : hierarchy) {
            final Integer access = body.methodAccess().get(key);
            if (access == null || (access & Opcodes.ACC_STATIC) != 0 || (access & Opcodes.ACC_PRIVATE) != 0
                || (access & Opcodes.ACC_ABSTRACT) != 0) {
                continue;
            }
            return new Target(body, key);
        }
        return null;
    }

    private static byte[] frameworkBytes(final String internalName) {
        return frameworkBytes(internalName, null);
    }

    private static byte[] frameworkBytes(final String internalName, final ClassLoader loader) {
        if (internalName == null || internalName.isEmpty() || internalName.charAt(0) == '[') {
            return null;
        }
        if (loader != null) {
            final byte[] loaded = resourceBytes(loader, internalName + ".class");
            if (loaded != null) {
                return loaded;
            }
        }
        final byte[] platform = resourceBytes(ClassLoader.getPlatformClassLoader(), internalName + ".class");
        if (platform != null) {
            return platform;
        }
        return resourceBytes(ClassLoader.getSystemClassLoader(), internalName + ".class");
    }

    private static Set<String> holderTypesOf(final Class<?> type) {
        if (type == null) {
            return Set.of();
        }
        final Class<?> superclass = type.getSuperclass();
        final Class<?>[] interfaces = type.getInterfaces();
        final String[] names = new String[interfaces.length];
        for (int index = 0; index < interfaces.length; index++) {
            names[index] = interfaces[index].getName().replace('.', '/');
        }
        return typesThatCanHoldThis(
            type.getName().replace('.', '/'),
            superclass == null ? null : superclass.getName().replace('.', '/'),
            names,
            type.getClassLoader());
    }

    private static Set<String> typesThatCanHoldThis(
        final String internalName,
        final String superName,
        final String[] interfaces,
        final ClassLoader loader
    ) {
        final Set<String> types = new LinkedHashSet<>();
        final ArrayDeque<String> pending = new ArrayDeque<>();
        if (internalName != null && !internalName.isEmpty()) {
            types.add(internalName);
        }
        if (superName != null && !superName.isEmpty()) {
            pending.add(superName);
        }
        if (interfaces != null) {
            for (final String iface : interfaces) {
                if (iface != null && !iface.isEmpty()) {
                    pending.add(iface);
                }
            }
        }
        while (!pending.isEmpty() && types.size() < DEPENDENCY_BOUND) {
            final String name = pending.removeFirst();
            if (!types.add(name) || "java/lang/Object".equals(name)) {
                continue;
            }
            byte[] bytes = frameworkBytes(name);
            if (bytes == null) {
                bytes = resourceBytes(loader, name + ".class");
            }
            if (bytes == null) {
                types.add("java/lang/Object");
                break;
            }
            addSupers(bytes, pending);
        }
        return Set.copyOf(types);
    }

    private static void addSupers(final byte[] bytes, final ArrayDeque<String> pending) {
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superName,
                    final String[] interfaces
                ) {
                    if (superName != null && !superName.isEmpty()) {
                        pending.add(superName);
                    }
                    if (interfaces != null) {
                        for (final String iface : interfaces) {
                            if (iface != null && !iface.isEmpty()) {
                                pending.add(iface);
                            }
                        }
                    }
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            pending.add("java/lang/Object");
        }
    }

    private record FrameworkInit(
        boolean lost,
        String superOwner,
        String superDescriptor,
        List<String> onThis,
        List<String> allVirtual
    ) {
    }

    private record FrameworkCalls(
        boolean declared,
        boolean lost,
        String superName,
        List<String> onThis,
        List<String> allVirtual
    ) {
    }

    private record FrameworkInvocation(boolean special, String owner, String name, String descriptor) {
        private String methodKey() {
            return name + '\0' + descriptor;
        }
    }

    private static final class InitScan {
        private boolean lost;
        private boolean staticUnprovable;
        private boolean found;
        private String superOwner;
        private String superDescriptor;
        private final List<String> onThis = new ArrayList<>();
        private final List<String> allVirtual = new ArrayList<>();
        private final ArrayDeque<Integer> stack = new ArrayDeque<>();
        private final Map<Integer, Integer> locals = new LinkedHashMap<>();

        private InitScan() {
            locals.put(0, REF_THIS);
        }

        private int popKind() {
            if (lost || stack.isEmpty()) {
                lost = true;
                return 2;
            }
            return stack.removeFirst();
        }

        private void pushKind(final int kind) {
            if (!lost) {
                stack.addFirst(kind);
            }
        }
    }

    private static final class CallScan {
        private boolean lost;
        private boolean staticUnprovable;
        private final List<String> onThis = new ArrayList<>();
        private final List<String> allVirtual = new ArrayList<>();
        private final ArrayDeque<Integer> stack = new ArrayDeque<>();
        private final Map<Integer, Integer> locals = new LinkedHashMap<>();

        private CallScan() {
            locals.put(0, REF_THIS);
        }

        private MethodVisitor visitor() {
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public void visitInsn(final int opcode) {
                    switch (opcode) {
                        case Opcodes.NOP, Opcodes.RETURN -> {
                        }
                        case Opcodes.ACONST_NULL -> pushKind(REF_NULL);
                        case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                            Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                            Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> pushKind(REF_PRIMITIVE);
                        case Opcodes.POP, Opcodes.ARETURN, Opcodes.IRETURN, Opcodes.FRETURN -> popKind();
                        case Opcodes.DUP -> {
                            final int kind = popKind();
                            pushKind(kind);
                            pushKind(kind);
                        }
                        default -> lost = true;
                    }
                }

                @Override
                public void visitIntInsn(final int opcode, final int operand) {
                    if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                        pushKind(REF_PRIMITIVE);
                    } else {
                        lost = true;
                    }
                }

                @Override
                public void visitVarInsn(final int opcode, final int variable) {
                    switch (opcode) {
                        case Opcodes.ALOAD -> pushKind(locals.getOrDefault(variable, 0));
                        case Opcodes.ASTORE -> locals.put(variable, popKind());
                        case Opcodes.ILOAD, Opcodes.FLOAD -> pushKind(REF_PRIMITIVE);
                        case Opcodes.ISTORE, Opcodes.FSTORE -> popKind();
                        default -> lost = true;
                    }
                }

                @Override
                public void visitTypeInsn(final int opcode, final String type) {
                    switch (opcode) {
                        case Opcodes.NEW -> pushKind(0);
                        case Opcodes.CHECKCAST -> {
                        }
                        case Opcodes.ANEWARRAY, Opcodes.INSTANCEOF -> {
                            popKind();
                            pushKind(0);
                        }
                        default -> lost = true;
                    }
                }

                @Override
                public void visitFieldInsn(
                    final int opcode,
                    final String owner,
                    final String field,
                    final String fieldDescriptor
                ) {
                    switch (opcode) {
                        case Opcodes.GETSTATIC -> pushKind(loadedFieldKind(fieldDescriptor));
                        case Opcodes.PUTSTATIC -> popKind();
                        case Opcodes.GETFIELD -> {
                            popKind();
                            pushKind(loadedFieldKind(fieldDescriptor));
                        }
                        case Opcodes.PUTFIELD -> {
                            popKind();
                            popKind();
                        }
                        default -> lost = true;
                    }
                }

                @Override
                public void visitMethodInsn(
                    final int opcode,
                    final String owner,
                    final String method,
                    final String methodDescriptor,
                    final boolean interfaceMethod
                ) {
                    if (methodDescriptor == null || method == null) {
                        lost = true;
                        return;
                    }
                    final Type[] arguments = Type.getArgumentTypes(methodDescriptor);
                    if (opcode == Opcodes.INVOKESTATIC) {
                        boolean unsafe = false;
                        for (int index = arguments.length - 1; index >= 0; index--) {
                            if (staticArgumentMightBeController(arguments[index], popKind())) {
                                unsafe = true;
                            }
                        }
                        if (unsafe) {
                            staticUnprovable = true;
                        }
                    } else {
                        for (int index = arguments.length - 1; index >= 0; index--) {
                            if (instanceArgumentUnprovable(arguments[index], popKind())) {
                                staticUnprovable = true;
                            }
                        }
                        final int receiver = popKind();
                        if ((opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE
                            || opcode == Opcodes.INVOKESPECIAL) && !method.startsWith("<")) {
                            final String key = frameworkCall(opcode, owner, method, methodDescriptor);
                            allVirtual.add(key);
                            if (!lost && (receiver == REF_THIS || receiver == REF_UNKNOWN)) {
                                onThis.add(key);
                            }
                        }
                    }
                    final int returned = returnedKind(methodDescriptor);
                    if (returned >= 0) {
                        pushKind(returned);
                    }
                }

                @Override
                public void visitLdcInsn(final Object value) {
                    if (value instanceof Long || value instanceof Double) {
                        lost = true;
                        pushKind(REF_PRIMITIVE);
                    } else if (value instanceof String) {
                        pushKind(REF_STRING);
                    } else if (value instanceof Integer || value instanceof Float || value instanceof Byte
                        || value instanceof Short || value instanceof Boolean || value instanceof Character) {
                        pushKind(REF_PRIMITIVE);
                    } else {
                        pushKind(REF_OTHER);
                    }
                }

                @Override
                public void visitJumpInsn(final int opcode, final Label label) {
                    lost = true;
                }

                @Override
                public void visitTryCatchBlock(
                    final Label start,
                    final Label end,
                    final Label handler,
                    final String type
                ) {
                    lost = true;
                }

                @Override
                public void visitInvokeDynamicInsn(
                    final String method,
                    final String methodDescriptor,
                    final Handle bootstrap,
                    final Object... arguments
                ) {
                    if (dynamicInvocationUnprovable(methodDescriptor, bootstrap, arguments, CallScan.this::popKind)) {
                        staticUnprovable = true;
                    }
                    lost = true;
                }
            };
        }

        private int popKind() {
            if (lost || stack.isEmpty()) {
                lost = true;
                return REF_UNKNOWN;
            }
            return stack.removeFirst();
        }

        private void pushKind(final int kind) {
            if (!lost) {
                stack.addFirst(kind);
            }
        }
    }

    private static FrameworkInit readFrameworkInit(final byte[] bytes, final String descriptor) {
        final InitScan scan = new InitScan();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (!"<init>".equals(name) || methodDescriptor == null || !methodDescriptor.equals(descriptor)) {
                        return null;
                    }
                    scan.found = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitInsn(final int opcode) {
                            switch (opcode) {
                                case Opcodes.NOP, Opcodes.RETURN -> {
                                }
                                case Opcodes.ACONST_NULL -> scan.pushKind(REF_NULL);
                                case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                                    Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> scan.pushKind(REF_PRIMITIVE);
                                case Opcodes.POP -> scan.popKind();
                                case Opcodes.DUP -> {
                                    final int kind = scan.popKind();
                                    scan.pushKind(kind);
                                    scan.pushKind(kind);
                                }
                                default -> scan.lost = true;
                            }
                        }

                        @Override
                        public void visitIntInsn(final int opcode, final int operand) {
                            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                                scan.pushKind(REF_PRIMITIVE);
                            } else {
                                scan.lost = true;
                            }
                        }

                        @Override
                        public void visitVarInsn(final int opcode, final int variable) {
                            switch (opcode) {
                                case Opcodes.ALOAD -> scan.pushKind(scan.locals.getOrDefault(variable, 0));
                                case Opcodes.ASTORE -> scan.locals.put(variable, scan.popKind());
                                case Opcodes.ILOAD, Opcodes.FLOAD -> scan.pushKind(REF_PRIMITIVE);
                                case Opcodes.ISTORE, Opcodes.FSTORE -> scan.popKind();
                                default -> scan.lost = true;
                            }
                        }

                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            switch (opcode) {
                                case Opcodes.NEW -> scan.pushKind(0);
                                case Opcodes.ANEWARRAY -> {
                                    scan.popKind();
                                    scan.pushKind(0);
                                }
                                case Opcodes.CHECKCAST -> {
                                }
                                case Opcodes.INSTANCEOF -> {
                                    scan.popKind();
                                    scan.pushKind(0);
                                }
                                default -> scan.lost = true;
                            }
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode,
                            final String owner,
                            final String field,
                            final String fieldDescriptor
                        ) {
                            switch (opcode) {
                                case Opcodes.GETSTATIC -> scan.pushKind(loadedFieldKind(fieldDescriptor));
                                case Opcodes.GETFIELD -> {
                                    scan.popKind();
                                    scan.pushKind(loadedFieldKind(fieldDescriptor));
                                }
                                case Opcodes.PUTSTATIC -> scan.popKind();
                                case Opcodes.PUTFIELD -> {
                                    scan.popKind();
                                    scan.popKind();
                                }
                                default -> scan.lost = true;
                            }
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String method,
                            final String methodDescriptor,
                            final boolean interfaceMethod
                        ) {
                            if (methodDescriptor == null || method == null) {
                                scan.lost = true;
                                return;
                            }
                            final Type[] arguments = Type.getArgumentTypes(methodDescriptor);
                            if (opcode == Opcodes.INVOKESTATIC) {
                                boolean unsafe = false;
                                for (int index = arguments.length - 1; index >= 0; index--) {
                                    if (staticArgumentMightBeController(arguments[index], scan.popKind())) {
                                        unsafe = true;
                                    }
                                }
                                if (unsafe) {
                                    scan.staticUnprovable = true;
                                }
                            } else {
                                for (int index = arguments.length - 1; index >= 0; index--) {
                                    if (instanceArgumentUnprovable(arguments[index], scan.popKind())) {
                                        scan.staticUnprovable = true;
                                    }
                                }
                                final int receiver = scan.popKind();
                                if ((opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE
                                    || opcode == Opcodes.INVOKESPECIAL) && !method.startsWith("<")) {
                                    final String key = frameworkCall(opcode, owner, method, methodDescriptor);
                                    scan.allVirtual.add(key);
                                    if (receiver == REF_THIS || receiver == REF_UNKNOWN) {
                                        scan.onThis.add(key);
                                    }
                                } else if (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(method)
                                    && receiver == REF_THIS) {
                                    if (scan.superOwner == null) {
                                        scan.superOwner = owner;
                                        scan.superDescriptor = methodDescriptor;
                                    } else if (!scan.superOwner.equals(owner)
                                        || !methodDescriptor.equals(scan.superDescriptor)) {
                                        scan.lost = true;
                                    }
                                }
                            }
                            final int returned = returnedKind(methodDescriptor);
                            if (returned >= 0) {
                                scan.pushKind(returned);
                            }
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            if (value instanceof Long || value instanceof Double) {
                                scan.lost = true;
                                scan.pushKind(REF_PRIMITIVE);
                            } else if (value instanceof String) {
                                scan.pushKind(REF_STRING);
                            } else if (value instanceof Integer || value instanceof Float || value instanceof Byte
                                || value instanceof Short || value instanceof Boolean || value instanceof Character) {
                                scan.pushKind(REF_PRIMITIVE);
                            } else {
                                scan.pushKind(REF_OTHER);
                            }
                        }

                        @Override
                        public void visitJumpInsn(final int opcode, final Label label) {
                            scan.lost = true;
                        }

                        @Override
                        public void visitTryCatchBlock(
                            final Label start,
                            final Label end,
                            final Label handler,
                            final String type
                        ) {
                            scan.lost = true;
                        }

                        @Override
                        public void visitTableSwitchInsn(
                            final int minimum,
                            final int maximum,
                            final Label defaultLabel,
                            final Label... labels
                        ) {
                            scan.lost = true;
                        }

                        @Override
                        public void visitLookupSwitchInsn(
                            final Label defaultLabel,
                            final int[] keys,
                            final Label[] labels
                        ) {
                            scan.lost = true;
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                            final String method,
                            final String methodDescriptor,
                            final Handle bootstrap,
                            final Object... arguments
                        ) {
                            if (dynamicInvocationUnprovable(methodDescriptor, bootstrap, arguments, scan::popKind)) {
                                scan.staticUnprovable = true;
                            }
                            scan.lost = true;
                        }

                        @Override
                        public void visitMultiANewArrayInsn(final String methodDescriptor, final int dimensions) {
                            scan.lost = true;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            return null;
        }
        if (!scan.found || scan.staticUnprovable) {
            return null;
        }
        return new FrameworkInit(scan.lost, scan.superOwner, scan.superDescriptor,
            List.copyOf(scan.onThis), List.copyOf(scan.allVirtual));
    }

    private static FrameworkCalls readFrameworkCalls(
        final byte[] bytes,
        final String methodName,
        final String descriptor
    ) {
        final String[] superName = {null};
        final boolean[] declared = {false};
        final boolean[] nativeMethod = {false};
        final CallScan scan = new CallScan();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                    final int version,
                    final int access,
                    final String name,
                    final String signature,
                    final String superNameValue,
                    final String[] interfaces
                ) {
                        superName[0] = superNameValue;
                    }
                    @Override
                    public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    if (!methodName.equals(name) || methodDescriptor == null || !methodDescriptor.equals(descriptor)
                        || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
                        return null;
                    }
                    declared[0] = true;
                    if ((access & Opcodes.ACC_NATIVE) != 0) {
                        nativeMethod[0] = true;
                        return null;
                    }
                    return scan.visitor();
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            return null;
        }
        if (nativeMethod[0]) {
            return null;
        }
        if (!declared[0]) {
            return new FrameworkCalls(false, false, superName[0], List.of(), List.of());
        }
        if (scan.staticUnprovable) {
            return null;
        }
        return new FrameworkCalls(true, scan.lost, superName[0], List.copyOf(scan.onThis), List.copyOf(scan.allVirtual));
    }

    private static Target resolveCall(final CallSite site, final List<ClassBody> hierarchy) {
        final String key = site.name() + '\0' + site.descriptor();
        final boolean exact = site.opcode() == Opcodes.INVOKESPECIAL || site.opcode() == Opcodes.INVOKESTATIC;
        if (exact) {
            for (final ClassBody body : hierarchy) {
                if (site.owner().equals(body.internalName()) && body.methodAccess().containsKey(key)) {
                    return new Target(body, key);
                }
            }
            return null;
        }
        final Target referenced = referencedTarget(site.owner(), key, hierarchy);
        if (referenced == null || referenced.body().internalName() == null) {
            return null;
        }
        final Integer referencedAccess = referenced.body().methodAccess().get(key);
        if (referencedAccess == null) {
            return null;
        }
        int referencedIndex = -1;
        for (int index = 0; index < hierarchy.size(); index++) {
            final ClassBody body = hierarchy.get(index);
            if (referenced.body() == body || referenced.body().internalName().equals(body.internalName())) {
                referencedIndex = index;
                break;
            }
        }
        if (referencedIndex < 0) {
            return null;
        }
        Target current = referenced;
        int currentAccess = referencedAccess;
        for (int index = referencedIndex - 1; index >= 0; index--) {
            final ClassBody body = hierarchy.get(index);
            final Integer access = body.methodAccess().get(key);
            if (access == null) {
                continue;
            }
            if (body.internalName() == null || current.body().internalName() == null) {
                return null;
            }
            if (!overrideRelationshipProved(
                body.internalName(), access, current.body().internalName(), currentAccess)) {
                return null;
            }
            if (overridesReferenced(
                body.internalName(), access, current.body().internalName(), currentAccess)) {
                current = new Target(body, key);
                currentAccess = access;
            }
        }
        return current;
    }

    private static boolean overrideRelationshipProved(
        final String candidateName,
        final int candidateAccess,
        final String referencedName,
        final int referencedAccess
    ) {
        if (candidateName == null || referencedName == null) {
            return false;
        }
        if ((candidateAccess & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != 0
            || (referencedAccess & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) != 0) {
            return true;
        }
        if ((referencedAccess & Opcodes.ACC_PUBLIC) != 0) {
            return (candidateAccess & Opcodes.ACC_PUBLIC) != 0;
        }
        if ((referencedAccess & Opcodes.ACC_PROTECTED) != 0) {
            return (candidateAccess & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0;
        }
        return true;
    }

    private static Target referencedTarget(
        final String owner,
        final String key,
        final List<ClassBody> hierarchy
    ) {
        if (owner == null) {
            return null;
        }
        boolean seenOwner = false;
        for (final ClassBody body : hierarchy) {
            if (!seenOwner) {
                if (!owner.equals(body.internalName())) {
                    continue;
                }
                seenOwner = true;
            }
            if (body.methodAccess().containsKey(key)) {
                return new Target(body, key);
            }
        }
        return null;
    }

    private static boolean overridesReferenced(
        final String candidateName,
        final int candidateAccess,
        final String referencedName,
        final int referencedAccess
    ) {
        if ((candidateAccess & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != 0) {
            return false;
        }
        if ((referencedAccess & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) != 0) {
            return false;
        }
        if ((referencedAccess & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0) {
            return true;
        }
        return runtimePackage(candidateName).equals(runtimePackage(referencedName));
    }

    private static String runtimePackage(final String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return "";
        }
        final int slash = internalName.lastIndexOf('/');
        return slash < 0 ? "" : internalName.substring(0, slash);
    }

    private static boolean frameworkBoundary(final Class<?> type, final ClassLoader applicationLoader) {
        return type == null || type == Object.class || type.getClassLoader() != applicationLoader || excluded(type);
    }

    private static byte[] currentBytes(final Class<?> type) {
        final byte[] defined = definedBytes(type);
        return defined != null ? defined : resourceBytes(type);
    }

    private static byte[] definedBytes(final Class<?> type) {
        try {
            return DefinedClassBytes.get(type).orElse(null);
        } catch (final RuntimeException | LinkageError exception) {
            return null;
        }
    }

    private static boolean arrayStore(final int opcode) {
        return opcode == Opcodes.IASTORE || opcode == Opcodes.LASTORE || opcode == Opcodes.FASTORE
            || opcode == Opcodes.DASTORE || opcode == Opcodes.AASTORE || opcode == Opcodes.BASTORE
            || opcode == Opcodes.CASTORE || opcode == Opcodes.SASTORE;
    }

    private record PlainJavaTarget(
        List<BeanDefinitionRegistry> levels, BeanDefinitionRegistry owner, String name
    ) {
    }

    static boolean hasUniquePlainJavaTarget(final ConfigurableListableBeanFactory beans, final Class<?> type) {
        return beans instanceof BeanDefinitionRegistry registry && plainJavaTarget(registry, type) != null;
    }

    private static PlainJavaTarget plainJavaTarget(final BeanDefinitionRegistry registry, final Class<?> type) {
        if (registry == null || type == null || type.isPrimitive() || type.isArray()) {
            return null;
        }
        final List<BeanDefinitionRegistry> levels = new ArrayList<>();
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        BeanDefinitionRegistry owner = null;
        String matchedName = null;
        Object current = registry;
        while (current != null) {
            if (!(current instanceof BeanDefinitionRegistry definitions)
                || !(current instanceof ConfigurableListableBeanFactory beans)
                || !seen.add(current) || levels.size() >= 8 || hasFactoryBeanProductConflict(beans, type)) {
                return null;
            }
            levels.add(definitions);
            // Include lazy definitions without creating them, and live proxies hidden by their exposed type.
            final Set<String> candidates = new LinkedHashSet<>(List.of(beans.getBeanNamesForType(type, true, false)));
            for (final String name : beans.getSingletonNames()) {
                final Object singleton = beans.getSingleton(name);
                if (singleton != null && (type.isInstance(singleton)
                    || type.isAssignableFrom(AopUtils.getTargetClass(singleton)))) {
                    candidates.add(name);
                }
            }
            for (final String name : candidates) {
                final Object singleton = beans.getSingleton(name);
                if (matchedName != null || singleton == null || singleton.getClass() != type
                    || AopUtils.isAopProxy(singleton) || name.startsWith("&")
                    || singleton instanceof FactoryBean<?> || beans.isFactoryBean(name)) {
                    return null;
                }
                owner = definitions;
                matchedName = name;
            }
            current = beans.getParentBeanFactory();
        }
        return matchedName == null ? null : new PlainJavaTarget(levels, owner, matchedName);
    }

    static Set<String> plainJavaConfiguredLifecycleMethods(
        final BeanDefinitionRegistry registry,
        final Class<?> type
    ) {
        final PlainJavaTarget target = plainJavaTarget(registry, type);
        if (target == null) {
            return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
        }
        final List<BeanDefinitionRegistry> levels = target.levels();
        final Set<String> names = new LinkedHashSet<>();
        boolean matchedDefinitionFound = false;
        for (final BeanDefinitionRegistry definitions : levels) {
            final ConfigurableListableBeanFactory beans = (ConfigurableListableBeanFactory) definitions;
            final String[] beanNames;
            try {
                beanNames = definitions.getBeanDefinitionNames();
            } catch (final RuntimeException | LinkageError exception) {
                return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
            }
            if (beanNames == null) {
                return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
            }
            for (final String beanName : beanNames) {
                if (beanName == null) {
                    continue;
                }
                final BeanDefinition definition;
                try {
                    definition = definitions.getBeanDefinition(beanName);
                } catch (final RuntimeException | LinkageError exception) {
                    return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
                }
                if (definition == null) {
                    continue;
                }
                if (definitions == target.owner() && beanName.equals(target.name())) {
                    matchedDefinitionFound = true;
                    if (!collectOwnPlainJavaLifecycle(definitions, definition, type, names)) {
                        return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
                    }
                    continue;
                }
                if (alreadyInstantiatedUnrelatedSingleton(beans, beanName, definition, type)) {
                    continue;
                }
                if (!inheritPlainJavaOtherLifecycle(definitions, beans, definition, type, names)) {
                    return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
                }
            }
        }
        return matchedDefinitionFound ? Set.copyOf(names) : Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
    }

    private static boolean inheritPlainJavaOtherLifecycle(
        final BeanDefinitionRegistry registry,
        final ConfigurableListableBeanFactory beans,
        final BeanDefinition root,
        final Class<?> type,
        final Set<String> names
    ) {
        if (inheritLifecycle(registry, root, type, names)) {
            return true;
        }
        return unrelatedFullHierarchyFactoryProduct(registry, beans, root, type);
    }

    private static boolean unrelatedFullHierarchyFactoryProduct(
        final BeanDefinitionRegistry registry,
        final ConfigurableListableBeanFactory beans,
        final BeanDefinition root,
        final Class<?> type
    ) {
        try {
            if (root.isAbstract()) {
                return true;
            }
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        String className = null;
        String declaredTypeName = null;
        String factoryMethodName = null;
        String factoryBeanName = null;
        Object instanceSupplier = null;
        final Set<String> seenParents = new LinkedHashSet<>();
        boolean parentChainComplete = false;
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (className == null) {
                final boolean[] failed = {false};
                final String localClass = readBeanClassName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localClass)) {
                    className = localClass;
                }
            }
            if (factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localMethod = readFactoryMethodName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localMethod)) {
                    factoryMethodName = localMethod;
                }
            }
            if (factoryBeanName == null) {
                final boolean[] failed = {false};
                final String localFactoryBean = readFactoryBeanName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localFactoryBean)) {
                    factoryBeanName = localFactoryBean;
                }
            }
            if (declaredTypeName == null && factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localType = readExplicitProductType(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (localType != null) {
                    declaredTypeName = localType;
                }
            }
            if (instanceSupplier == null) {
                final boolean[] failed = {false};
                final Object supplier = readInstanceSupplier(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (supplier != null) {
                    instanceSupplier = supplier;
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!presentText(parentName)) {
                parentChainComplete = true;
                break;
            }
            if (!seenParents.add(parentName)) {
                return false;
            }
            current = registeredDefinition(registry, parentName);
            if (current == null) {
                return false;
            }
        }
        if (!parentChainComplete || instanceSupplier != null || !presentText(factoryMethodName)) {
            return false;
        }
        if (UNRESOLVED.equals(declaredTypeName)
            || declaredTypeName != null && (type.getName().equals(declaredTypeName)
                || supertypeName(type, declaredTypeName))) {
            return false;
        }
        final Set<String> owners = new LinkedHashSet<>();
        if (presentText(factoryBeanName)) {
            final String factoryClass = owningClassName(registry, factoryBeanName);
            if (factoryClass != null) {
                owners.add(factoryClass);
            }
            final String runtimeFactoryClass = liveFactoryOwnerClassName(beans, factoryBeanName);
            if (runtimeFactoryClass != null) {
                owners.add(runtimeFactoryClass);
            } else {
                final BeanDefinition factoryDef = registeredDefinition(registry, factoryBeanName);
                if (factoryClass == null || factoryDef == null || !factoryDefinitionHasDirectClass(registry, factoryDef)) {
                    return false;
                }
            }
            if (owners.isEmpty()) {
                return false;
            }
        }
        if (presentText(className)) {
            owners.add(className);
        }
        if (owners.isEmpty()) {
            return false;
        }
        final boolean[] found = {false};
        final boolean[] relatedOrPossible = {false};
        final boolean[] unread = {false};
        for (final String owner : owners) {
            readFullHierarchyFactoryReturns(type, owner, factoryMethodName, found, relatedOrPossible, unread);
            if (relatedOrPossible[0] || unread[0]) {
                return false;
            }
        }
        return found[0];
    }

    private static String liveFactoryOwnerClassName(
        final ConfigurableListableBeanFactory beans,
        final String factoryBeanName
    ) {
        Object current = beans;
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int depth = 0; depth < 8 && current instanceof ConfigurableListableBeanFactory factory
            && seen.add(current); depth++) {
            try {
                if (factory.containsSingleton(factoryBeanName)) {
                    final Object singleton = factory.getSingleton(factoryBeanName);
                    if (singleton != null) {
                        return org.springframework.util.ClassUtils.getUserClass(
                            AopUtils.getTargetClass(singleton)).getName();
                    }
                }
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            current = factory instanceof HierarchicalBeanFactory hierarchy
                ? hierarchy.getParentBeanFactory() : null;
        }
        return null;
    }

    private static boolean factoryDefinitionHasDirectClass(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root
    ) {
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            final boolean[] failed = {false};
            final String factoryMethod = readFactoryMethodName(current, failed);
            if (failed[0] || presentText(factoryMethod)) {
                return false;
            }
            final Object supplier = readInstanceSupplier(current, failed);
            if (failed[0] || supplier != null) {
                return false;
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!presentText(parentName)) {
                return true;
            }
            if (!seenParents.add(parentName)) {
                return false;
            }
            current = registeredDefinition(registry, parentName);
        }
        return false;
    }

    private static void readFullHierarchyFactoryReturns(
        final Class<?> target,
        final String binaryName,
        final String methodName,
        final boolean[] found,
        final boolean[] relatedOrPossible,
        final boolean[] unread
    ) {
        final ClassLoader loader = target.getClassLoader();
        final ArrayDeque<String> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        pending.add(binaryName.replace('.', '/'));
        while (!pending.isEmpty()) {
            final String internal = pending.removeFirst();
            if (internal == null || "java/lang/Object".equals(internal) || !seen.add(internal)) {
                continue;
            }
            if ("org/springframework/beans/factory/FactoryBean".equals(internal)) {
                unread[0] = true;
                return;
            }
            if (seen.size() > 32) {
                unread[0] = true;
                return;
            }
            byte[] bytes = resourceBytes(loader, internal + ".class");
            if (bytes == null) {
                bytes = resourceBytes(ClassLoader.getPlatformClassLoader(), internal + ".class");
            }
            if (bytes == null) {
                unread[0] = true;
                return;
            }
            final String[] superInternal = {null};
            final List<String> interfaceInternals = new ArrayList<>();
            final List<String> returns = new ArrayList<>();
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version,
                        final int access,
                        final String name,
                        final String signature,
                        final String superName,
                        final String[] interfaces
                    ) {
                        superInternal[0] = superName;
                        if (interfaces != null) {
                            Collections.addAll(interfaceInternals, interfaces);
                        }
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access,
                        final String name,
                        final String descriptor,
                        final String signature,
                        final String[] exceptions
                    ) {
                        if (methodName.equals(name)
                            && (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0) {
                            returns.add(objectReturnName(descriptor));
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                unread[0] = true;
                return;
            }
            if (!returns.isEmpty()) {
                found[0] = true;
                for (final String returnName : returns) {
                    if (presentText(returnName)
                        && (target.getName().equals(returnName) || hierarchyMayContain(target, returnName))) {
                        relatedOrPossible[0] = true;
                        return;
                    }
                }
            }
            if (superInternal[0] != null && !"java/lang/Object".equals(superInternal[0])) {
                pending.add(superInternal[0]);
            }
            for (final String iface : interfaceInternals) {
                if (iface != null && !"java/lang/Object".equals(iface)) {
                    pending.add(iface);
                }
            }
        }
    }

    private static boolean hierarchyMayContain(final Class<?> type, final String binaryName) {
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        pending.add(type);
        int visited = 0;
        while (!pending.isEmpty() && visited < 32) {
            final Class<?> current = pending.removeFirst();
            if (current == null || !seen.add(current)) {
                continue;
            }
            visited++;
            if (binaryName.equals(current.getName())) {
                return true;
            }
            final Class<?> superclass = current.getSuperclass();
            if (superclass != null) {
                pending.add(superclass);
            }
            for (final Class<?> candidate : current.getInterfaces()) {
                pending.add(candidate);
            }
        }
        return !pending.isEmpty();
    }

    static boolean hasFactoryBeanProductConflict(
        final ConfigurableListableBeanFactory beans,
        final Class<?> type
    ) {
        if (beans == null || type == null) {
            return true;
        }
        final Map<?, ?> objectCache = factoryBeanObjectCache(beans);
        if (objectCache == null) {
            return true;
        }
        try {
            for (final Object cached : objectCache.values()) {
                if (cached != null && (type.isInstance(cached) || type.isAssignableFrom(AopUtils.getTargetClass(cached)))) {
                    return true;
                }
            }
            final String[] singletonNames = beans.getSingletonNames();
            if (singletonNames == null) {
                return true;
            }
            for (final String name : singletonNames) {
                if (name == null) {
                    continue;
                }
                final Object singleton = beans.getSingleton(name);
                if (isSpringDynamicInvokingBeanInstance(singleton)) {
                    if (!datastoreServiceFactoryBeanProvenUnrelated(
                        singleton, AopUtils.getTargetClass(singleton), type)) {
                        return true;
                    }
                    continue;
                }
                if (!(singleton instanceof FactoryBean<?>)) {
                    continue;
                }
                final Class<?> fbClass = AopUtils.getTargetClass(singleton);
                if (factoryBeanProductMayMatch(fbClass, type)) {
                    if (datastoreServiceFactoryBeanProvenUnrelated(singleton, fbClass, type)) {
                        continue;
                    }
                    final String canonicalName = name.startsWith("&") ? name.substring(1) : name;
                    if (!excludedName(fbClass.getName())) {
                        return true;
                    }
                    final Object cached = objectCache.get(canonicalName);
                    if (cached == null) {
                        return true;
                    }
                    if (type.isInstance(cached) || type.isAssignableFrom(AopUtils.getTargetClass(cached))) {
                        return true;
                    }
                }
            }
            if (beans instanceof BeanDefinitionRegistry definitions
                && hasUninstantiatedFactoryBeanOrPrototypeConflict(definitions, beans, type)) {
                return true;
            }
            return false;
        } catch (final RuntimeException | LinkageError exception) {
            return true;
        }
    }

    private static boolean isPrimitiveOrStringVoidSetter(final String descriptor) {
        final Type returnType = Type.getReturnType(descriptor);
        if (returnType.getSort() != Type.VOID) {
            return false;
        }
        final Type[] args = Type.getArgumentTypes(descriptor);
        if (args.length == 0) {
            return false;
        }
        for (final Type arg : args) {
            final int sort = arg.getSort();
            if (sort == Type.OBJECT && "java/lang/String".equals(arg.getInternalName())) {
                continue;
            }
            if (sort >= Type.BOOLEAN && sort <= Type.DOUBLE) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean hasUninstantiatedFactoryBeanOrPrototypeConflict(
        final BeanDefinitionRegistry definitions,
        final ConfigurableListableBeanFactory beans,
        final Class<?> type
    ) {
        final List<NamedBeanDefinition> allDefinitions = collectDefinitionsWithNested(definitions);
        if (allDefinitions == null) {
            return true;
        }
        for (final NamedBeanDefinition entry : allDefinitions) {
            final String beanName = entry.beanName();
            final BeanDefinition definition = entry.definition();
            try {
                if (beanName != null && beans.containsSingleton(beanName)) {
                    continue;
                }
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            final ResolvedFactoryDef resolved = resolveInheritedFactoryDef(definitions, definition);
            if (resolved == null) {
                return true;
            }
            if (!definition.isAbstract() && (type.getName().equals(resolved.className())
                || type.getName().equals(resolved.declaredTypeName()))) {
                return true;
            }
            if (resolved.instanceSupplier() != null
                && !excludedName(resolved.instanceSupplier().getClass().getName())) {
                return true;
            }
            if (presentText(resolved.className())
                && classHierarchyIsSpringInvokingBean(resolved.className(), type.getClassLoader())) {
                return true;
            }
            if (presentText(resolved.className()) && !excludedName(resolved.className())
                && classHierarchyImplementsFactoryBean(resolved.className(), type.getClassLoader())) {
                if (factoryBeanClassNameProductMayMatch(resolved.className(), type, type.getClassLoader())) {
                    return true;
                }
            }
            if (presentText(resolved.factoryMethodName())) {
                final Set<String> owners = new LinkedHashSet<>();
                if (presentText(resolved.factoryBeanName())) {
                    final String declaredOwner = owningClassName(definitions, resolved.factoryBeanName());
                    if (presentText(declaredOwner)) {
                        owners.add(declaredOwner);
                    }
                    final String runtimeOwner = liveFactoryOwnerClassName(beans, resolved.factoryBeanName());
                    if (presentText(runtimeOwner)) {
                        owners.add(runtimeOwner);
                    }
                }
                if (presentText(resolved.className())) {
                    owners.add(resolved.className());
                }
                if (owners.isEmpty()) {
                    return true;
                }
                for (final String owner : owners) {
                    if (excludedName(owner)) {
                        continue;
                    }
                    final byte[] ownerBytes = classFileBytes(type.getClassLoader(), owner);
                    if (ownerBytes == null) {
                        return true;
                    }
                    if (factoryMethodDeclaredOnlyInExcludedHierarchy(
                        ownerBytes, resolved.factoryMethodName(), type.getClassLoader())) {
                        continue;
                    }
                    if (applicationFactoryReturnsTargetOrFactoryBean(
                        owner, resolved.factoryMethodName(), type, type.getClassLoader())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean factoryBeanClassNameProductMayMatch(
        final String binaryName,
        final Class<?> target,
        final ClassLoader loader
    ) {
        final String returnType = concreteFactoryBeanGetObjectReturnByName(binaryName, loader);
        if (returnType == null || "java.lang.Object".equals(returnType)) {
            return true;
        }
        return target.getName().equals(returnType) || hierarchyMayContain(target, returnType);
    }

    private static String concreteFactoryBeanGetObjectReturnByName(
        final String binaryName,
        final ClassLoader loader
    ) {
        String internal = binaryName.replace('.', '/');
        final Set<String> seen = new LinkedHashSet<>();
        for (int depth = 0; depth < 16 && internal != null && !"java/lang/Object".equals(internal)
            && seen.add(internal); depth++) {
            final byte[] bytes = classBytesOrPlatform(loader, internal);
            if (bytes == null) {
                return null;
            }
            final String[] foundReturn = {null};
            final String[] nextSuper = {null};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version, final int access, final String name,
                        final String signature, final String superName, final String[] interfaces
                    ) {
                        nextSuper[0] = superName;
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions
                    ) {
                        if ("getObject".equals(name)
                            && descriptor != null && descriptor.startsWith("()")
                            && (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_STATIC
                                | Opcodes.ACC_ABSTRACT)) == 0) {
                            final String ret = objectReturnName(descriptor);
                            if (presentText(ret)) {
                                foundReturn[0] = ret;
                            }
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (foundReturn[0] != null) {
                return foundReturn[0];
            }
            internal = nextSuper[0];
        }
        return null;
    }

    private static boolean applicationFactoryReturnsTargetOrFactoryBean(
        final String ownerBinary,
        final String methodName,
        final Class<?> target,
        final ClassLoader loader
    ) {
        final ArrayDeque<String> pending = new ArrayDeque<>();
        final Set<String> seen = new LinkedHashSet<>();
        pending.add(ownerBinary.replace('.', '/'));
        while (!pending.isEmpty()) {
            final String internal = pending.removeFirst();
            if (internal == null || "java/lang/Object".equals(internal) || !seen.add(internal)) {
                continue;
            }
            if (seen.size() > 32) {
                return true;
            }
            final byte[] bytes = classBytesOrPlatform(loader, internal);
            if (bytes == null) {
                return true;
            }
            final String[] superInternal = {null};
            final List<String> ifaces = new ArrayList<>();
            final List<String> returns = new ArrayList<>();
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version, final int access, final String name,
                        final String signature, final String superName, final String[] interfaces
                    ) {
                        superInternal[0] = superName;
                        if (interfaces != null) {
                            Collections.addAll(ifaces, interfaces);
                        }
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions
                    ) {
                        if (methodName.equals(name)
                            && (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0) {
                            returns.add(objectReturnName(descriptor));
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return true;
            }
            for (final String ret : returns) {
                if (!presentText(ret)) {
                    continue;
                }
                if (target.getName().equals(ret) || hierarchyMayContain(target, ret)
                    || classHierarchyImplementsFactoryBean(ret, loader)) {
                    return true;
                }
            }
            if (superInternal[0] != null && !"java/lang/Object".equals(superInternal[0])) {
                pending.add(superInternal[0]);
            }
            for (final String iface : ifaces) {
                if (iface != null && !"java/lang/Object".equals(iface)) {
                    pending.add(iface);
                }
            }
        }
        return false;
    }

    private static boolean datastoreServiceFactoryBeanProvenUnrelated(
        final Object factoryBean,
        final Class<?> factoryBeanClass,
        final Class<?> target
    ) {
        if (factoryBean == null || factoryBeanClass == null || target == null
            || factoryBean.getClass() != factoryBeanClass
            || !"org.grails.datastore.mapping.config.DatastoreServiceMethodInvokingFactoryBean"
                .equals(factoryBeanClass.getName())) {
            return false;
        }
        try {
            if (!(factoryBean instanceof org.springframework.beans.factory.config.MethodInvokingFactoryBean invoker)) {
                return false;
            }
            if (!"getService".equals(invoker.getTargetMethod())) {
                return false;
            }
            final Object targetObj = invoker.getTargetObject();
            if (targetObj != null && !excludedName(
                org.springframework.util.ClassUtils.getUserClass(AopUtils.getTargetClass(targetObj)).getName())) {
                return false;
            }
            final Class<?> targetCls = invoker.getTargetClass();
            if (targetCls != null && !excludedName(targetCls.getName())) {
                return false;
            }
            final java.lang.reflect.Field serviceClassField = factoryBeanClass.getDeclaredField("serviceClass");
            serviceClassField.setAccessible(true);
            final Object declaredService = serviceClassField.get(factoryBean);
            if (!(declaredService instanceof Class<?> serviceClass) || serviceClass == Object.class
                || serviceClass.isAssignableFrom(target) || target.isAssignableFrom(serviceClass)) {
                return false;
            }
            final java.lang.reflect.Field singletonObjectField =
                org.springframework.beans.factory.config.MethodInvokingFactoryBean.class
                    .getDeclaredField("singletonObject");
            singletonObjectField.setAccessible(true);
            final Object cached = singletonObjectField.get(factoryBean);
            return cached == null
                || (cached.getClass() != target && AopUtils.getTargetClass(cached) != target);
        } catch (final ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static Map<?, ?> factoryBeanObjectCache(final ConfigurableListableBeanFactory beans) {
        if (!(beans instanceof FactoryBeanRegistrySupport)) {
            return null;
        }
        try {
            final java.lang.reflect.Field field =
                FactoryBeanRegistrySupport.class.getDeclaredField("factoryBeanObjectCache");
            field.setAccessible(true);
            final Object value = field.get(beans);
            return value instanceof Map<?, ?> map ? map : null;
        } catch (final ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return null;
        }
    }

    private static boolean factoryBeanProductMayMatch(final Class<?> factoryBeanClass, final Class<?> target) {
        if (factoryBeanClass == null || target == null) {
            return true;
        }
        final String returnType = concreteFactoryBeanGetObjectReturn(factoryBeanClass);
        if (returnType == null) {
            return true;
        }
        if (!"java.lang.Object".equals(returnType)) {
            return target.getName().equals(returnType) || hierarchyMayContain(target, returnType);
        }
        if (!excludedName(factoryBeanClass.getName())) {
            return true;
        }
        try {
            final Class<?> genericProduct = ResolvableType.forClass(factoryBeanClass)
                .as(FactoryBean.class).getGeneric(0).resolve();
            if (genericProduct != null && genericProduct != Object.class
                && !genericProduct.isAssignableFrom(target) && !target.isAssignableFrom(genericProduct)) {
                return false;
            }
        } catch (final RuntimeException | LinkageError ignored) {
            return true;
        }
        return true;
    }

    private static String concreteFactoryBeanGetObjectReturn(final Class<?> factoryBeanClass) {
        Class<?> current = factoryBeanClass;
        for (int depth = 0; depth < 16 && current != null && current != Object.class; depth++) {
            final byte[] bytes = currentBytes(current);
            if (bytes == null) {
                return null;
            }
            final String[] foundReturn = {null};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(
                        final int access, final String name, final String descriptor,
                        final String signature, final String[] exceptions
                    ) {
                        if ("getObject".equals(name)
                            && descriptor != null && descriptor.startsWith("()")
                            && (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_STATIC
                                | Opcodes.ACC_ABSTRACT)) == 0) {
                            final String ret = objectReturnName(descriptor);
                            if (presentText(ret)) {
                                foundReturn[0] = ret;
                            }
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (foundReturn[0] != null) {
                return foundReturn[0];
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static boolean alreadyInstantiatedUnrelatedSingleton(
        final ConfigurableListableBeanFactory beans,
        final String beanName,
        final BeanDefinition definition,
        final Class<?> type
    ) {
        try {
            if (definition.isAbstract() || !definition.isSingleton()
                || presentText(definition.getParentName())
                || !beans.containsSingleton(beanName)) {
                return false;
            }
            final Object singleton = beans.getSingleton(beanName);
            return singleton != null
                && singleton.getClass() != type
                && AopUtils.getTargetClass(singleton) != type;
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static boolean collectOwnPlainJavaLifecycle(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root,
        final Class<?> type,
        final Set<String> names
    ) {
        try {
            if (root.isAbstract() || !root.isSingleton()) {
                return false;
            }
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        String className = null;
        String declaredTypeName = null;
        String factoryMethodName = null;
        String factoryBeanName = null;
        String[] initNames = null;
        String[] destroyNames = null;
        Object instanceSupplier = null;
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (className == null) {
                final boolean[] failed = {false};
                final String localClass = readBeanClassName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localClass)) {
                    className = localClass;
                }
            }
            if (factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localMethod = readFactoryMethodName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localMethod)) {
                    factoryMethodName = localMethod;
                }
            }
            if (factoryBeanName == null) {
                final boolean[] failed = {false};
                final String localFactoryBean = readFactoryBeanName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localFactoryBean)) {
                    factoryBeanName = localFactoryBean;
                }
            }
            if (declaredTypeName == null && factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localType = readExplicitProductType(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (localType != null) {
                    declaredTypeName = localType;
                }
            }
            if (initNames == null) {
                final String[] read = lifecycleMethodNames(current, true);
                if (read == UNREADABLE_METHOD_NAMES) {
                    return false;
                }
                if (read != null) {
                    initNames = read;
                }
            }
            if (destroyNames == null) {
                final String[] read = lifecycleMethodNames(current, false);
                if (read == UNREADABLE_METHOD_NAMES) {
                    return false;
                }
                if (read != null) {
                    destroyNames = read;
                }
            }
            if (instanceSupplier == null) {
                final boolean[] failed = {false};
                final Object supplier = readInstanceSupplier(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (supplier != null) {
                    instanceSupplier = supplier;
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!presentText(parentName)) {
                if (presentText(factoryMethodName) || presentText(factoryBeanName) || instanceSupplier != null
                    || UNRESOLVED.equals(declaredTypeName)
                    || declaredTypeName != null && !type.getName().equals(declaredTypeName)
                    || !type.getName().equals(className)) {
                    return false;
                }
                addConfiguredMethods(names, initNames);
                addConfiguredMethods(names, destroyNames);
                return true;
            }
            if (!seenParents.add(parentName)) {
                return false;
            }
            final BeanDefinition parent = registeredDefinition(registry, parentName);
            if (parent == null) {
                return false;
            }
            current = parent;
        }
        return false;
    }

    static Set<String> configuredLifecycleMethods(final BeanDefinitionRegistry registry, final Class<?> type) {
        if (registry == null || type == null || type.isPrimitive() || type.isArray()) {
            return Set.of();
        }
        final Set<String> names = new LinkedHashSet<>();
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final boolean[] unproved = {false};
        Object current = registry;
        int examined = 0;
        while (current instanceof BeanDefinitionRegistry definitions) {
            if (!seen.add(definitions) || examined >= 8) {
                return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
            }
            examined++;
            if (!collectLifecycleMethods(definitions, type, names, unproved)) {
                return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
            }
            if (unproved[0]) {
                return Set.of(UNPROVED_CONFIGURED_LIFECYCLE);
            }
            if (current instanceof HierarchicalBeanFactory hierarchy
                && hierarchy.getParentBeanFactory() instanceof BeanDefinitionRegistry parent) {
                current = parent;
            } else {
                break;
            }
        }
        return Set.copyOf(names);
    }

    private static boolean collectLifecycleMethods(
        final BeanDefinitionRegistry registry,
        final Class<?> type,
        final Set<String> names,
        final boolean[] unproved
    ) {
        final String[] beanNames;
        try {
            beanNames = registry.getBeanDefinitionNames();
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        if (beanNames == null) {
            return true;
        }
        for (final String beanName : beanNames) {
            if (beanName == null) {
                continue;
            }
            final BeanDefinition definition;
            try {
                definition = registry.getBeanDefinition(beanName);
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (definition == null) {
                continue;
            }
            if (!inheritLifecycle(registry, definition, type, names)) {
                unproved[0] = true;
                return true;
            }
        }
        return true;
    }

    private static boolean inheritLifecycle(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root,
        final Class<?> type,
        final Set<String> names
    ) {
        try {
            if (root.isAbstract()) {
                return true;
            }
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        String className = null;
        String declaredTypeName = null;
        String factoryMethodName = null;
        String factoryBeanName = null;
        String[] initNames = null;
        String[] destroyNames = null;
        Object instanceSupplier = null;
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (className == null) {
                final boolean[] failed = {false};
                final String localClass = readBeanClassName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localClass)) {
                    className = localClass;
                }
            }
            if (factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localMethod = readFactoryMethodName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localMethod)) {
                    factoryMethodName = localMethod;
                }
            }
            if (factoryBeanName == null) {
                final boolean[] failed = {false};
                final String localFactoryBean = readFactoryBeanName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localFactoryBean)) {
                    factoryBeanName = localFactoryBean;
                }
            }
            if (declaredTypeName == null && factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localType = readExplicitProductType(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (localType != null) {
                    declaredTypeName = localType;
                }
            }
            if (initNames == null) {
                final String[] read = lifecycleMethodNames(current, true);
                if (read == UNREADABLE_METHOD_NAMES) {
                    return false;
                }
                if (read != null) {
                    initNames = read;
                }
            }
            if (destroyNames == null) {
                final String[] read = lifecycleMethodNames(current, false);
                if (read == UNREADABLE_METHOD_NAMES) {
                    return false;
                }
                if (read != null) {
                    destroyNames = read;
                }
            }
            if (instanceSupplier == null) {
                final boolean[] failed = {false};
                final Object supplier = readInstanceSupplier(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (supplier != null) {
                    instanceSupplier = supplier;
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!presentText(parentName)) {
                return finishInheritedLifecycle(registry, type, names, className, declaredTypeName,
                    factoryMethodName, factoryBeanName, initNames, destroyNames, instanceSupplier);
            }
            if (!seenParents.add(parentName)) {
                return false;
            }
            final BeanDefinition parent = registeredDefinition(registry, parentName);
            if (parent == null) {
                if (instanceSupplier == null && presentText(className) && !type.getName().equals(className)
                    && factoryMethodName == null && declaredTypeName == null) {
                    return true;
                }
                return false;
            }
            current = parent;
        }
        return false;
    }

    private static boolean finishInheritedLifecycle(
        final BeanDefinitionRegistry registry,
        final Class<?> type,
        final Set<String> names,
        final String className,
        final String declaredTypeName,
        final String factoryMethodName,
        final String factoryBeanName,
        final String[] initNames,
        final String[] destroyNames,
        final Object instanceSupplier
    ) {
        if (!lifecycleNamesPresent(initNames) && !lifecycleNamesPresent(destroyNames)) {
            return true;
        }
        final int relation = productRelation(registry, type, className, declaredTypeName, factoryMethodName,
            factoryBeanName, instanceSupplier);
        if (relation == PRODUCT_UNPROVED) {
            return false;
        }
        if (relation == PRODUCT_RELATED) {
            addConfiguredMethods(names, initNames);
            addConfiguredMethods(names, destroyNames);
        }
        return true;
    }

    private static boolean lifecycleNamesPresent(final String[] methods) {
        if (methods == null || methods == UNREADABLE_METHOD_NAMES) {
            return false;
        }
        for (final String method : methods) {
            if (presentText(method)) {
                return true;
            }
        }
        return false;
    }

    private static int productRelation(
        final BeanDefinitionRegistry registry,
        final Class<?> type,
        final String className,
        final String declaredTypeName,
        final String factoryMethodName,
        final String factoryBeanName,
        final Object instanceSupplier
    ) {
        if (instanceSupplier != null) {
            return suppliedProduct(type, className, declaredTypeName, instanceSupplier);
        }
        if (presentText(factoryMethodName)) {
            final int factory = factoryMethodProduct(registry, type, className, factoryMethodName, factoryBeanName);
            if (factory != PRODUCT_UNPROVED) {
                return factory;
            }
            if (type.getName().equals(declaredTypeName)) {
                return PRODUCT_RELATED;
            }
            if (declaredTypeName != null) {
                return supertypeName(type, declaredTypeName) || UNRESOLVED.equals(declaredTypeName)
                    ? PRODUCT_UNPROVED : PRODUCT_UNRELATED;
            }
            return PRODUCT_UNPROVED;
        }
        if (UNRESOLVED.equals(declaredTypeName)) {
            return PRODUCT_UNPROVED;
        }
        if (type.getName().equals(declaredTypeName)) {
            return PRODUCT_RELATED;
        }
        if (declaredTypeName != null) {
            return supertypeName(type, declaredTypeName) ? PRODUCT_UNPROVED : PRODUCT_UNRELATED;
        }
        if (!presentText(className) || type.getName().equals(className)) {
            return presentText(className) ? PRODUCT_RELATED : PRODUCT_UNPROVED;
        }
        return PRODUCT_UNRELATED;
    }

    private static int suppliedProduct(
        final Class<?> type,
        final String className,
        final String declaredTypeName,
        final Object instanceSupplier
    ) {
        if (UNRESOLVED.equals(declaredTypeName) || UNRESOLVED.equals(className)) {
            return PRODUCT_UNPROVED;
        }
        if (type.getName().equals(declaredTypeName)) {
            return PRODUCT_UNPROVED;
        }
        if (declaredTypeName != null && supertypeName(type, declaredTypeName)) {
            return PRODUCT_UNPROVED;
        }
        if (!presentText(className) && declaredTypeName == null) {
            return PRODUCT_UNPROVED;
        }
        if (presentText(className) && (type.getName().equals(className) || supertypeName(type, className))) {
            return PRODUCT_UNPROVED;
        }
        if (!supplierReturnProvedUnrelated(type, instanceSupplier)) {
            return PRODUCT_UNPROVED;
        }
        return PRODUCT_UNRELATED;
    }

    private static boolean supplierReturnProvedUnrelated(final Class<?> controller, final Object supplier) {
        if (controller == null || supplier == null) {
            return false;
        }
        final Class<?> supplierType = supplier.getClass();
        final byte[] bytes = currentBytes(supplierType);
        if (bytes == null) {
            return false;
        }
        final boolean[] sawUnrelated = {false};
        final boolean[] related = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    noteSupplierBinary(controller, objectReturnName(descriptor), sawUnrelated, related);
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitTypeInsn(final int opcode, final String type) {
                            if (opcode == Opcodes.NEW || opcode == Opcodes.CHECKCAST) {
                                noteSupplierBinary(controller, type == null ? "" : type.replace('/', '.'),
                                    sawUnrelated, related);
                            }
                        }

                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String method,
                            final String methodDescriptor,
                            final boolean interfaceMethod
                        ) {
                            if ("<init>".equals(method)) {
                                noteSupplierBinary(controller, owner == null ? "" : owner.replace('/', '.'),
                                    sawUnrelated, related);
                            }
                            noteSupplierBinary(controller, objectReturnName(methodDescriptor), sawUnrelated, related);
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
        return sawUnrelated[0] && !related[0];
    }

    private static void noteSupplierBinary(
        final Class<?> controller,
        final String binaryName,
        final boolean[] sawUnrelated,
        final boolean[] related
    ) {
        if (!presentText(binaryName) || "java.lang.Object".equals(binaryName) || binaryName.charAt(0) == '[') {
            return;
        }
        if (controller.getName().equals(binaryName) || supertypeName(controller, binaryName)
            || !excludedName(binaryName)) {
            related[0] = true;
            return;
        }
        sawUnrelated[0] = true;
    }

    private static int factoryMethodProduct(
        final BeanDefinitionRegistry registry,
        final Class<?> type,
        final String className,
        final String factoryMethodName,
        final String factoryBeanName
    ) {
        final Set<String> owners = new LinkedHashSet<>();
        if (presentText(factoryBeanName)) {
            final String factoryClass = owningClassName(registry, factoryBeanName);
            if (factoryClass != null) {
                owners.add(factoryClass);
            } else if (!presentText(className)) {
                return PRODUCT_UNPROVED;
            }
        }
        if (presentText(className)) {
            owners.add(className);
        }
        if (owners.isEmpty()) {
            return PRODUCT_UNPROVED;
        }
        final boolean[] found = {false};
        final boolean[] controllerReturn = {false};
        final boolean[] unrelatedReturn = {false};
        final boolean[] possibleReturn = {false};
        final boolean[] unreadApplication = {false};
        for (final String owner : owners) {
            readFactoryReturns(type, owner, factoryMethodName, found, controllerReturn, unrelatedReturn,
                possibleReturn, unreadApplication);
        }
        if (controllerReturn[0] && !unrelatedReturn[0] && !possibleReturn[0]) {
            return PRODUCT_RELATED;
        }
        if (found[0] && unrelatedReturn[0] && !controllerReturn[0] && !possibleReturn[0]) {
            return PRODUCT_UNPROVED;
        }
        if (!found[0] && !unreadApplication[0]) {
            return PRODUCT_UNRELATED;
        }
        return PRODUCT_UNPROVED;
    }

    private static void readFactoryReturns(
        final Class<?> controller,
        final String binaryName,
        final String methodName,
        final boolean[] found,
        final boolean[] controllerReturn,
        final boolean[] unrelatedReturn,
        final boolean[] possibleReturn,
        final boolean[] unreadApplication
    ) {
        final ClassLoader loader = controller.getClassLoader();
        String internal = binaryName.replace('.', '/');
        final Set<String> seen = new LinkedHashSet<>();
        for (int depth = 0; depth < 8 && internal != null && !"java/lang/Object".equals(internal)
            && seen.add(internal); depth++) {
            final String ownerBinary = internal.replace('/', '.');
            byte[] bytes = resourceBytes(loader, internal + ".class");
            if (bytes == null) {
                bytes = resourceBytes(ClassLoader.getPlatformClassLoader(), internal + ".class");
            }
            if (bytes == null) {
                if (!excludedName(ownerBinary)) {
                    unreadApplication[0] = true;
                }
                return;
            }
            final String[] superInternal = {null};
            final List<String> returns = new ArrayList<>();
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version,
                        final int access,
                        final String name,
                        final String signature,
                        final String superName,
                        final String[] interfaces
                    ) {
                        superInternal[0] = superName;
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access,
                        final String name,
                        final String descriptor,
                        final String signature,
                        final String[] exceptions
                    ) {
                        if (methodName.equals(name)
                            && (access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0) {
                            returns.add(objectReturnName(descriptor));
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException | LinkageError exception) {
                if (!excludedName(ownerBinary)) {
                    unreadApplication[0] = true;
                }
                return;
            }
            if (!returns.isEmpty()) {
                found[0] = true;
                for (final String returnName : returns) {
                    if (!presentText(returnName)) {
                        unrelatedReturn[0] = true;
                    } else if (controller.getName().equals(returnName)) {
                        controllerReturn[0] = true;
                    } else if (hierarchyContains(controller, returnName)) {
                        possibleReturn[0] = true;
                    } else {
                        unrelatedReturn[0] = true;
                    }
                }
                return;
            }
            internal = superInternal[0];
        }
        if (!excludedName(binaryName)) {
            unreadApplication[0] = true;
        }
    }

    private static String objectReturnName(final String descriptor) {
        final Type returnType = Type.getReturnType(descriptor);
        return returnType.getSort() == Type.OBJECT ? returnType.getClassName() : "";
    }

    private static boolean hierarchyContains(final Class<?> type, final String binaryName) {
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        pending.add(type);
        int visited = 0;
        while (!pending.isEmpty() && visited < 32) {
            final Class<?> current = pending.removeFirst();
            if (current == null || !seen.add(current)) {
                continue;
            }
            visited++;
            if (binaryName.equals(current.getName())) {
                return true;
            }
            final Class<?> superclass = current.getSuperclass();
            if (superclass != null) {
                pending.add(superclass);
            }
            for (final Class<?> candidate : current.getInterfaces()) {
                pending.add(candidate);
            }
        }
        return false;
    }

    private static boolean supertypeName(final Class<?> type, final String binaryName) {
        return presentText(binaryName) && !type.getName().equals(binaryName) && hierarchyContains(type, binaryName);
    }

    private static String owningClassName(final BeanDefinitionRegistry registry, final String beanName) {
        final Set<String> seen = new LinkedHashSet<>();
        BeanDefinition current = registeredDefinition(registry, beanName);
        for (int depth = 0; depth < 8 && current != null; depth++) {
            final boolean[] failed = {false};
            final String localClass = readBeanClassName(current, failed);
            if (failed[0]) {
                return null;
            }
            if (presentText(localClass)) {
                return localClass;
            }
            final String declared = readExplicitProductType(current, failed);
            if (failed[0]) {
                return null;
            }
            if (presentText(declared) && !UNRESOLVED.equals(declared)) {
                return declared;
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (!presentText(parentName) || !seen.add(parentName)) {
                return null;
            }
            current = registeredDefinition(registry, parentName);
        }
        return null;
    }

    private static boolean readDefinedType(
        final BeanDefinitionRegistry registry,
        final BeanDefinition root,
        final ClassLoader loader,
        final String[] classNameOut,
        final String[] declaredOut,
        final Object[] supplierOut
    ) {
        String className = null;
        String declaredTypeName = null;
        String factoryMethodName = null;
        String factoryBeanName = null;
        Object instanceSupplier = null;
        final Set<String> seenParents = new LinkedHashSet<>();
        BeanDefinition current = root;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (className == null) {
                final boolean[] failed = {false};
                final String localClass = readBeanClassName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localClass)) {
                    className = localClass;
                }
            }
            if (factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localMethod = readFactoryMethodName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localMethod)) {
                    factoryMethodName = localMethod;
                }
            }
            if (declaredTypeName == null && factoryMethodName == null) {
                final boolean[] failed = {false};
                final String localType = readExplicitProductType(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (localType != null) {
                    declaredTypeName = localType;
                }
            }
            if (instanceSupplier == null) {
                final boolean[] failed = {false};
                final Object supplier = readInstanceSupplier(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (supplier != null) {
                    instanceSupplier = supplier;
                }
            }
            if (factoryBeanName == null) {
                final boolean[] failed = {false};
                final String localFactoryBean = readFactoryBeanName(current, failed);
                if (failed[0]) {
                    return false;
                }
                if (presentText(localFactoryBean)) {
                    factoryBeanName = localFactoryBean;
                }
            }
            final String parentName;
            try {
                parentName = current.getParentName();
            } catch (final RuntimeException | LinkageError exception) {
                return false;
            }
            if (!presentText(parentName)) {
                break;
            }
            if (!seenParents.add(parentName)) {
                return false;
            }
            final BeanDefinition parent = registeredDefinition(registry, parentName);
            if (parent == null) {
                return false;
            }
            current = parent;
        }
        if (UNRESOLVED.equals(className) || UNRESOLVED.equals(declaredTypeName)) {
            return false;
        }
        if (presentText(factoryMethodName) && !factoryProductIsNotProcessor(
            registry, className, factoryBeanName, factoryMethodName, loader)) {
            return false;
        }
        classNameOut[0] = className;
        declaredOut[0] = declaredTypeName;
        supplierOut[0] = instanceSupplier;
        return true;
    }

    private static String readBeanClassName(final BeanDefinition definition, final boolean[] failed) {
        try {
            return definition.getBeanClassName();
        } catch (final RuntimeException | LinkageError exception) {
            failed[0] = true;
            return null;
        }
    }

    private static Object readInstanceSupplier(final BeanDefinition definition, final boolean[] failed) {
        try {
            if (definition instanceof AbstractBeanDefinition abstractDefinition) {
                return abstractDefinition.getInstanceSupplier();
            }
            return null;
        } catch (final RuntimeException | LinkageError exception) {
            failed[0] = true;
            return null;
        }
    }

    private static String readFactoryMethodName(final BeanDefinition definition, final boolean[] failed) {
        try {
            return definition.getFactoryMethodName();
        } catch (final RuntimeException | LinkageError exception) {
            failed[0] = true;
            return null;
        }
    }

    private static String readFactoryBeanName(final BeanDefinition definition, final boolean[] failed) {
        try {
            return definition.getFactoryBeanName();
        } catch (final RuntimeException | LinkageError exception) {
            failed[0] = true;
            return null;
        }
    }

    private static String readExplicitProductType(final BeanDefinition definition, final boolean[] failed) {
        try {
            if (presentText(definition.getFactoryMethodName())) {
                return null;
            }
            final ResolvableType resolvable = definition.getResolvableType();
            if (resolvable == null || resolvable == ResolvableType.NONE) {
                return null;
            }
            final Class<?> raw = resolvable.getRawClass();
            if (raw == null) {
                return UNRESOLVED;
            }
            final String beanClass = definition.getBeanClassName();
            if (beanClass != null && beanClass.equals(raw.getName())) {
                return null;
            }
            return raw.getName();
        } catch (final RuntimeException | LinkageError exception) {
            final boolean[] classFailed = {false};
            final String beanClass = readBeanClassName(definition, classFailed);
            if (!classFailed[0] && beanClass != null && excludedName(beanClass)) {
                return null;
            }
            failed[0] = true;
            return null;
        }
    }

    private static boolean presentText(final String value) {
        return value != null && !value.isEmpty();
    }

    private static String[] lifecycleMethodNames(final BeanDefinition definition, final boolean init) {
        try {
            if (definition instanceof AbstractBeanDefinition abstractDefinition) {
                return init ? abstractDefinition.getInitMethodNames() : abstractDefinition.getDestroyMethodNames();
            }
            final String name = init ? definition.getInitMethodName() : definition.getDestroyMethodName();
            return name == null ? null : new String[] {name};
        } catch (final RuntimeException | LinkageError exception) {
            return UNREADABLE_METHOD_NAMES;
        }
    }

    private static BeanDefinition registeredDefinition(final BeanDefinitionRegistry start, final String name) {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Object current = start;
        int depth = 0;
        while (current instanceof BeanDefinitionRegistry definitions && seen.add(definitions) && depth < 8) {
            depth++;
            try {
                if (definitions.containsBeanDefinition(name)) {
                    return definitions.getBeanDefinition(name);
                }
            } catch (final RuntimeException | LinkageError exception) {
                return null;
            }
            if (current instanceof HierarchicalBeanFactory hierarchy
                && hierarchy.getParentBeanFactory() instanceof BeanDefinitionRegistry ancestor) {
                current = ancestor;
            } else {
                break;
            }
        }
        return null;
    }

    private static void addConfiguredMethods(final Set<String> names, final String[] methods) {
        if (methods == null || methods == UNREADABLE_METHOD_NAMES) {
            return;
        }
        for (final String method : methods) {
            addConfiguredMethod(names, method);
        }
    }

    private static void addConfiguredMethod(final Set<String> names, final String name) {
        if (name == null || name.isEmpty()) {
            return;
        }
        if (AbstractBeanDefinition.INFER_METHOD.equals(name)) {
            names.add("close");
            names.add("shutdown");
            return;
        }
        names.add(name);
    }

    private static boolean excluded(final Class<?> type) {
        return type == null || excludedName(type.getName());
    }

    private static boolean excludedName(final String binaryName) {
        return binaryName.startsWith("java.") || binaryName.startsWith("javax.") || binaryName.startsWith("jdk.")
            || binaryName.startsWith("sun.") || binaryName.startsWith("groovy.") || binaryName.startsWith("org.codehaus.groovy.")
            || binaryName.startsWith("org.apache.groovy.") || binaryName.startsWith("org.springframework.")
            || binaryName.startsWith("org.grails.") || binaryName.startsWith("grails.")
            || binaryName.startsWith("org.apache.grails.") || binaryName.startsWith("jakarta.");
    }

    private static boolean applicationTarget(final String internalName, final String owner) {
        if (owner == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        if (internalName.equals(owner) || companionOf(internalName, owner)) {
            return false;
        }
        return !excludedName(owner.replace('/', '.'));
    }

    private static boolean groovyOrGrailsRuntime(final String owner) {
        if (owner == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        final String binary = owner.replace('/', '.');
        return binary.startsWith("groovy.") || binary.startsWith("org.codehaus.groovy.")
            || binary.startsWith("org.apache.groovy.") || binary.startsWith("org.grails.")
            || binary.startsWith("grails.") || binary.startsWith("org.apache.grails.");
    }

    private static boolean exemptRuntimeBootstrap(
        final String internalName,
        final Handle bootstrap,
        final Object[] arguments
    ) {
        return bootstrap != null && groovyOrGrailsRuntime(bootstrap.getOwner())
            && !namesApplicationMethod(internalName, bootstrap, arguments);
    }

    private static boolean namesApplicationMethod(
        final String internalName,
        final Handle bootstrap,
        final Object[] arguments
    ) {
        if (applicationMethod(internalName, bootstrap.getOwner(), bootstrap.getName())) {
            return true;
        }
        if (arguments == null) {
            return true;
        }
        for (final Object argument : arguments) {
            if (argument instanceof Handle handle
                && applicationMethod(internalName, handle.getOwner(), handle.getName())) {
                return true;
            }
            if (argument instanceof String text && isMethodName(text)) {
                return true;
            }
        }
        return false;
    }

    private static boolean applicationMethod(final String internalName, final String owner, final String name) {
        return name != null && !name.startsWith("<") && applicationTarget(internalName, owner);
    }

    private static boolean propertyDispatch(final String method) {
        return method != null && (method.contains("Property") || method.contains("Attribute"));
    }

    private static String propertyAccessor(final String prefix, final String property) {
        if (property == null || property.isEmpty()) {
            return prefix;
        }
        return prefix + Character.toUpperCase(property.charAt(0)) + property.substring(1);
    }

    private static void noteGroovyDispatch(
        final Capture capture,
        final String method,
        final String descriptor,
        final Object[] literals
    ) {
        if (descriptor == null || literals == null) {
            capture.unprovable = true;
            return;
        }
        final Type[] arguments = Type.getArgumentTypes(descriptor);
        if (arguments.length != literals.length) {
            capture.unprovable = true;
            return;
        }
        final boolean property = propertyDispatch(method);
        for (int index = 0; index < arguments.length; index++) {
            final Type argument = arguments[index];
            if (argument.getSort() != Type.OBJECT || !"java/lang/String".equals(argument.getInternalName())) {
                continue;
            }
            final Object literal = literals[index];
            if (literal instanceof String text) {
                if (!isMethodName(text)) {
                    continue;
                }
                if (property) {
                    capture.propertyNames.add(text);
                } else {
                    capture.mustResolve.add(text);
                }
                continue;
            }
            if (literal != ReferenceFlow.NULL_LITERAL) {
                capture.unprovable = true;
            }
        }
    }

    private static boolean jdkOrSpringOwner(final String owner) {
        if (owner == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        final String binary = owner.replace('/', '.');
        return binary.startsWith("java.") || binary.startsWith("javax.") || binary.startsWith("jdk.")
            || binary.startsWith("sun.") || binary.startsWith("org.springframework.");
    }

    private static boolean reflectiveInvocation(final String owner, final String method) {
        if (owner == null || method == null) {
            return false;
        }
        if ("java/lang/reflect/Method".equals(owner) && "invoke".equals(method)) {
            return true;
        }
        if ("java/lang/reflect/Constructor".equals(owner) && "newInstance".equals(method)) {
            return true;
        }
        if ("org/springframework/util/ReflectionUtils".equals(owner)
            && ("findMethod".equals(method) || "invokeMethod".equals(method))) {
            return true;
        }
        if (!"java/lang/Class".equals(owner)) {
            return false;
        }
        return "getDeclaredMethod".equals(method) || "getMethod".equals(method)
            || "getDeclaredConstructor".equals(method) || "getConstructor".equals(method);
    }

    private static boolean indirectInvocation(final String owner) {
        return owner != null && owner.startsWith("java/lang/invoke/");
    }

    private static final Map<String, Boolean> JDK_CALLBACK = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Integer> JDK_CLASS_ACCESS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> JDK_SUPER_NAME = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean jdkOwner(final String owner) {
        if (owner == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        final String binary = owner.replace('/', '.');
        return binary.startsWith("java.") || binary.startsWith("javax.")
            || binary.startsWith("jdk.") || binary.startsWith("sun.");
    }

    private static boolean jdkCallCanCallback(
        final int opcode,
        final String owner,
        final String method,
        final String descriptor
    ) {
        if (opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.INVOKEINTERFACE || descriptor == null) {
            return true;
        }
        final String key = opcode + ":" + owner + "." + method + descriptor;
        return JDK_CALLBACK.computeIfAbsent(key, ignored -> {
            try {
                final Class<?> type = Class.forName(owner.replace('/', '.'), false,
                    ClassLoader.getPlatformClassLoader());
                final Type[] arguments = Type.getArgumentTypes(descriptor);
                final Class<?>[] parameters = new Class<?>[arguments.length];
                for (int index = 0; index < arguments.length; index++) {
                    parameters[index] = jdkClass(arguments[index]);
                }
                final int modifiers = type.getMethod(method, parameters).getModifiers();
                return !java.lang.reflect.Modifier.isFinal(modifiers)
                    && !java.lang.reflect.Modifier.isPrivate(modifiers)
                    && !java.lang.reflect.Modifier.isStatic(modifiers);
            } catch (final ReflectiveOperationException | LinkageError exception) {
                return true;
            }
        });
    }

    private record DirectCall(int opcode, String owner, String name, String descriptor) {
    }

    private record MethodBody(int access, boolean dynamic, List<DirectCall> calls) {
    }

    private static Boolean finalInstanceMethod(
        final String owner,
        final String method,
        final String descriptor,
        final ClassLoader loader
    ) {
        final Integer access = methodAccess(owner, method, descriptor, loader);
        if (access == null) {
            return null;
        }
        if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) != 0) {
            return Boolean.FALSE;
        }
        return (access & Opcodes.ACC_FINAL) != 0;
    }

    private static boolean reachesApplicationOverride(
        final String owner,
        final String method,
        final String descriptor,
        final ClassLoader loader,
        final Set<String> seen
    ) {
        if (owner == null || method == null || descriptor == null || owner.isEmpty() || owner.charAt(0) == '[') {
            return true;
        }
        if (seen.size() >= DEPENDENCY_BOUND) {
            return true;
        }
        final String key = owner + '\0' + method + '\0' + descriptor;
        if (seen.contains(key)) {
            return false;
        }
        final MethodBody body = methodBody(owner, method, descriptor, loader);
        if (body == null || !seen.add(key)) {
            return body == null;
        }
        if (body.dynamic() || (body.access() & Opcodes.ACC_ABSTRACT) != 0) {
            return true;
        }
        if ((body.access() & Opcodes.ACC_NATIVE) != 0) {
            return false;
        }
        for (final DirectCall call : body.calls()) {
            if (directCallReachesApplicationOverride(call, loader, seen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean directCallReachesApplicationOverride(
        final DirectCall call,
        final ClassLoader loader,
        final Set<String> seen
    ) {
        if (call == null || call.owner() == null || call.name() == null || call.descriptor() == null
            || call.opcode() == Opcodes.INVOKEINTERFACE || "<clinit>".equals(call.name())) {
            return true;
        }
        final Integer access = methodAccess(call.owner(), call.name(), call.descriptor(), loader);
        if (access == null || (access & Opcodes.ACC_ABSTRACT) != 0) {
            return true;
        }
        final boolean direct = call.opcode() == Opcodes.INVOKESTATIC
            || call.opcode() == Opcodes.INVOKESPECIAL
            || "<init>".equals(call.name())
            || (access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL | Opcodes.ACC_STATIC)) != 0;
        if (!direct) {
            return true;
        }
        return reachesApplicationOverride(call.owner(), call.name(), call.descriptor(), loader, seen);
    }

    private static Integer methodAccess(
        final String owner,
        final String method,
        final String descriptor,
        final ClassLoader loader
    ) {
        final MethodBody body = methodBody(owner, method, descriptor, loader);
        return body == null ? null : body.access();
    }

    private static MethodBody methodBody(
        final String owner,
        final String method,
        final String descriptor,
        final ClassLoader loader
    ) {
        String current = owner;
        for (int depth = 0; depth < 32 && current != null && !current.isEmpty() && current.charAt(0) != '[';
            depth++) {
            final byte[] bytes = frameworkBytes(current, loader);
            if (bytes == null) {
                return null;
            }
            final MethodBody[] found = {null};
            final String[] superName = {null};
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(
                        final int version,
                        final int flags,
                        final String name,
                        final String signature,
                        final String superNameValue,
                        final String[] interfaces
                    ) {
                        superName[0] = superNameValue;
                    }

                    @Override
                    public MethodVisitor visitMethod(
                        final int access,
                        final String name,
                        final String methodDescriptor,
                        final String signature,
                        final String[] exceptions
                    ) {
                        if (found[0] != null || !method.equals(name) || !descriptor.equals(methodDescriptor)) {
                            return null;
                        }
                        if ((access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) != 0) {
                            found[0] = new MethodBody(access, false, List.of());
                            return null;
                        }
                        final List<DirectCall> calls = new ArrayList<>();
                        final boolean[] dynamic = {false};
                        found[0] = new MethodBody(access, false, calls);
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(
                                final int opcode,
                                final String callOwner,
                                final String callName,
                                final String callDescriptor,
                                final boolean interfaceMethod
                            ) {
                                calls.add(new DirectCall(opcode, callOwner, callName, callDescriptor));
                            }

                            @Override
                            public void visitInvokeDynamicInsn(
                                final String bootstrapName,
                                final String bootstrapDescriptor,
                                final Handle bootstrap,
                                final Object... arguments
                            ) {
                                dynamic[0] = true;
                            }

                            @Override
                            public void visitEnd() {
                                if (dynamic[0]) {
                                    found[0] = new MethodBody(access, true, calls);
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (final RuntimeException exception) {
                return null;
            }
            if (found[0] != null) {
                return found[0];
            }
            if (superName[0] == null || superName[0].equals(current)) {
                return null;
            }
            current = superName[0];
        }
        return null;
    }

    private static boolean jdkOrFrameworkOwner(final String owner) {
        return owner != null && !owner.isEmpty() && owner.charAt(0) != '['
            && excludedName(owner.replace('/', '.'));
    }

    private static Class<?> jdkClass(final Type type) throws ClassNotFoundException {
        return switch (type.getSort()) {
            case Type.BOOLEAN -> boolean.class;
            case Type.BYTE -> byte.class;
            case Type.CHAR -> char.class;
            case Type.SHORT -> short.class;
            case Type.INT -> int.class;
            case Type.LONG -> long.class;
            case Type.FLOAT -> float.class;
            case Type.DOUBLE -> double.class;
            case Type.ARRAY -> Class.forName(type.getDescriptor().replace('/', '.'), false,
                ClassLoader.getPlatformClassLoader());
            default -> Class.forName(type.getClassName(), false, ClassLoader.getPlatformClassLoader());
        };
    }

    private static boolean instanceSetter(final int access, final String name, final String descriptor) {
        return setterName(name) && descriptor != null && (access & Opcodes.ACC_STATIC) == 0
            && Type.getArgumentTypes(descriptor).length == 1;
    }

    private static boolean singletonCallback(final int access, final String name, final String descriptor) {
        return "afterSingletonsInstantiated".equals(name) && "()V".equals(descriptor)
            && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) == 0;
    }

    private static boolean setterName(final String name) {
        return name != null && name.length() > 3 && name.startsWith("set")
            && Character.isUpperCase(name.charAt(3));
    }

    private static boolean synthetic(final Map<String, Integer> methodAccess, final String name) {
        boolean found = false;
        for (final Map.Entry<String, Integer> entry : methodAccess.entrySet()) {
            final int split = entry.getKey().indexOf('\0');
            final String methodName = split < 0 ? entry.getKey() : entry.getKey().substring(0, split);
            if (!name.equals(methodName)) {
                continue;
            }
            found = true;
            if ((entry.getValue() & Opcodes.ACC_SYNTHETIC) == 0) {
                return false;
            }
        }
        return found;
    }

    private static boolean injectionOrLifecycle(final String descriptor) {
        if (descriptor == null || descriptor.length() < 3 || descriptor.charAt(0) != 'L' || !descriptor.endsWith(";")) {
            return false;
        }
        final String internal = descriptor.substring(1, descriptor.length() - 1);
        if (internal.startsWith("jakarta/inject/") || internal.startsWith("javax/inject/")
            || internal.startsWith("org/springframework/beans/factory/annotation/")
            || internal.startsWith("org/springframework/beans/annotation/")) {
            return true;
        }
        return OtherBeanMethodScanner.LIFECYCLE_ANNOTATIONS.contains(internal.replace('/', '.'))
            || "jakarta/annotation/PreDestroy".equals(internal)
            || "javax/annotation/PreDestroy".equals(internal);
    }

    private static boolean initializationRootAnnotation(final ClassLoader loader, final String descriptor) {
        if (springWebMapping(descriptor)) {
            return false;
        }
        if (descriptor == null || injectionOrLifecycle(descriptor)) {
            return true;
        }
        final Boolean meta = metaInjection(loader, descriptor, new LinkedHashSet<>());
        return meta == null || meta.booleanValue();
    }

    private static boolean springWebMapping(final String descriptor) {
        if (descriptor == null || descriptor.length() < 3 || descriptor.charAt(0) != 'L' || !descriptor.endsWith(";")) {
            return false;
        }
        final String internal = descriptor.substring(1, descriptor.length() - 1);
        return "org/springframework/web/bind/annotation/RequestMapping".equals(internal)
            || "org/springframework/web/bind/annotation/GetMapping".equals(internal)
            || "org/springframework/web/bind/annotation/PostMapping".equals(internal)
            || "org/springframework/web/bind/annotation/PutMapping".equals(internal)
            || "org/springframework/web/bind/annotation/DeleteMapping".equals(internal)
            || "org/springframework/web/bind/annotation/PatchMapping".equals(internal);
    }

    private static Boolean metaInjection(
        final ClassLoader loader, final String descriptor, final Set<String> seen
    ) {
        if (springWebMapping(descriptor) || injectionOrLifecycle(descriptor)) {
            return injectionOrLifecycle(descriptor);
        }
        if (descriptor == null || descriptor.length() < 3 || descriptor.charAt(0) != 'L' || !descriptor.endsWith(";")) {
            return Boolean.FALSE;
        }
        if (!seen.add(descriptor)) {
            return Boolean.FALSE;
        }
        if (seen.size() > 8) {
            return null;
        }
        final byte[] bytes = resourceBytes(loader, descriptor.substring(1, descriptor.length() - 1) + ".class");
        if (bytes == null) {
            return null;
        }
        final boolean[] injection = {false};
        final List<String> nested = new ArrayList<>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(final String meta, final boolean visible) {
                    if (injectionOrLifecycle(meta)) {
                        injection[0] = true;
                    } else if (meta != null && !springWebMapping(meta)) {
                        nested.add(meta);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            return null;
        }
        if (injection[0]) {
            return Boolean.TRUE;
        }
        boolean unreadable = false;
        for (final String meta : nested) {
            final Boolean resolved = metaInjection(loader, meta, seen);
            if (resolved == null) {
                unreadable = true;
            } else if (resolved.booleanValue()) {
                return Boolean.TRUE;
            }
        }
        return unreadable ? null : Boolean.FALSE;
    }

    private static void noteDynamicTarget(
        final String internalName, final Capture capture, final ConstantDynamic dynamic, final int depth
    ) {
        if (dynamic == null || dynamic.getBootstrapMethod() == null || depth > 4) {
            capture.unprovable = true;
            return;
        }
        final Handle bootstrap = dynamic.getBootstrapMethod();
        if (reflectiveInvocation(bootstrap.getOwner(), bootstrap.getName())
            || (bootstrap.getName() != null && !bootstrap.getName().startsWith("<")
                && applicationTarget(internalName, bootstrap.getOwner()))) {
            capture.unprovable = true;
        }
        for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
            final Object argument = dynamic.getBootstrapMethodArgument(index);
            if (argument instanceof Handle handle && (reflectiveInvocation(handle.getOwner(), handle.getName())
                || (handle.getName() != null && !handle.getName().startsWith("<")
                    && applicationTarget(internalName, handle.getOwner())))) {
                capture.unprovable = true;
            } else if (argument instanceof ConstantDynamic nested) {
                noteDynamicTarget(internalName, capture, nested, depth + 1);
            }
        }
    }

    private static boolean companionOf(final String internalName, final String owner) {
        return owner != null && !internalName.isEmpty() && owner.startsWith(internalName + "$");
    }

    private static ClassBody read(final byte[] bytes, final ClassLoader loader) {
        return read(bytes, loader, null);
    }

    private static ClassBody read(final byte[] bytes, final ClassLoader loader, final Set<String> holderTypes) {
        if (bytes == null) {
            return null;
        }
        try {
            ClassBody body = parse(bytes, Map.of(), Set.of(), loader, holderTypes);
            Map<String, Long> applied = Map.of();
            Set<String> appliedReturns = Set.of();
            for (int attempt = 0; attempt < DEPENDENCY_BOUND && body != null; attempt++) {
                if (body.initializerUnprovable()) {
                    return body;
                }
                final Map<String, Long> aliases = reachableSameClassAliases(body);
                final Set<String> returns = reachableControllerReturns(body);
                if (returns == null) {
                    return body.withUnprovableInitializer();
                }
                if ((aliases.isEmpty() || aliases.equals(applied)) && returns.equals(appliedReturns)) {
                    return body;
                }
                final Map<String, Long> merged = new LinkedHashMap<>(applied);
                for (final Map.Entry<String, Long> entry : aliases.entrySet()) {
                    merged.merge(entry.getKey(), entry.getValue(), (left, right) -> left | right);
                }
                final Set<String> mergedReturns = new LinkedHashSet<>(appliedReturns);
                mergedReturns.addAll(returns);
                if (merged.equals(applied) && mergedReturns.equals(appliedReturns)) {
                    return body;
                }
                applied = Map.copyOf(merged);
                appliedReturns = Set.copyOf(mergedReturns);
                final ClassBody next = parse(bytes, applied, appliedReturns, loader, holderTypes);
                if (next == null) {
                    return body.withUnprovableInitializer();
                }
                body = next;
            }
            return body == null ? null : body.withUnprovableInitializer();
        } catch (final RuntimeException exception) {
            return null;
        }
    }

    private static ClassBody parse(
        final byte[] bytes,
        final Map<String, Long> aliases,
        final Set<String> controllerReturns,
        final ClassLoader loader,
        final Set<String> holderTypes
    ) {
        final Reader reader = new Reader(aliases, controllerReturns, loader, holderTypes);
        new ClassReader(bytes).accept(reader, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return reader.toBody();
    }

    private static Map<String, Long> reachableSameClassAliases(final ClassBody body) {
        if (body == null || body.initializerUnprovable() || body.internalName() == null || body.internalName().isEmpty()) {
            return Map.of();
        }
        final Set<String> names = initReachableNames(body.initReachable());
        names.add("<init>");
        names.add("<clinit>");
        for (final String key : body.lifecycleKeys()) {
            final int split = key.indexOf('\0');
            names.add(split < 0 ? key : key.substring(0, split));
        }
        final Map<String, Long> masks = new LinkedHashMap<>();
        for (final Map.Entry<String, List<CallSite>> entry : body.callSites().entrySet()) {
            final int split = entry.getKey().indexOf('\0');
            final String methodName = split < 0 ? entry.getKey() : entry.getKey().substring(0, split);
            if (!names.contains(methodName)) {
                continue;
            }
            for (final CallSite site : entry.getValue()) {
                if (site.controllerArguments() == 0L || site.name() == null || site.descriptor() == null
                    || site.name().startsWith("<") || !body.internalName().equals(site.owner())) {
                    continue;
                }
                masks.merge(site.name() + '\0' + site.descriptor(), site.controllerArguments(),
                    (left, right) -> left | right);
            }
        }
        return masks;
    }

    private static Set<String> reachableControllerReturns(final ClassBody body) {
        if (body == null || body.internalName() == null || body.internalName().isEmpty()) {
            return Set.of();
        }
        final Set<String> names = initReachableNames(body.initReachable());
        names.add("<init>");
        names.add("<clinit>");
        for (final String key : body.lifecycleKeys()) {
            final int split = key.indexOf('\0');
            names.add(split < 0 ? key : key.substring(0, split));
        }
        for (final String key : body.unprovableReferenceReturns()) {
            final int split = key.indexOf('\0');
            final String name = split < 0 ? key : key.substring(0, split);
            if (names.contains(name)) {
                return null;
            }
        }
        final Set<String> returns = new LinkedHashSet<>();
        for (final String key : body.controllerReturns()) {
            final int split = key.indexOf('\0');
            final String name = split < 0 ? key : key.substring(0, split);
            if (names.contains(name) && !name.startsWith("<")) {
                returns.add(key);
            }
        }
        return returns;
    }

    private static boolean isMethodName(final String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int index = 0; index < text.length(); index++) {
            final char character = text.charAt(index);
            if (character != '_' && character != '$' && !Character.isLetterOrDigit(character)
                || index == 0 && Character.isDigit(character)) {
                return false;
            }
        }
        return true;
    }

    private static final int ANNOTATION_TYPE_DEPTH = 8;
    private static final int ANNOTATION_TYPE_LIMIT = 32;

    private static boolean annotationTypeUnprovable(
        final ClassLoader loader,
        final String descriptor,
        final Set<String> seen,
        final int depth
    ) {
        if (depth > ANNOTATION_TYPE_DEPTH || seen.size() >= ANNOTATION_TYPE_LIMIT) {
            return true;
        }
        if (descriptor == null || descriptor.length() < 3 || descriptor.charAt(0) != 'L'
            || !descriptor.endsWith(";")) {
            return true;
        }
        if (!seen.add(descriptor)) {
            return false;
        }
        final byte[] bytes = resourceBytes(loader, descriptor.substring(1, descriptor.length() - 1) + ".class");
        if (bytes == null) {
            return true;
        }
        final boolean[] spel = {false};
        final List<String> nested = new ArrayList<>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(final String meta, final boolean visible) {
                    if (meta != null) {
                        nested.add(meta);
                    }
                    return annotationValues(nested, spel);
                }

                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String methodDescriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotationDefault() {
                            return annotationValues(nested, spel);
                        }

                        @Override
                        public AnnotationVisitor visitAnnotation(final String meta, final boolean visible) {
                            if (meta != null) {
                                nested.add(meta);
                            }
                            return annotationValues(nested, spel);
                        }

                        @Override
                        public AnnotationVisitor visitParameterAnnotation(
                            final int parameter,
                            final String meta,
                            final boolean visible
                        ) {
                            if (meta != null) {
                                nested.add(meta);
                            }
                            return annotationValues(nested, spel);
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (final RuntimeException exception) {
            return true;
        }
        if (spel[0]) {
            return true;
        }
        for (final String meta : nested) {
            if (annotationTypeUnprovable(loader, meta, seen, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static AnnotationVisitor annotationValues(final List<String> nested, final boolean[] spel) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(final String name, final Object value) {
                noteAnnotationConstant(value, spel);
            }

            @Override
            public void visitEnum(final String name, final String descriptor, final String value) {
                return;
            }

            @Override
            public AnnotationVisitor visitAnnotation(final String name, final String descriptor) {
                if (descriptor != null) {
                    nested.add(descriptor);
                }
                return this;
            }

            @Override
            public AnnotationVisitor visitArray(final String name) {
                return this;
            }
        };
    }

    private static boolean springExpression(final String text) {
        int marker = text.indexOf('#');
        while (marker >= 0) {
            if (marker + 1 < text.length() && text.charAt(marker + 1) == '{') {
                return true;
            }
            marker = text.indexOf('#', marker + 1);
        }
        return false;
    }

    private static void noteAnnotationConstant(final Object value, final boolean[] spel) {
        if (value instanceof String text) {
            if (springExpression(text)) {
                spel[0] = true;
            }
            return;
        }
        if (value instanceof Object[] array) {
            for (final Object element : array) {
                noteAnnotationConstant(element, spel);
            }
        }
    }

    private static Set<String> initReachableNames(final List<String> identities) {
        final Set<String> names = new LinkedHashSet<>();
        if (identities == null) {
            return names;
        }
        for (final String identity : identities) {
            names.add(initMethodName(identity));
        }
        return names;
    }

    private static String initMethodName(final String identity) {
        if (identity == null || identity.isEmpty()) {
            return "";
        }
        final int first = identity.indexOf('\0');
        if (first < 0) {
            return identity;
        }
        final int second = identity.indexOf('\0', first + 1);
        if (second < 0) {
            return identity.substring(0, first);
        }
        return identity.substring(first + 1, second);
    }

    private static List<String> initIdentities(
        final String owner,
        final List<String> names,
        final Map<String, Integer> methodAccess
    ) {
        if (names.isEmpty()) {
            return List.of();
        }
        final String internalName = owner == null ? "" : owner;
        final List<String> identities = new ArrayList<>();
        for (final String name : names) {
            boolean found = false;
            for (final String accessKey : methodAccess.keySet()) {
                final int split = accessKey.indexOf('\0');
                final String methodName = split < 0 ? accessKey : accessKey.substring(0, split);
                if (!name.equals(methodName)) {
                    continue;
                }
                final String descriptor = split < 0 ? "" : accessKey.substring(split + 1);
                identities.add(internalName + '\0' + methodName + '\0' + descriptor);
                found = true;
            }
            if (!found) {
                identities.add(internalName + '\0' + name + '\0');
            }
        }
        return identities;
    }

    private static final class Reader extends ClassVisitor {
        private String internalName = "";
        private String superName = "";
        private String[] interfaceNames = new String[0];
        private Set<String> holderTypes;
        private boolean declaresInstanceField;
        private final Map<String, List<Capture>> methods = new LinkedHashMap<>();
        private final Map<String, String> staticNoArg = new LinkedHashMap<>();
        private final Map<String, Boolean> synthetic = new LinkedHashMap<>();
        private final Map<String, List<CallSite>> callSites = new LinkedHashMap<>();
        private final Map<String, Integer> methodAccess = new LinkedHashMap<>();
        private final List<String> lifecycleKeys = new ArrayList<>();
        private final StringBuilder initializerBody = new StringBuilder();
        private final Set<String> lifecycleMethods = new LinkedHashSet<>();
        private final Map<String, Long> parameterAliases;
        private final Set<String> knownControllerReturns;
        private final ClassLoader annotationLoader;
        private final Set<String> suppliedHolderTypes;
        private final Set<String> observedControllerReturns = new LinkedHashSet<>();
        private final Set<String> observedUnprovableReturns = new LinkedHashSet<>();
        private final Map<String, Boolean> annotationTypes = new LinkedHashMap<>();
        private boolean fieldCallbackUnprovable;
        private boolean initializerPresent;

        private Reader(
            final Map<String, Long> parameterAliases,
            final Set<String> knownControllerReturns,
            final ClassLoader annotationLoader,
            final Set<String> suppliedHolderTypes
        ) {
            super(Opcodes.ASM9);
            this.parameterAliases = parameterAliases;
            this.knownControllerReturns = knownControllerReturns == null ? Set.of() : knownControllerReturns;
            this.annotationLoader = annotationLoader;
            this.suppliedHolderTypes = suppliedHolderTypes;
        }

        @Override
        public void visit(
            final int version,
            final int access,
            final String name,
            final String signature,
            final String superName,
            final String[] interfaces
        ) {
            internalName = name == null ? "" : name;
            this.superName = superName == null ? "" : superName;
            this.interfaceNames = interfaces == null ? new String[0] : interfaces.clone();
        }

        @Override
        public org.objectweb.asm.FieldVisitor visitField(
            final int access,
            final String name,
            final String descriptor,
            final String signature,
            final Object value
        ) {
            if ((access & Opcodes.ACC_STATIC) != 0) {
                return null;
            }
            declaresInstanceField = true;
            return new org.objectweb.asm.FieldVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(final String annotation, final boolean visible) {
                    return new FieldAnnotations(annotation);
                }
            };
        }

        private void noteAnnotationValue(final Object value) {
            if (value == null || value instanceof Number || value instanceof Boolean || value instanceof Character
                || value instanceof Type) {
                return;
            }
            if (value instanceof String text) {
                if (text.contains("#{")) {
                    fieldCallbackUnprovable = true;
                }
                return;
            }
            if (value instanceof Object[] array) {
                for (final Object element : array) {
                    noteAnnotationValue(element);
                }
                return;
            }
            fieldCallbackUnprovable = true;
        }

        private void noteAnnotationType(final String descriptor) {
            if (fieldCallbackUnprovable || descriptor == null) {
                return;
            }
            final Boolean known = annotationTypes.get(descriptor);
            final boolean unprovable = known != null
                ? known.booleanValue()
                : annotationTypeUnprovable(annotationLoader, descriptor, new LinkedHashSet<>(), 0);
            if (known == null) {
                annotationTypes.put(descriptor, unprovable);
            }
            if (unprovable) {
                fieldCallbackUnprovable = true;
            }
        }

        private final class FieldAnnotations extends AnnotationVisitor {
            private FieldAnnotations(final String descriptor) {
                super(Opcodes.ASM9);
                noteAnnotationType(descriptor);
            }

            @Override
            public void visit(final String name, final Object value) {
                noteAnnotationValue(value);
            }

            @Override
            public void visitEnum(final String name, final String descriptor, final String value) {
                return;
            }

            @Override
            public AnnotationVisitor visitAnnotation(final String name, final String descriptor) {
                noteAnnotationType(descriptor);
                return this;
            }

            @Override
            public AnnotationVisitor visitArray(final String name) {
                return this;
            }
        }

        private Set<String> holderTypes() {
            if (holderTypes == null) {
                holderTypes = suppliedHolderTypes != null
                    ? suppliedHolderTypes
                    : typesThatCanHoldThis(internalName, superName, interfaceNames, annotationLoader);
            }
            return holderTypes;
        }

        @Override
        public MethodVisitor visitMethod(
            final int access,
            final String name,
            final String descriptor,
            final String signature,
            final String[] exceptions
        ) {
            final Capture capture = new Capture();
            capture.descriptor = descriptor == null ? "" : descriptor;
            final boolean staticNoArgMethod = (access & Opcodes.ACC_STATIC) != 0
                && descriptor != null && descriptor.startsWith("()");
            final boolean initializer = "<init>".equals(name) || "<clinit>".equals(name);
            final boolean[] postConstruct = {false};
            final ReferenceFlow flow = new ReferenceFlow(
                (access & Opcodes.ACC_STATIC) == 0, knownControllerReturns, internalName, holderTypes(),
                annotationLoader);
            flow.seedArrayParameters((access & Opcodes.ACC_STATIC) == 0, descriptor);
            final long alias = parameterAliases.getOrDefault(
                name + '\0' + (descriptor == null ? "" : descriptor), 0L);
            for (int slot = 0; slot < 63; slot++) {
                if ((alias & (1L << slot)) != 0L) {
                    flow.markController(slot);
                }
            }
            flow.captureParameters();
            if (initializer) {
                initializerPresent = true;
            }
            return new MethodVisitor(Opcodes.ASM9) {
                private final List<Runnable> replay = new ArrayList<>();
                private final Map<Label, Integer> replayAt = new IdentityHashMap<>();
                private final Map<Label, Integer> labelOpAt = new IdentityHashMap<>();
                private final List<Label> labelOrder = new ArrayList<>();
                private boolean replaying;

                private void trace(final Runnable action) {
                    if (!replaying) {
                        replay.add(action);
                    }
                    action.run();
                }

                private void reanalyze() {
                    int guard = 0;
                    replaying = true;
                    try {
                        while (flow.hasDirty()) {
                            if (++guard > 256 || flow.lost()) {
                                flow.forceLost();
                                break;
                            }
                            final Label label = flow.pollDirty();
                            final Integer start = replayAt.get(label);
                            if (start == null) {
                                flow.forceLost();
                                break;
                            }
                            int end = replay.size();
                            for (final Label candidate : labelOrder) {
                                final Integer op = labelOpAt.get(candidate);
                                if (op != null && op > start && op < end) {
                                    end = op;
                                }
                            }
                            flow.restoreEntry(label);
                            for (int index = start; index < end; index++) {
                                replay.get(index).run();
                            }
                            if (!flow.unreachable()) {
                                Label next = null;
                                for (final Label candidate : labelOrder) {
                                    final Integer op = labelOpAt.get(candidate);
                                    if (op != null && op == end) {
                                        next = candidate;
                                        break;
                                    }
                                }
                                if (next != null) {
                                    flow.record(next);
                                }
                            }
                        }
                    } finally {
                        replaying = false;
                    }
                    flow.finish();
                }

                @Override
                public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
                    if (initializationRootAnnotation(annotationLoader, descriptor)) {
                        postConstruct[0] = true;
                    }
                    return new FieldAnnotations(descriptor);
                }

                @Override
                public AnnotationVisitor visitParameterAnnotation(
                    final int parameter,
                    final String descriptor,
                    final boolean visible
                ) {
                    return new FieldAnnotations(descriptor);
                }

                @Override
                public void visitInsn(final int opcode) {
                    trace(() -> flow.insn(opcode));
                    capture.body.append(opcode).append(';');
                }

                @Override
                public void visitIntInsn(final int opcode, final int operand) {
                    trace(() -> flow.intInsn(opcode, operand));
                    capture.body.append(opcode).append(':').append(operand).append(';');
                }

                @Override
                public void visitVarInsn(final int opcode, final int variable) {
                    trace(() -> flow.varInsn(opcode, variable));
                    capture.body.append(opcode).append(':').append(variable).append(';');
                }

                @Override
                public void visitTypeInsn(final int opcode, final String type) {
                    trace(() -> flow.typeInsn(opcode, type));
                    capture.body.append(opcode).append(':').append(type).append(';');
                    if (companionOf(internalName, type)) {
                        capture.companions.add(type);
                    }
                }

                @Override
                public void visitFieldInsn(
                    final int opcode,
                    final String owner,
                    final String field,
                    final String fieldDescriptor
                ) {
                    trace(() -> flow.field(opcode, fieldDescriptor));
                    capture.body.append(opcode).append(':').append(owner).append('.').append(field)
                        .append(fieldDescriptor).append(';');
                    if (companionOf(internalName, owner)) {
                        capture.companions.add(owner);
                    }
                }

                @Override
                public void visitMethodInsn(
                    final int opcode,
                    final String owner,
                    final String method,
                    final String methodDescriptor,
                    final boolean interfaceMethod
                ) {
                    capture.body.append(opcode).append(':').append(owner).append('.').append(method)
                        .append(methodDescriptor).append(':').append(interfaceMethod).append(';');
                    trace(() -> {
                        if (flow.receivesController(opcode, owner, method, methodDescriptor)
                            || indirectInvocation(owner) || reflectiveInvocation(owner, method)
                            || flow.controllerAliasUnprovable()) {
                            capture.unprovable = true;
                        }
                        if (flow.unknownReferenceConsumed() && owner != null && !groovyOrGrailsRuntime(owner)) {
                            capture.unprovable = true;
                        }
                        if (flow.argumentReceivedController() && owner != null && !internalName.equals(owner)
                            && !companionOf(internalName, owner) && !groovyOrGrailsRuntime(owner)) {
                            capture.unprovable = true;
                        }
                        if (!replaying && groovyOrGrailsRuntime(owner) && flow.definiteControllerReceived()) {
                            noteGroovyDispatch(capture, method, methodDescriptor, flow.argumentLiterals());
                        }
                    });
                    capture.sites.add(new CallSite(
                        owner, method, methodDescriptor, opcode, flow.controllerArgumentMask(),
                        flow.controllerReceiver()));
                    if (internalName.equals(owner) && method != null && !method.startsWith("<")) {
                        capture.mustResolve.add(method);
                    }
                    if (companionOf(internalName, owner)) {
                        capture.companions.add(owner);
                    }
                    if (method != null && !method.startsWith("<") && applicationTarget(internalName, owner)) {
                        capture.unprovable = true;
                    }
                    if ("<init>".equals(method) && owner != null && !internalName.equals(owner)
                        && !superName.equals(owner) && !companionOf(internalName, owner)
                        && applicationTarget(internalName, owner)) {
                        capture.unprovable = true;
                    }
                }

                @Override
                public void visitInvokeDynamicInsn(
                    final String method,
                    final String methodDescriptor,
                    final Handle bootstrap,
                    final Object... arguments
                ) {
                    capture.body.append("indy:").append(method).append(methodDescriptor).append('@');
                    if (bootstrap == null || arguments == null) {
                        capture.unprovable = true;
                        capture.body.append("?");
                        return;
                    }
                    trace(() -> {
                        flow.definiteControllerPassed(
                            Opcodes.INVOKESTATIC, bootstrap.getOwner(), bootstrap.getName(), methodDescriptor);
                        if (!exemptRuntimeBootstrap(internalName, bootstrap, arguments)
                            && (flow.argumentReceivedController() || flow.lost()
                                || flow.controllerAliasUnprovable() || flow.unknownReferenceConsumed())) {
                            capture.unprovable = true;
                        }
                    });
                    capture.body.append(bootstrap.getTag()).append(':').append(bootstrap.getOwner()).append('.')
                        .append(bootstrap.getName()).append(bootstrap.getDesc()).append(':')
                        .append(bootstrap.isInterface()).append('[');
                    if (isMethodName(method)) {
                        capture.followIfPresent.add(method);
                    }
                    if (companionOf(internalName, bootstrap.getOwner())) {
                        capture.companions.add(bootstrap.getOwner());
                    }
                    if (reflectiveInvocation(bootstrap.getOwner(), bootstrap.getName())
                        || (bootstrap.getName() != null && !bootstrap.getName().startsWith("<")
                            && applicationTarget(internalName, bootstrap.getOwner()))) {
                        capture.unprovable = true;
                    }
                    if (internalName.equals(bootstrap.getOwner()) && isMethodName(bootstrap.getName())
                        && !bootstrap.getName().startsWith("<")) {
                        capture.mustResolve.add(bootstrap.getName());
                    }
                    for (final Object argument : arguments) {
                        capture.body.append(capture.render(argument)).append(',');
                        if (argument instanceof String text && isMethodName(text)) {
                            capture.mustResolve.add(text);
                        } else if (argument instanceof Handle handle) {
                            if (companionOf(internalName, handle.getOwner())) {
                                capture.companions.add(handle.getOwner());
                            }
                            if (reflectiveInvocation(handle.getOwner(), handle.getName())
                                || (handle.getName() != null && !handle.getName().startsWith("<")
                                    && applicationTarget(internalName, handle.getOwner()))) {
                                capture.unprovable = true;
                            }
                            if (internalName.equals(handle.getOwner()) && handle.getName() != null
                                && !handle.getName().startsWith("<")) {
                                capture.mustResolve.add(handle.getName());
                            }
                        } else if (argument instanceof ConstantDynamic dynamic) {
                            noteDynamicTarget(internalName, capture, dynamic, 0);
                        }
                    }
                    capture.body.append("];");
                }

                @Override
                public void visitJumpInsn(final int opcode, final Label label) {
                    trace(() -> flow.jump(opcode, label));
                    capture.body.append(opcode).append(":L").append(capture.label(label)).append(';');
                }

                @Override
                public void visitLabel(final Label label) {
                    capture.body.append("label:L").append(capture.label(label)).append(';');
                    final int labelOp = replay.size();
                    trace(() -> flow.label(label));
                    labelOpAt.put(label, labelOp);
                    replayAt.put(label, replay.size());
                    labelOrder.add(label);
                }

                @Override
                public void visitLdcInsn(final Object value) {
                    trace(() -> flow.ldc(value));
                    capture.body.append("ldc:").append(capture.render(value)).append(';');
                    if (value instanceof Handle handle && (reflectiveInvocation(handle.getOwner(), handle.getName())
                        || (handle.getName() != null && !handle.getName().startsWith("<")
                            && applicationTarget(internalName, handle.getOwner())))) {
                        capture.unprovable = true;
                    } else if (value instanceof ConstantDynamic dynamic) {
                        noteDynamicTarget(internalName, capture, dynamic, 0);
                    }
                }

                @Override
                public void visitIincInsn(final int variable, final int increment) {
                    capture.body.append("iinc:").append(variable).append(':').append(increment).append(';');
                }

                @Override
                public void visitTableSwitchInsn(
                    final int minimum,
                    final int maximum,
                    final Label defaultLabel,
                    final Label... labels
                ) {
                    if (defaultLabel == null || labels == null) {
                        capture.unprovable = true;
                        capture.body.append("switch?;");
                        return;
                    }
                    trace(() -> flow.switchInsn(defaultLabel, labels));
                    capture.body.append("tableswitch:").append(minimum).append(':').append(maximum)
                        .append(":L").append(capture.label(defaultLabel));
                    for (final Label label : labels) {
                        capture.body.append(":L").append(label == null ? "?" : capture.label(label));
                        if (label == null) {
                            capture.unprovable = true;
                        }
                    }
                    capture.body.append(';');
                }

                @Override
                public void visitLookupSwitchInsn(final Label defaultLabel, final int[] keys, final Label[] labels) {
                    if (defaultLabel == null || keys == null || labels == null || keys.length != labels.length) {
                        capture.unprovable = true;
                        capture.body.append("switch?;");
                        return;
                    }
                    trace(() -> flow.switchInsn(defaultLabel, labels));
                    capture.body.append("lookup:L").append(capture.label(defaultLabel));
                    for (int index = 0; index < keys.length; index++) {
                        final Label label = labels[index];
                        capture.body.append(':').append(keys[index]).append(":L");
                        if (label == null) {
                            capture.unprovable = true;
                            capture.body.append('?');
                        } else {
                            capture.body.append(capture.label(label));
                        }
                    }
                    capture.body.append(';');
                }

                @Override
                public void visitMultiANewArrayInsn(final String descriptor, final int dimensions) {
                    trace(() -> flow.multiNew(dimensions, descriptor));
                    capture.body.append("multianew:").append(descriptor).append(':').append(dimensions).append(';');
                }

                @Override
                public void visitTryCatchBlock(final Label start, final Label end, final Label handler, final String type) {
                    flow.tryCatch(start, end, handler, type);
                    if (start == null || end == null || handler == null) {
                        capture.unprovable = true;
                        capture.body.append("try?;");
                        return;
                    }
                    capture.body.append("try:L").append(capture.label(start)).append(":L").append(capture.label(end))
                        .append(":L").append(capture.label(handler)).append(':').append(type).append(';');
                }

                @Override
                public void visitAttribute(final org.objectweb.asm.Attribute attribute) {
                    capture.unprovable = true;
                    capture.body.append("attr;");
                }

                @Override
                public void visitEnd() {
                    reanalyze();
                    if (flow.lost() || flow.controllerEscaped()) {
                        capture.unprovable = true;
                    }
                    methods.computeIfAbsent(name, ignored -> new ArrayList<>()).add(capture);
                    if (staticNoArgMethod && (!staticNoArg.containsKey(name)
                        || (Boolean.TRUE.equals(synthetic.get(name)) && (access & Opcodes.ACC_SYNTHETIC) == 0))) {
                        staticNoArg.put(name, capture.body.toString());
                        synthetic.put(name, (access & Opcodes.ACC_SYNTHETIC) != 0 || (access & Opcodes.ACC_BRIDGE) != 0);
                    }
                    if (initializer) {
                        initializerBody.append(name).append('{').append(capture.body).append('}');
                    }
                    final String key = name + '\0' + (descriptor == null ? "" : descriptor);
                    if (flow.referenceReturnUnprovable()) {
                        observedUnprovableReturns.add(key);
                    } else if (flow.returnsController()) {
                        observedControllerReturns.add(key);
                    }
                    methodAccess.merge(key, access, (left, right) -> {
                        final boolean leftSynthetic = (left & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0;
                        final boolean rightSynthetic = (right & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0;
                        return leftSynthetic && !rightSynthetic ? right : left;
                    });
                    callSites.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(capture.sites);
                    if (postConstruct[0] || "afterPropertiesSet".equals(name)
                        || singletonCallback(access, name, descriptor)
                        || instanceSetter(access, name, descriptor)) {
                        lifecycleMethods.add(name);
                        lifecycleKeys.add(key);
                    }
                }
            };
        }

        private ClassBody toBody() {
            final Map<String, String> bodies = new LinkedHashMap<>();
            final Map<String, List<String>> callees = new LinkedHashMap<>();
            final Map<String, List<String>> companions = new LinkedHashMap<>();
            final Set<String> unprovable = new LinkedHashSet<>();
            final Set<String> names = methods.keySet();
            for (final Map.Entry<String, List<Capture>> entry : methods.entrySet()) {
                final StringBuilder body = new StringBuilder();
                final Set<String> resolved = new LinkedHashSet<>();
                final Set<String> referencedCompanions = new LinkedHashSet<>();
                boolean unresolved = false;
                final List<String> identities = new ArrayList<>();
                for (final Capture capture : entry.getValue()) {
                    final String identity = internalName + '\0' + entry.getKey() + '\0' + capture.descriptor;
                    identities.add(identity);
                    final String captureBody = capture.body.toString();
                    final String previousIdentity = bodies.putIfAbsent(identity, captureBody);
                    if (previousIdentity != null) {
                        bodies.put(identity, previousIdentity + '|' + captureBody);
                    }
                    if (body.length() > 0) {
                        body.append('|');
                    }
                    body.append(capture.body);
                    unresolved |= capture.unprovable;
                    referencedCompanions.addAll(capture.companions);
                    for (final String callee : capture.mustResolve) {
                        if (names.contains(callee)) {
                            resolved.add(callee);
                        } else {
                            unresolved = true;
                        }
                    }
                    for (final String callee : capture.followIfPresent) {
                        if (names.contains(callee)) {
                            resolved.add(callee);
                        }
                    }
                    for (final String property : capture.propertyNames) {
                        final String getter = propertyAccessor("get", property);
                        final String predicate = propertyAccessor("is", property);
                        boolean found = false;
                        if (names.contains(getter)) {
                            resolved.add(getter);
                            found = true;
                        }
                        if (names.contains(predicate)) {
                            resolved.add(predicate);
                            found = true;
                        }
                        if (names.contains(property)) {
                            resolved.add(property);
                            found = true;
                        }
                        if (!found) {
                            unresolved = true;
                        }
                    }
                }
                bodies.put(entry.getKey(), body.toString());
                callees.put(entry.getKey(), List.copyOf(resolved));
                companions.put(entry.getKey(), List.copyOf(referencedCompanions));
                if (unresolved) {
                    unprovable.add(entry.getKey());
                    unprovable.addAll(identities);
                }
            }
            final List<String> roots = new ArrayList<>();
            boolean initializerUnprovable = unprovable.contains("<init>") || unprovable.contains("<clinit>");
            for (final String initializer : List.of("<init>", "<clinit>")) {
                roots.addAll(callees.getOrDefault(initializer, List.of()));
            }
            for (final String lifecycle : lifecycleMethods) {
                if (unprovable.contains(lifecycle)) {
                    initializerUnprovable = true;
                }
                roots.add(lifecycle);
            }
            if (fieldCallbackUnprovable) {
                initializerUnprovable = true;
            }
            final boolean[] expansionUnprovable = {initializerUnprovable};
            final List<String> reachable = expand(roots, callees, expansionUnprovable);
            if (!expansionUnprovable[0]) {
                for (final String name : reachable) {
                    if (unprovable.contains(name)) {
                        expansionUnprovable[0] = true;
                        break;
                    }
                }
            }
            final Map<String, List<CallSite>> copiedSites = new LinkedHashMap<>();
            callSites.forEach((key, sites) -> copiedSites.put(key, List.copyOf(sites)));
            return new ClassBody(Map.copyOf(bodies), Map.copyOf(staticNoArg), Map.copyOf(callees),
                Map.copyOf(companions), Set.copyOf(unprovable),
                expansionUnprovable[0] ? List.of() : initIdentities(internalName, reachable, methodAccess),
                List.copyOf(roots), initializerBody.toString(),
                initializerPresent, expansionUnprovable[0], false, internalName, Map.copyOf(copiedSites),
                Map.copyOf(methodAccess), List.copyOf(lifecycleKeys), Set.copyOf(observedControllerReturns),
                Set.copyOf(observedUnprovableReturns), declaresInstanceField);
        }
    }

    private static final class Capture {
        private final StringBuilder body = new StringBuilder();
        private final List<String> mustResolve = new ArrayList<>();
        private final List<String> followIfPresent = new ArrayList<>();
        private final List<String> propertyNames = new ArrayList<>();
        private final List<String> companions = new ArrayList<>();
        private final List<CallSite> sites = new ArrayList<>();
        private final Map<Label, Integer> labels = new IdentityHashMap<>();
        private String descriptor = "";
        private int nextLabel;
        private boolean unprovable;

        private int label(final Label label) {
            final Integer existing = labels.get(label);
            if (existing != null) {
                return existing;
            }
            final int assigned = nextLabel++;
            labels.put(label, assigned);
            return assigned;
        }

        private String render(final Object value) {
            return render(value, 0);
        }

        private String render(final Object value, final int depth) {
            if (value == null) {
                return "null";
            }
            if (value instanceof String text) {
                return "s:" + text.length() + ":" + text;
            }
            if (value instanceof Integer || value instanceof Byte || value instanceof Short) {
                return "i:" + ((Number) value).intValue();
            }
            if (value instanceof Long number) {
                return "j:" + number.longValue();
            }
            if (value instanceof Float number) {
                return "f:" + number.floatValue();
            }
            if (value instanceof Double number) {
                return "d:" + number.doubleValue();
            }
            if (value instanceof Character character) {
                return "c:" + (int) character.charValue();
            }
            if (value instanceof Boolean flag) {
                return "z:" + flag.booleanValue();
            }
            if (value instanceof Type type) {
                return "t:" + type.getSort() + ":" + type.getDescriptor();
            }
            if (value instanceof Handle handle) {
                return "h:" + handle.getTag() + ":" + handle.getOwner() + "." + handle.getName() + handle.getDesc()
                    + ":" + handle.isInterface();
            }
            if (value instanceof ConstantDynamic dynamic) {
                if (depth > 4) {
                    unprovable = true;
                    return "?";
                }
                final StringBuilder rendered = new StringBuilder("cd:").append(dynamic.getName())
                    .append(dynamic.getDescriptor()).append('@').append(render(dynamic.getBootstrapMethod(), depth + 1))
                    .append('[');
                for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                    rendered.append(render(dynamic.getBootstrapMethodArgument(index), depth + 1)).append(',');
                }
                return rendered.append(']').toString();
            }
            unprovable = true;
            return "?";
        }
    }

    private record InitView(
        ClassBody leaf,
        List<ClassBody> supers,
        Set<String> reachable,
        boolean unprovable,
        boolean initializerPresent,
        Set<String> companions,
        Set<String> externalLifecycle
    ) {
        private String body(final String name) {
            if (leaf != null && leaf.bodies.containsKey(name)) {
                return leaf.body(name);
            }
            for (final ClassBody parent : supers) {
                if (parent.bodies.containsKey(name)) {
                    return parent.body(name);
                }
            }
            return null;
        }

        private boolean unprovable(final String name) {
            if (leaf != null && leaf.bodies.containsKey(name)) {
                return leaf.unprovable(name);
            }
            for (final ClassBody parent : supers) {
                if (parent.bodies.containsKey(name)) {
                    return parent.unprovable(name);
                }
            }
            return true;
        }

        private boolean synthetic(final String name) {
            if (leaf != null && leaf.bodies.containsKey(name)) {
                return leaf.synthetic(name);
            }
            for (final ClassBody parent : supers) {
                if (parent.bodies.containsKey(name)) {
                    return parent.synthetic(name);
                }
            }
            return false;
        }
    }

    private record ClassBody(
        Map<String, String> bodies,
        Map<String, String> staticNoArg,
        Map<String, List<String>> callees,
        Map<String, List<String>> companions,
        Set<String> unprovableMethods,
        List<String> initReachable,
        List<String> initRoots,
        String initializerBody,
        boolean initializerPresent,
        boolean initializerUnprovable,
        boolean unreadable,
        String internalName,
        Map<String, List<CallSite>> callSites,
        Map<String, Integer> methodAccess,
        List<String> lifecycleKeys,
        Set<String> controllerReturns,
        Set<String> unprovableReferenceReturns,
        boolean declaresInstanceField
    ) {
        private String getter(final String name) {
            if (unreadable) {
                return "unreadable";
            }
            return staticNoArg.get(name);
        }

        private String body(final String name) {
            return bodies.getOrDefault(name, "");
        }

        private List<String> callees(final String name) {
            return callees.getOrDefault(name, List.of());
        }

        private List<String> companions(final String name) {
            return companions.getOrDefault(name, List.of());
        }

        private boolean unprovable(final String name) {
            return unreadable || unprovableMethods.contains(name);
        }

        private boolean synthetic(final String name) {
            return ControllerRefreshEvidence.synthetic(methodAccess, name);
        }

        private ClassBody asUnreadable() {
            return new ClassBody(bodies, staticNoArg, callees, companions, unprovableMethods, initReachable,
                initRoots, initializerBody, initializerPresent, true, true, internalName, callSites, methodAccess,
                lifecycleKeys, controllerReturns, unprovableReferenceReturns, declaresInstanceField);
        }

        private ClassBody withUnprovableInitializer() {
            if (initializerUnprovable) {
                return this;
            }
            return new ClassBody(bodies, staticNoArg, callees, companions, unprovableMethods, List.of(),
                initRoots, initializerBody, initializerPresent, true, unreadable, internalName, callSites,
                methodAccess, lifecycleKeys, controllerReturns, unprovableReferenceReturns, declaresInstanceField);
        }

        private ClassBody withInheritedGetters(final ClassBody parent) {
            if (parent.unreadable) {
                return asUnreadable();
            }
            final Map<String, String> getters = new LinkedHashMap<>(parent.staticNoArg);
            getters.putAll(staticNoArg);
            return new ClassBody(bodies, Map.copyOf(getters), callees, companions, unprovableMethods, initReachable,
                initRoots, initializerBody, initializerPresent, initializerUnprovable, false, internalName, callSites,
                methodAccess, lifecycleKeys, controllerReturns, unprovableReferenceReturns, declaresInstanceField);
        }
    }

    private static final class ReferenceFlow {
        private static final int THIS = 1;
        private static final int OTHER = 0;
        private static final int UNKNOWN = 2;
        private static final String NO_ARRAY_COMPONENT = "";

        private final Map<Integer, Integer> locals = new LinkedHashMap<>();
        private final Map<Integer, String> localArrayComponents = new LinkedHashMap<>();
        private final ArrayDeque<Integer> stack = new ArrayDeque<>();
        private final ArrayDeque<String> arrayComponents = new ArrayDeque<>();
        private final Map<Label, ArrayDeque<Integer>> joins = new IdentityHashMap<>();
        private final Map<Label, Map<Integer, Integer>> localJoins = new IdentityHashMap<>();
        private final Map<Label, ArrayDeque<String>> joinArrayComponents = new IdentityHashMap<>();
        private final Map<Label, Map<Integer, String>> localArrayComponentJoins = new IdentityHashMap<>();
        private final Set<Label> handlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<TryRange> tryRanges = new ArrayList<>();
        private final Set<TryRange> active = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Label, Set<TryRange>> entryCovered = new IdentityHashMap<>();
        private final Map<Label, Map<Integer, Integer>> exceptionLocals = new IdentityHashMap<>();
        private final Map<Label, Integer> thrownAtHandler = new IdentityHashMap<>();
        private final Map<Label, String> catchTypes = new IdentityHashMap<>();
        private final Set<Label> exceptionUnprovable = Collections.newSetFromMap(new IdentityHashMap<>());
        private Map<Integer, Integer> parameterLocals = Map.of();
        private Map<Integer, String> parameterArrayComponents = Map.of();
        private boolean codeStarted;
        private static final int REANALYSIS_BOUND = 8;
        private final Map<Label, Integer> reanalysisCount = new IdentityHashMap<>();
        private final Set<Label> visitedLabels = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Label> deadEntries = Collections.newSetFromMap(new IdentityHashMap<>());
        private final ArrayDeque<Label> dirtyLabels = new ArrayDeque<>();
        private final Set<Label> dirtyMembership = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Label, ArrayDeque<Integer>> entryStacks = new IdentityHashMap<>();
        private final Map<Label, Map<Integer, Integer>> entryLocals = new IdentityHashMap<>();
        private final Map<Label, ArrayDeque<String>> entryArrayComponents = new IdentityHashMap<>();
        private final Map<Label, Map<Integer, String>> entryLocalArrayComponents = new IdentityHashMap<>();
        private String takenArrayComponent;
        private boolean unknownReferenceConsumed;
        private boolean tracksController;
        private boolean lost;
        private boolean unreachable;
        private boolean argumentReceivedController;
        private boolean definiteControllerArgument;
        private boolean definiteControllerReceiver;
        private boolean unknownReceiver;
        private boolean controllerEscaped;
        private boolean storedThis;
        private long controllerArgumentMask;
        private boolean controllerAliasUnprovable;
        private Object[] argumentLiterals = new Object[0];
        private final List<Object> literalPool = new ArrayList<>();
        private final Set<String> controllerReturns;
        private final String ownerInternal;
        private int referenceReturns;
        private static final int RETURNED_THIS = 1;
        private static final int RETURNED_OTHER = 2;
        private static final int RETURNED_UNKNOWN = 4;
        private static final Object NULL_LITERAL = new Object();

        private boolean lost() {
            return lost;
        }

        private boolean argumentReceivedController() {
            return argumentReceivedController;
        }

        private boolean unknownReferenceConsumed() {
            return unknownReferenceConsumed;
        }

        private boolean hasDirty() {
            return !dirtyLabels.isEmpty();
        }

        private Label pollDirty() {
            final Label label = dirtyLabels.removeFirst();
            dirtyMembership.remove(label);
            return label;
        }

        private void restoreEntry(final Label label) {
            unreachable = false;
            adoptStack(entryStacks.get(label), entryArrayComponents.get(label));
            adoptLocals(entryLocals.get(label), entryLocalArrayComponents.get(label));
            active.clear();
            final Set<TryRange> covered = entryCovered.get(label);
            if (covered != null) {
                active.addAll(covered);
            }
        }

        private void forceLost() {
            lost = true;
        }

        private void finish() {
            if (!dirtyLabels.isEmpty()) {
                lost = true;
            }
            for (final TryRange range : tryRanges) {
                if (!visitedLabels.contains(range.start) || !visitedLabels.contains(range.end)) {
                    exceptionUnprovable.add(range.handler);
                    lost = true;
                }
            }
            if (!exceptionUnprovable.isEmpty()) {
                lost = true;
            }
        }

        private boolean unreachable() {
            return unreachable;
        }

        private void markController(final int variable) {
            tracksController = true;
            locals.put(variable, slot(THIS, 1));
        }

        private void markOther(final int variable) {
            if (ref(locals.getOrDefault(variable, slot(OTHER, 1))) != THIS) {
                locals.put(variable, slot(OTHER, 1));
            }
        }

        private void captureParameters() {
            parameterLocals = copyLocals(locals);
            parameterArrayComponents = copyLocalArrayComponents(localArrayComponents);
        }

        private boolean tracksController() {
            return tracksController;
        }

        private boolean definiteControllerPassed(
            final int opcode,
            final String owner,
            final String method,
            final String descriptor
        ) {
            consume(opcode, descriptor, true, owner, method);
            return definiteControllerArgument || definiteControllerReceiver;
        }

        private long controllerArgumentMask() {
            return controllerArgumentMask;
        }

        private boolean controllerAliasUnprovable() {
            return controllerAliasUnprovable;
        }

        private Object[] argumentLiterals() {
            return argumentLiterals;
        }

        private boolean definiteControllerReceived() {
            return definiteControllerArgument || definiteControllerReceiver;
        }

        private boolean controllerReceiver() {
            return definiteControllerReceiver;
        }

        private boolean controllerEscaped() {
            return controllerEscaped;
        }

        private final Set<String> holderTypes;
        private final ClassLoader bytesLoader;

        private ReferenceFlow(
            final boolean instance,
            final Set<String> controllerReturns,
            final String ownerInternal,
            final Set<String> holderTypes,
            final ClassLoader bytesLoader
        ) {
            this.controllerReturns = controllerReturns == null ? Set.of() : controllerReturns;
            this.ownerInternal = ownerInternal == null ? "" : ownerInternal;
            this.holderTypes = holderTypes == null ? Set.of() : holderTypes;
            this.bytesLoader = bytesLoader;
            if (instance) {
                locals.put(0, slot(THIS, 1));
                tracksController = true;
            }
        }

        private void insn(final int opcode) {
            if (throwsControl(opcode)) {
                beforeThrow();
            }
            if (unreachable) {
                return;
            }
            switch (opcode) {
                case Opcodes.NOP -> {
                }
                case Opcodes.ACONST_NULL -> push(OTHER, 1, NULL_LITERAL);
                case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.FCONST_0, Opcodes.FCONST_1,
                    Opcodes.FCONST_2 -> push(OTHER, 1);
                case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0, Opcodes.DCONST_1 -> push(OTHER, 2);
                case Opcodes.IALOAD, Opcodes.FALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
                    pop();
                    pop();
                    push(OTHER, 1);
                }
                case Opcodes.AALOAD -> {
                    pop();
                    pop();
                    final String component = takeArrayComponent();
                    pushLoadedReference(component, 1);
                }
                case Opcodes.LALOAD, Opcodes.DALOAD -> {
                    pop();
                    pop();
                    push(OTHER, 2);
                }
                case Opcodes.AASTORE -> {
                    final int value = pop();
                    pop();
                    pop();
                    noteStoredReference(value);
                }
                case Opcodes.IASTORE, Opcodes.FASTORE, Opcodes.BASTORE, Opcodes.CASTORE,
                    Opcodes.SASTORE, Opcodes.LASTORE, Opcodes.DASTORE -> {
                    pop();
                    pop();
                    pop();
                }
                case Opcodes.POP -> pop();
                case Opcodes.POP2 -> {
                    if (width(pop()) == 1) {
                        pop();
                    }
                }
                case Opcodes.DUP -> {
                    final int top = pop();
                    final String component = takeArrayComponent();
                    pushEncoded(top, component);
                    pushEncoded(top, component);
                }
                case Opcodes.DUP_X1 -> {
                    final int top = pop();
                    final String topComponent = takeArrayComponent();
                    final int under = pop();
                    final String underComponent = takeArrayComponent();
                    pushEncoded(top, topComponent);
                    pushEncoded(under, underComponent);
                    pushEncoded(top, topComponent);
                }
                case Opcodes.SWAP -> {
                    final int top = pop();
                    final String topComponent = takeArrayComponent();
                    final int under = pop();
                    final String underComponent = takeArrayComponent();
                    pushEncoded(top, topComponent);
                    pushEncoded(under, underComponent);
                }
                case Opcodes.ARRAYLENGTH -> {
                    pop();
                    push(OTHER, 1);
                }
                case Opcodes.ATHROW -> {
                    noteThrown(pop());
                    unreachable = true;
                }
                case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> pop();
                case Opcodes.ARETURN -> {
                    noteReferenceReturn(pop());
                    unreachable = true;
                }
                case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN -> {
                    pop();
                    unreachable = true;
                }
                case Opcodes.RETURN -> unreachable = true;
                default -> arithmetic(opcode);
            }
        }

        private void arithmetic(final int opcode) {
            if (opcode >= Opcodes.IADD && opcode <= Opcodes.DREM) {
                final int kind = (opcode - Opcodes.IADD) % 4;
                pop();
                pop();
                push(OTHER, kind == 1 || kind == 3 ? 2 : 1);
                return;
            }
            if (opcode >= Opcodes.INEG && opcode <= Opcodes.DNEG) {
                final int kind = opcode - Opcodes.INEG;
                pop();
                push(OTHER, kind == 1 || kind == 3 ? 2 : 1);
                return;
            }
            if (opcode >= Opcodes.ISHL && opcode <= Opcodes.LXOR) {
                final boolean wide = (opcode - Opcodes.ISHL) % 2 == 1;
                pop();
                pop();
                push(OTHER, wide ? 2 : 1);
                return;
            }
            if (opcode >= Opcodes.LCMP && opcode <= Opcodes.DCMPG) {
                pop();
                pop();
                push(OTHER, 1);
                return;
            }
            lost = true;
        }

        private void intInsn(final int opcode, final int operand) {
            if (opcode == Opcodes.NEWARRAY) {
                beforeThrow();
            }
            if (unreachable) {
                return;
            }
            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                push(OTHER, 1);
            } else if (opcode == Opcodes.NEWARRAY) {
                pop();
                pushLoadedReference(primitiveArrayDescriptor(operand), 1);
            } else {
                lost = true;
            }
        }

        private static String primitiveArrayDescriptor(final int operand) {
            return switch (operand) {
                case Opcodes.T_BOOLEAN -> "[Z";
                case Opcodes.T_CHAR -> "[C";
                case Opcodes.T_FLOAT -> "[F";
                case Opcodes.T_DOUBLE -> "[D";
                case Opcodes.T_BYTE -> "[B";
                case Opcodes.T_SHORT -> "[S";
                case Opcodes.T_INT -> "[I";
                case Opcodes.T_LONG -> "[J";
                default -> null;
            };
        }

        private void varInsn(final int opcode, final int variable) {
            if (unreachable) {
                return;
            }
            switch (opcode) {
                case Opcodes.ILOAD, Opcodes.FLOAD -> push(OTHER, 1);
                case Opcodes.LLOAD, Opcodes.DLOAD -> push(OTHER, 2);
                case Opcodes.ALOAD -> pushEncoded(locals.getOrDefault(variable, slot(UNKNOWN, 1)),
                    localArrayComponents.get(variable));
                case Opcodes.ISTORE, Opcodes.FSTORE -> {
                    pop();
                    localArrayComponents.remove(variable);
                }
                case Opcodes.LSTORE, Opcodes.DSTORE -> {
                    pop();
                    localArrayComponents.remove(variable);
                }
                case Opcodes.ASTORE -> {
                    final int encoded = pop();
                    final String component = takeArrayComponent();
                    locals.put(variable, encoded & 7);
                    if (component == null) {
                        localArrayComponents.remove(variable);
                    } else {
                        localArrayComponents.put(variable, component);
                    }
                }
                default -> lost = true;
            }
        }

        private void typeInsn(final int opcode, final String type) {
            if (opcode == Opcodes.NEW || opcode == Opcodes.ANEWARRAY || opcode == Opcodes.CHECKCAST) {
                beforeThrow();
            }
            if (unreachable) {
                return;
            }
            switch (opcode) {
                case Opcodes.NEW -> push(OTHER, 1);
                case Opcodes.ANEWARRAY -> {
                    pop();
                    pushLoadedReference(arrayDescriptor(type), 1);
                }
                case Opcodes.CHECKCAST -> {
                    if (type != null && !type.isEmpty() && type.charAt(0) == '[' && !stack.isEmpty()) {
                        final int encoded = pop();
                        takeArrayComponent();
                        pushEncoded(encoded, arrayComponent(type));
                    }
                }
                case Opcodes.INSTANCEOF -> {
                    pop();
                    push(OTHER, 1);
                }
                default -> lost = true;
            }
        }

        private void field(final int opcode, final String descriptor) {
            beforeThrow();
            if (unreachable) {
                return;
            }
            final int wide = descriptor == null ? 1 : Math.max(1, Type.getType(descriptor).getSize());
            switch (opcode) {
                case Opcodes.GETSTATIC -> pushLoadedReference(descriptor, wide);
                case Opcodes.PUTSTATIC -> noteStoredReference(pop());
                case Opcodes.GETFIELD -> {
                    pop();
                    pushLoadedReference(descriptor, wide);
                }
                case Opcodes.PUTFIELD -> {
                    final int value = pop();
                    pop();
                    noteStoredReference(value);
                }
                default -> lost = true;
            }
        }

        private void applyInvoke(final int opcode, final String descriptor) {
            consume(opcode, descriptor, false, null, null);
        }

        private boolean receivesController(
            final int opcode,
            final String owner,
            final String method,
            final String descriptor
        ) {
            final boolean received = consume(opcode, descriptor, true, owner, method);
            if (!received || lost || method == null || method.startsWith("<")) {
                return false;
            }
            if ((definiteControllerReceiver || unknownReceiver)
                && (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKESPECIAL)
                && jdkOrFrameworkOwner(owner)) {
                final Boolean finalInstance = finalInstanceMethod(owner, method, descriptor, bytesLoader);
                if (finalInstance == null) {
                    return true;
                }
                if (finalInstance) {
                    return reachesApplicationOverride(owner, method, descriptor, bytesLoader, new LinkedHashSet<>());
                }
            }
            if (!jdkOwner(owner)) {
                return false;
            }
            return jdkCallCanCallback(opcode, owner, method, descriptor);
        }

        private void ldc(final Object value) {
            if (value instanceof Type || value instanceof Handle || value instanceof ConstantDynamic) {
                beforeThrow();
            }
            if (unreachable) {
                return;
            }
            int wide = 1;
            if (value instanceof String text) {
                push(OTHER, 1, text);
                return;
            }
            if (value instanceof Long || value instanceof Double) {
                push(OTHER, 2);
                return;
            }
            if (value instanceof Integer || value instanceof Float || value instanceof Byte
                || value instanceof Short || value instanceof Boolean || value instanceof Character) {
                push(OTHER, 1);
                return;
            }
            if (value instanceof Type type) {
                pushLoadedReference(type.getSort() == Type.METHOD
                    ? "Ljava/lang/invoke/MethodType;" : "Ljava/lang/Class;", 1);
                return;
            }
            if (value instanceof Handle) {
                pushLoadedReference("Ljava/lang/invoke/MethodHandle;", 1);
                return;
            }
            if (value instanceof ConstantDynamic dynamic) {
                final String descriptor = dynamic.getDescriptor();
                final int dynamicWide = descriptor == null ? 1 : Math.max(1, Type.getType(descriptor).getSize());
                pushLoadedReference(descriptor, dynamicWide);
                return;
            }
            pushLoadedReference(null, wide);
        }

        private void jump(final int opcode, final Label label) {
            if (!unreachable) {
                switch (opcode) {
                    case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
                        Opcodes.IFNULL, Opcodes.IFNONNULL -> pop();
                    case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                        Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> {
                        pop();
                        pop();
                    }
                    case Opcodes.GOTO -> {
                    }
                    default -> lost = true;
                }
            }
            record(label);
            if (opcode == Opcodes.GOTO) {
                unreachable = true;
                clearStack();
            }
        }

        private void label(final Label label) {
            codeStarted = true;
            retarget(label);
            if (handlers.contains(label)) {
                clearStack();
                unreachable = false;
                if (exceptionUnprovable.contains(label)) {
                    lost = true;
                }
                locals.clear();
                localArrayComponents.clear();
                final Map<Integer, Integer> proved = exceptionLocals.get(label);
                if (proved != null) {
                    locals.putAll(proved);
                } else {
                    locals.putAll(parameterLocals);
                }
                localArrayComponents.putAll(parameterArrayComponents);
                final int thrown = thrownKind(label);
                if (thrown == THIS || thrown == UNKNOWN) {
                    lost = true;
                }
                push(thrown, 1);
                deadEntries.remove(label);
                saveEntry(label);
                return;
            }
            if (!unreachable) {
                mergePredecessor(label);
            }
            final ArrayDeque<Integer> incoming = joins.get(label);
            final Map<Integer, Integer> incomingLocals = localJoins.get(label);
            if (incoming == null) {
                if (unreachable) {
                    clearStack();
                    deadEntries.add(label);
                } else {
                    deadEntries.remove(label);
                }
            } else if (unreachable) {
                adoptStack(incoming, joinArrayComponents.get(label));
                if (incomingLocals != null) {
                    adoptLocals(incomingLocals, localArrayComponentJoins.get(label));
                }
                unreachable = false;
                deadEntries.remove(label);
            } else {
                adoptStack(incoming, joinArrayComponents.get(label));
                if (incomingLocals != null) {
                    adoptLocals(incomingLocals, localArrayComponentJoins.get(label));
                }
                deadEntries.remove(label);
            }
            saveEntry(label);
        }

        private void switchInsn(final Label defaultLabel, final Label[] labels) {
            if (!unreachable) {
                pop();
            }
            record(defaultLabel);
            if (labels != null) {
                for (final Label label : labels) {
                    record(label);
                }
            }
            unreachable = true;
            clearStack();
        }

        private void multiNew(final int dimensions, final String descriptor) {
            beforeThrow();
            if (unreachable) {
                return;
            }
            for (int index = 0; index < dimensions; index++) {
                pop();
            }
            pushLoadedReference(descriptor, 1);
        }

        private void tryCatch(final Label start, final Label end, final Label handler, final String type) {
            if (start == null || end == null || handler == null) {
                lost = true;
                return;
            }
            rememberCatch(handler, type);
            if (codeStarted) {
                lost = true;
                exceptionUnprovable.add(handler);
                return;
            }
            handlers.add(handler);
            tryRanges.add(new TryRange(start, end, handler));
        }

        private void rememberCatch(final Label handler, final String type) {
            if (!catchTypes.containsKey(handler)) {
                catchTypes.put(handler, type);
                return;
            }
            final String prior = catchTypes.get(handler);
            if (prior == null || type == null || !prior.equals(type)) {
                catchTypes.put(handler, null);
            }
        }

        private void retarget(final Label label) {
            final List<TryRange> ended = new ArrayList<>();
            for (final TryRange range : active) {
                if (range.end == label) {
                    ended.add(range);
                }
            }
            active.removeAll(ended);
            for (final TryRange range : tryRanges) {
                if (range.start == label) {
                    active.add(range);
                }
            }
        }

        private void beforeThrow() {
            if (unreachable || active.isEmpty()) {
                return;
            }
            if (lost) {
                for (final TryRange range : active) {
                    exceptionUnprovable.add(range.handler);
                }
                return;
            }
            for (final TryRange range : active) {
                mergeExceptional(range.handler);
            }
        }

        private void mergeExceptional(final Label handler) {
            if (exceptionUnprovable.contains(handler)) {
                lost = true;
                return;
            }
            final boolean lostBefore = lost;
            final Map<Integer, Integer> snapshot = copyLocals(locals);
            final Map<Integer, Integer> prior = exceptionLocals.get(handler);
            final Map<Integer, Integer> merged = prior == null ? snapshot : mergeLocals(prior, snapshot);
            exceptionLocals.put(handler, merged);
            if (lost) {
                if (!lostBefore) {
                    exceptionUnprovable.add(handler);
                }
                return;
            }
            if (visitedLabels.contains(handler) && localAliasDiffers(entryLocals.get(handler), merged)) {
                scheduleHandler(handler);
            }
        }

        private void noteThrown(final int thrown) {
            final int kind = ref(thrown);
            if (kind == THIS || kind == UNKNOWN) {
                lost = true;
            }
            if (active.isEmpty()) {
                return;
            }
            final int encoded = slot(kind, 1);
            for (final TryRange range : active) {
                final Integer prior = thrownAtHandler.get(range.handler);
                final int merged = prior == null ? encoded : mergeThrown(prior, encoded);
                thrownAtHandler.put(range.handler, merged);
                if (ref(merged) == THIS || ref(merged) == UNKNOWN) {
                    lost = true;
                    exceptionUnprovable.add(range.handler);
                }
            }
        }

        private static int mergeThrown(final int left, final int right) {
            final int leftKind = left & 3;
            final int rightKind = right & 3;
            if (leftKind == rightKind) {
                return leftKind;
            }
            return UNKNOWN;
        }

        private int thrownKind(final Label label) {
            final int caught = catchTypes.containsKey(label) ? catchKind(catchTypes.get(label)) : UNKNOWN;
            final Integer thrown = thrownAtHandler.get(label);
            if (thrown == null) {
                return caught;
            }
            final int explicit = ref(thrown);
            return explicit == caught ? explicit : UNKNOWN;
        }

        private int catchKind(final String type) {
            if (holderTypes.isEmpty()) {
                return UNKNOWN;
            }
            if (type == null || type.isEmpty()) {
                return holderTypes.contains("java/lang/Throwable") ? UNKNOWN : OTHER;
            }
            if (type.charAt(0) == '[') {
                return OTHER;
            }
            return holderTypes.contains(type) ? UNKNOWN : OTHER;
        }

        private void scheduleHandler(final Label label) {
            if (lost || exceptionUnprovable.contains(label)) {
                lost = true;
                return;
            }
            final int thrown = thrownKind(label);
            if (thrown == THIS || thrown == UNKNOWN) {
                lost = true;
                exceptionUnprovable.add(label);
                return;
            }
            final ArrayDeque<Integer> stacked = new ArrayDeque<>();
            stacked.addFirst(slot(thrown, 1));
            entryStacks.put(label, stacked);
            entryLocals.put(label, copyLocals(exceptionLocals.get(label)));
            if (!dirtyMembership.add(label)) {
                return;
            }
            dirtyLabels.addLast(label);
            final int count = reanalysisCount.merge(label, 1, Integer::sum);
            if (count > REANALYSIS_BOUND) {
                lost = true;
                exceptionUnprovable.add(label);
                dirtyMembership.remove(label);
                dirtyLabels.remove(label);
            }
        }

        private static boolean throwsControl(final int opcode) {
            return switch (opcode) {
                case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD,
                    Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD,
                    Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE, Opcodes.AASTORE,
                    Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE,
                    Opcodes.IDIV, Opcodes.LDIV, Opcodes.IREM, Opcodes.LREM,
                    Opcodes.ATHROW, Opcodes.ARRAYLENGTH, Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> true;
                default -> false;
            };
        }

        private boolean consume(
            final int opcode,
            final String descriptor,
            final boolean trackThis,
            final String owner,
            final String method
        ) {
            beforeThrow();
            argumentReceivedController = false;
            definiteControllerArgument = false;
            definiteControllerReceiver = false;
            unknownReceiver = false;
            controllerArgumentMask = 0L;
            controllerAliasUnprovable = false;
            unknownReferenceConsumed = false;
            argumentLiterals = new Object[0];
            if (descriptor == null) {
                lost = true;
                return true;
            }
            final Type[] arguments = Type.getArgumentTypes(descriptor);
            argumentLiterals = new Object[arguments.length];
            final int[] calleeSlots = new int[arguments.length];
            int cursor = opcode == Opcodes.INVOKESTATIC ? 0 : 1;
            for (int index = 0; index < arguments.length; index++) {
                calleeSlots[index] = cursor;
                cursor += arguments[index].getSize();
            }
            boolean received = false;
            for (int index = arguments.length - 1; index >= 0; index--) {
                final int popped = pop();
                argumentLiterals[index] = literalOf(popped);
                if (trackThis && (ref(popped) == THIS || ref(popped) == UNKNOWN)) {
                    received = true;
                    argumentReceivedController = true;
                    if (ref(popped) == UNKNOWN) {
                        unknownReferenceConsumed = true;
                    }
                    if (ref(popped) == THIS) {
                        definiteControllerArgument = true;
                        final int slot = calleeSlots[index];
                        if (slot >= 0 && slot < 63) {
                            controllerArgumentMask |= 1L << slot;
                        } else {
                            controllerAliasUnprovable = true;
                        }
                    }
                }
            }
            if (opcode != Opcodes.INVOKESTATIC) {
                final int receiver = pop();
                if (trackThis && (ref(receiver) == THIS || ref(receiver) == UNKNOWN)) {
                    received = true;
                    if (ref(receiver) == UNKNOWN) {
                        unknownReceiver = true;
                        unknownReferenceConsumed = true;
                    }
                    if (ref(receiver) == THIS) {
                        definiteControllerReceiver = true;
                    }
                }
            }
            final Type returned = Type.getReturnType(descriptor);
            if (returned.getSort() != Type.VOID) {
                final int wide = Math.max(1, returned.getSize());
                if (returnsControllerAlias(owner, method, descriptor) || closureThisObject(owner, method)) {
                    push(THIS, wide);
                } else {
                    pushLoadedReference(returned.getDescriptor(), wide);
                }
            }
            return received;
        }

        private boolean returnsControllerAlias(final String owner, final String method, final String descriptor) {
            if (owner == null || method == null || descriptor == null || method.startsWith("<")
                || !ownerInternal.equals(owner)) {
                return false;
            }
            final int sort = Type.getReturnType(descriptor).getSort();
            if (sort != Type.OBJECT && sort != Type.ARRAY) {
                return false;
            }
            return controllerReturns.contains(method + '\0' + descriptor);
        }

        private void noteReferenceReturn(final int encoded) {
            if (lost) {
                referenceReturns |= RETURNED_UNKNOWN;
                return;
            }
            final int kind = ref(encoded);
            if (kind == THIS) {
                referenceReturns |= RETURNED_THIS;
            } else if (kind == OTHER) {
                referenceReturns |= RETURNED_OTHER;
            } else {
                referenceReturns |= RETURNED_UNKNOWN;
            }
        }

        private boolean returnsController() {
            return (referenceReturns & RETURNED_THIS) != 0
                && (referenceReturns & (RETURNED_OTHER | RETURNED_UNKNOWN)) == 0
                && !lost;
        }

        private boolean referenceReturnUnprovable() {
            if ((referenceReturns & RETURNED_UNKNOWN) != 0) {
                return true;
            }
            return (referenceReturns & RETURNED_THIS) != 0 && (referenceReturns & RETURNED_OTHER) != 0;
        }

        private void record(final Label label) {
            if (label == null) {
                lost = true;
                return;
            }
            if (unreachable) {
                return;
            }
            mergePredecessor(label);
            if (visitedLabels.contains(label)) {
                schedule(label);
            }
        }

        private void mergePredecessor(final Label label) {
            final ArrayDeque<Integer> stacked = copyStack(stack);
            final ArrayDeque<Integer> existing = joins.get(label);
            if (existing == null) {
                joins.put(label, stacked);
                joinArrayComponents.put(label, copyArrayComponents(arrayComponents));
            } else {
                final ArrayDeque<Integer> merged = mergeStacks(existing, stacked);
                joins.put(label, merged);
                joinArrayComponents.put(label, mergeArrayComponents(
                    joinArrayComponents.get(label), arrayComponents, merged.size()));
            }
            final Map<Integer, Integer> snapshot = copyLocals(locals);
            final Map<Integer, Integer> prior = localJoins.get(label);
            if (prior == null) {
                localJoins.put(label, snapshot);
                localArrayComponentJoins.put(label, copyLocalArrayComponents(localArrayComponents));
            } else {
                localJoins.put(label, mergeLocals(prior, snapshot));
                localArrayComponentJoins.put(label, mergeLocalArrayComponents(
                    localArrayComponentJoins.get(label), localArrayComponents));
            }
        }

        private void saveEntry(final Label label) {
            visitedLabels.add(label);
            entryStacks.put(label, copyStack(stack));
            entryArrayComponents.put(label, copyArrayComponents(arrayComponents));
            entryLocals.put(label, copyLocals(locals));
            entryLocalArrayComponents.put(label, copyLocalArrayComponents(localArrayComponents));
            entryCovered.put(label, copyCovered());
        }

        private Set<TryRange> copyCovered() {
            final Set<TryRange> copy = Collections.newSetFromMap(new IdentityHashMap<>());
            copy.addAll(active);
            return copy;
        }

        private void schedule(final Label label) {
            if (lost) {
                return;
            }
            final boolean dead = deadEntries.remove(label);
            if (handlers.contains(label)) {
                if (dead || aliasDiffers(entryStacks.get(label), joins.get(label),
                    entryLocals.get(label), localJoins.get(label))) {
                    lost = true;
                }
                return;
            }
            if (!dead && !aliasDiffers(entryStacks.get(label), joins.get(label),
                entryLocals.get(label), localJoins.get(label))) {
                return;
            }
            final ArrayDeque<Integer> joined = joins.get(label);
            entryStacks.put(label, joined == null ? new ArrayDeque<>() : copyStack(joined));
            entryArrayComponents.put(label, copyArrayComponents(joinArrayComponents.get(label)));
            final Map<Integer, Integer> joinedLocals = localJoins.get(label);
            entryLocals.put(label, joinedLocals == null ? new LinkedHashMap<>() : copyLocals(joinedLocals));
            entryLocalArrayComponents.put(label,
                copyLocalArrayComponents(localArrayComponentJoins.get(label)));
            if (!dirtyMembership.add(label)) {
                return;
            }
            dirtyLabels.addLast(label);
            final int count = reanalysisCount.merge(label, 1, Integer::sum);
            if (count > REANALYSIS_BOUND) {
                lost = true;
                dirtyMembership.remove(label);
                dirtyLabels.remove(label);
            }
        }

        private void noteStoredReference(final int encoded) {
            final int kind = ref(encoded);
            if (kind == THIS || kind == UNKNOWN) {
                controllerEscaped = true;
                if (kind == THIS) {
                    storedThis = true;
                }
            }
        }

        private void noteReferenceLoad() {
            if (storedThis) {
                controllerEscaped = true;
            }
        }

        private static boolean referenceDescriptor(final String descriptor) {
            return descriptor == null || descriptor.isEmpty()
                || descriptor.charAt(0) == 'L' || descriptor.charAt(0) == '[';
        }

        private boolean referenceMightBeController(final String descriptor) {
            if (descriptor == null || descriptor.isEmpty()) {
                return true;
            }
            if (descriptor.charAt(0) != 'L' || descriptor.length() < 3 || !descriptor.endsWith(";")) {
                return false;
            }
            return holderTypes.contains(descriptor.substring(1, descriptor.length() - 1));
        }

        private int classifiedReference(final String descriptor) {
            if (descriptor == null || descriptor.isEmpty()) {
                return UNKNOWN;
            }
            final char kind = descriptor.charAt(0);
            if (kind != 'L' && kind != '[') {
                return OTHER;
            }
            if (kind == '[') {
                return OTHER;
            }
            return referenceMightBeController(descriptor) ? UNKNOWN : OTHER;
        }

        private void pushLoadedReference(final String descriptor, final int wide) {
            if (referenceDescriptor(descriptor)) {
                noteReferenceLoad();
            }
            push(classifiedReference(descriptor), wide, null, arrayComponent(descriptor));
        }

        private static String arrayComponent(final String descriptor) {
            if (descriptor == null || descriptor.length() < 2 || descriptor.charAt(0) != '[') {
                return null;
            }
            return descriptor.substring(1);
        }

        private static String elementDescriptor(final String internalOrDescriptor) {
            if (internalOrDescriptor == null || internalOrDescriptor.isEmpty()) {
                return null;
            }
            if (internalOrDescriptor.charAt(0) == '[') {
                return internalOrDescriptor;
            }
            return "L" + internalOrDescriptor + ";";
        }

        private static String arrayDescriptor(final String element) {
            final String component = elementDescriptor(element);
            if (component == null) {
                return null;
            }
            return "[" + component;
        }

        private void demoteObjectParameters(final boolean instance, final String descriptor) {
            if (descriptor == null) {
                return;
            }
            int slot = instance ? 1 : 0;
            for (final Type argument : Type.getArgumentTypes(descriptor)) {
                final int kind = ref(locals.getOrDefault(slot, slot(OTHER, 1)));
                if (argument.getSort() == Type.OBJECT && "java/lang/Object".equals(argument.getInternalName())
                    && kind != UNKNOWN && kind != THIS) {
                    locals.put(slot, slot(OTHER, 1));
                }
                slot += argument.getSize();
            }
        }

        private void seedArrayParameters(final boolean instance, final String descriptor) {
            if (descriptor == null) {
                return;
            }
            int slot = instance ? 1 : 0;
            for (final Type argument : Type.getArgumentTypes(descriptor)) {
                final int sort = argument.getSort();
                if (sort == Type.ARRAY || sort == Type.OBJECT) {
                    if (sort == Type.ARRAY) {
                        localArrayComponents.put(slot, argument.getElementType().getDescriptor());
                    }
                    if (ref(locals.getOrDefault(slot, slot(OTHER, 1))) != THIS) {
                        locals.put(slot, slot(classifiedReference(argument.getDescriptor()), 1));
                    }
                }
                slot += argument.getSize();
            }
        }

        private static ArrayDeque<Integer> copyStack(final ArrayDeque<Integer> source) {
            return source == null ? new ArrayDeque<>() : new ArrayDeque<>(source);
        }

        private static Map<Integer, Integer> copyLocals(final Map<Integer, Integer> source) {
            return source == null ? new LinkedHashMap<>() : new LinkedHashMap<>(source);
        }

        private int mergeRef(final int left, final int right) {
            if (width(left) != width(right)) {
                lost = true;
                return slot(UNKNOWN, 1);
            }
            if (ref(left) != ref(right)) {
                return slot(UNKNOWN, width(left));
            }
            if ((left >>> 3) != (right >>> 3)) {
                return left & 7;
            }
            return left;
        }

        private ArrayDeque<Integer> mergeStacks(final ArrayDeque<Integer> left, final ArrayDeque<Integer> right) {
            if (left.size() != right.size()) {
                lost = true;
                return copyStack(left);
            }
            final ArrayDeque<Integer> merged = new ArrayDeque<>();
            final java.util.Iterator<Integer> rightValues = right.iterator();
            for (final int value : left) {
                if (!rightValues.hasNext()) {
                    lost = true;
                    return merged;
                }
                merged.add(mergeRef(value, rightValues.next()));
            }
            return merged;
        }

        private Map<Integer, Integer> mergeLocals(
            final Map<Integer, Integer> left,
            final Map<Integer, Integer> right
        ) {
            final Map<Integer, Integer> merged = new LinkedHashMap<>();
            final Set<Integer> keys = new LinkedHashSet<>();
            keys.addAll(left.keySet());
            keys.addAll(right.keySet());
            for (final Integer key : keys) {
                final Integer leftValue = left.get(key);
                final Integer rightValue = right.get(key);
                if (leftValue == null) {
                    merged.put(key, controllerKind(rightValue) ? slot(UNKNOWN, width(rightValue)) : rightValue);
                } else if (rightValue == null) {
                    merged.put(key, controllerKind(leftValue) ? slot(UNKNOWN, width(leftValue)) : leftValue);
                } else {
                    merged.put(key, mergeRef(leftValue, rightValue));
                }
            }
            return merged;
        }

        private boolean aliasDiffers(
            final ArrayDeque<Integer> leftStack,
            final ArrayDeque<Integer> rightStack,
            final Map<Integer, Integer> leftLocals,
            final Map<Integer, Integer> rightLocals
        ) {
            if (stackAliasDiffers(leftStack, rightStack)) {
                return true;
            }
            return localAliasDiffers(leftLocals, rightLocals);
        }

        private boolean stackAliasDiffers(final ArrayDeque<Integer> left, final ArrayDeque<Integer> right) {
            final ArrayDeque<Integer> first = left == null ? new ArrayDeque<>() : left;
            final ArrayDeque<Integer> second = right == null ? new ArrayDeque<>() : right;
            if (first.size() != second.size()) {
                return controllerOnStack(first) || controllerOnStack(second);
            }
            final java.util.Iterator<Integer> rightValues = second.iterator();
            for (final int value : first) {
                final int other = rightValues.next();
                if (ref(value) != ref(other)
                    && (controllerKind(value) || controllerKind(other) || width(value) != width(other))) {
                    return true;
                }
            }
            return false;
        }

        private static boolean controllerOnStack(final ArrayDeque<Integer> stack) {
            for (final int value : stack) {
                if (controllerKind(value)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean localAliasDiffers(
            final Map<Integer, Integer> left,
            final Map<Integer, Integer> right
        ) {
            final Map<Integer, Integer> first = left == null ? Map.of() : left;
            final Map<Integer, Integer> second = right == null ? Map.of() : right;
            final Set<Integer> keys = new LinkedHashSet<>();
            keys.addAll(first.keySet());
            keys.addAll(second.keySet());
            for (final Integer key : keys) {
                final int leftKind = first.containsKey(key) ? ref(first.get(key)) : OTHER;
                final int rightKind = second.containsKey(key) ? ref(second.get(key)) : OTHER;
                if (leftKind != rightKind && (leftKind == THIS || leftKind == UNKNOWN
                    || rightKind == THIS || rightKind == UNKNOWN)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean controllerKind(final int encoded) {
            final int kind = ref(encoded);
            return kind == THIS || kind == UNKNOWN;
        }

        private int pop() {
            if (stack.isEmpty()) {
                lost = true;
                takenArrayComponent = null;
                return slot(UNKNOWN, 1);
            }
            takenArrayComponent = arrayComponents.isEmpty() ? null : arrayComponents.removeFirst();
            return stack.removeFirst();
        }

        private String takeArrayComponent() {
            final String component = takenArrayComponent;
            takenArrayComponent = null;
            return component == null || component.isEmpty() ? null : component;
        }

        private void clearStack() {
            stack.clear();
            arrayComponents.clear();
            takenArrayComponent = null;
        }

        private void adoptStack(final ArrayDeque<Integer> incoming, final ArrayDeque<String> incomingComponents) {
            clearStack();
            if (incoming == null) {
                return;
            }
            stack.addAll(copyStack(incoming));
            if (incomingComponents != null && incomingComponents.size() == stack.size()) {
                arrayComponents.addAll(copyArrayComponents(incomingComponents));
            } else {
                for (int index = 0; index < stack.size(); index++) {
                    arrayComponents.addLast(NO_ARRAY_COMPONENT);
                }
            }
        }

        private void adoptLocals(
            final Map<Integer, Integer> incoming,
            final Map<Integer, String> incomingComponents
        ) {
            locals.clear();
            localArrayComponents.clear();
            if (incoming != null) {
                locals.putAll(incoming);
            }
            if (incomingComponents != null) {
                localArrayComponents.putAll(incomingComponents);
            }
        }

        private void push(final int refKind, final int wide) {
            push(refKind, wide, null, null);
        }

        private void push(final int refKind, final int wide, final Object literal) {
            push(refKind, wide, literal, null);
        }

        private void push(final int refKind, final int wide, final Object literal, final String component) {
            if (!unreachable) {
                stack.addFirst(tag(slot(refKind, wide), literal));
                arrayComponents.addFirst(storedArrayComponent(component));
            }
        }

        private int tag(final int encoded, final Object literal) {
            if (literal == null) {
                return encoded;
            }
            literalPool.add(literal);
            return (encoded & 7) | (literalPool.size() << 3);
        }

        private Object literalOf(final int encoded) {
            final int id = encoded >>> 3;
            if (id <= 0 || id > literalPool.size()) {
                return null;
            }
            return literalPool.get(id - 1);
        }

        private static boolean closureThisObject(final String owner, final String method) {
            return "getThisObject".equals(method) && owner != null
                && ("groovy/lang/Closure".equals(owner) || owner.endsWith("Closure"));
        }

        private void pushEncoded(final int encoded, final String component) {
            if (!unreachable) {
                stack.addFirst(encoded);
                arrayComponents.addFirst(storedArrayComponent(component));
            }
        }

        private static String storedArrayComponent(final String component) {
            return component == null || component.isEmpty() ? NO_ARRAY_COMPONENT : component;
        }

        private static ArrayDeque<String> copyArrayComponents(final ArrayDeque<String> source) {
            return source == null ? new ArrayDeque<>() : new ArrayDeque<>(source);
        }

        private static Map<Integer, String> copyLocalArrayComponents(final Map<Integer, String> source) {
            return source == null ? new LinkedHashMap<>() : new LinkedHashMap<>(source);
        }

        private static ArrayDeque<String> mergeArrayComponents(
            final ArrayDeque<String> left,
            final ArrayDeque<String> right,
            final int stackSize
        ) {
            final ArrayDeque<String> merged = new ArrayDeque<>();
            if (left == null || right == null || left.size() != right.size() || left.size() != stackSize) {
                for (int index = 0; index < stackSize; index++) {
                    merged.addLast(NO_ARRAY_COMPONENT);
                }
                return merged;
            }
            final java.util.Iterator<String> rightValues = right.iterator();
            for (final String value : left) {
                final String other = rightValues.hasNext() ? rightValues.next() : NO_ARRAY_COMPONENT;
                merged.addLast(value != null && !value.isEmpty() && value.equals(other)
                    ? value : NO_ARRAY_COMPONENT);
            }
            return merged;
        }

        private static Map<Integer, String> mergeLocalArrayComponents(
            final Map<Integer, String> left,
            final Map<Integer, String> right
        ) {
            final Map<Integer, String> merged = new LinkedHashMap<>();
            if (left == null || right == null) {
                return merged;
            }
            for (final Map.Entry<Integer, String> entry : left.entrySet()) {
                if (entry.getValue() != null && entry.getValue().equals(right.get(entry.getKey()))) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
            return merged;
        }

        private static int slot(final int refKind, final int wide) {
            return refKind | (wide == 2 ? 4 : 0);
        }

        private static int ref(final int encoded) {
            return encoded & 3;
        }

        private static int width(final int encoded) {
            return (encoded & 4) == 0 ? 1 : 2;
        }

        private static final class TryRange {
            private final Label start;
            private final Label end;
            private final Label handler;

            private TryRange(final Label start, final Label end, final Label handler) {
                this.start = start;
                this.end = end;
                this.handler = handler;
            }
        }
    }
}
