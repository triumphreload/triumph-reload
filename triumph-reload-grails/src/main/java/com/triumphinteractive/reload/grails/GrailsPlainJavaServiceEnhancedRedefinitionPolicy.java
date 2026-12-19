package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Service;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.EnhancedMemberChangeValidator;

/** Approves member-only enhanced redefinition for a live plain Grails Java service. */
public final class GrailsPlainJavaServiceEnhancedRedefinitionPolicy implements EnhancedRedefinitionPolicy {
    private static final String SERVICE_ANNOTATION = "Lorg/springframework/stereotype/Service;";
    private final Supplier<? extends ConfigurableApplicationContext> contextSupplier;

    /** Creates a fail-closed policy over the currently active application context. */
    public GrailsPlainJavaServiceEnhancedRedefinitionPolicy(
        final Supplier<? extends ConfigurableApplicationContext> contextSupplier
    ) {
        this.contextSupplier = Objects.requireNonNull(contextSupplier, "contextSupplier");
    }

    @Override
    public boolean allows(final EnhancedRedefinitionRequest request) {
        try {
            return request != null && allowsRequest(request) && allowsRuntime(request.classChanges().getFirst());
        } catch (final RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean allowsRequest(final EnhancedRedefinitionRequest request) {
        if (request.classifiedTier() != ReloadTier.CONTEXT_REBUILD
            || request.changedSourcePaths().size() != 1
            || request.classChanges().size() != 1) {
            return false;
        }
        final Path source = request.changedSourcePaths().getFirst();
        if (!source.isAbsolute() || !source.equals(source.normalize()) || source.getFileName() == null
            || !source.getFileName().toString().endsWith(".java")
            || ArtefactClassifier.classify(source) != GrailsArtefactType.SERVICE) {
            return false;
        }
        final EnhancedRedefinitionRequest.ClassChange change = request.classChanges().getFirst();
        if (!change.topLevel() || !source.equals(change.owningSource()) || change.loadedClass().isEmpty()) {
            return false;
        }
        final Class<?> loadedClass = change.loadedClass().get();
        if (loadedClass.isAnnotation() || loadedClass.isEnum()
            || loadedClass.isInterface() || loadedClass.isRecord() || loadedClass.isSynthetic()) {
            return false;
        }
        final String simpleName = loadedClass.getSimpleName();
        final String sourceName = source.getFileName().toString();
        final String internalName = change.binaryName().replace('.', '/');
        final ClassShape previous = change.previousShape();
        final ClassShape current = change.currentShape();
        return sourceName.equals(simpleName + ".java")
            && loadedClass.getName().equals(change.binaryName())
            && previous.internalName().equals(internalName)
            && current.internalName().equals(internalName)
            && previous.classAnnotations().equals(List.of(SERVICE_ANNOTATION))
            && current.classAnnotations().equals(List.of(SERVICE_ANNOTATION))
            && ShapeComparator.compare(previous, current).equals(change.delta())
            && EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(previous, current);
    }

    private boolean allowsRuntime(final EnhancedRedefinitionRequest.ClassChange change) {
        final Class<?> loadedClass = change.loadedClass().orElseThrow();
        final Service annotation = loadedClass.getDeclaredAnnotation(Service.class);
        if (annotation == null || !annotation.value().isEmpty()) {
            return false;
        }
        final ConfigurableApplicationContext context = contextSupplier.get();
        if (context == null || !context.isActive()) {
            return false;
        }
        Object candidate = null;
        BeanFactory current = context.getBeanFactory();
        while (current instanceof ConfigurableListableBeanFactory beans) {
            for (final String name : beans.getSingletonNames()) {
                if (name.startsWith("&")) {
                    continue;
                }
                final Object singleton = beans.getSingleton(name);
                if (singleton instanceof FactoryBean<?> || beans.isFactoryBean(name)) {
                    continue;
                }
                if (singleton != null && singleton.getClass() == loadedClass) {
                    if (candidate != null) {
                        return false;
                    }
                    candidate = singleton;
                }
            }
            current = beans instanceof HierarchicalBeanFactory hierarchy ? hierarchy.getParentBeanFactory() : null;
        }
        return candidate != null && !AopUtils.isAopProxy(candidate);
    }

}
