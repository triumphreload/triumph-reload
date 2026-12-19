package com.triumphinteractive.reload.spring;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Service;
import org.springframework.stereotype.Component;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.EnhancedMemberChangeValidator;

/** Approves member-only enhanced redefinition for a live plain Spring singleton service. */
public final class SpringPlainSingletonEnhancedRedefinitionPolicy implements EnhancedRedefinitionPolicy {
    private static final String SERVICE_DESCRIPTOR = "Lorg/springframework/stereotype/Service;";
    private static final String COMPONENT_DESCRIPTOR = "Lorg/springframework/stereotype/Component;";
    private final Supplier<? extends ConfigurableApplicationContext> contextSupplier;

    /** Creates a policy backed by the current application context supplier. */
    public SpringPlainSingletonEnhancedRedefinitionPolicy(
        final Supplier<? extends ConfigurableApplicationContext> contextSupplier
    ) {
        this.contextSupplier = Objects.requireNonNull(contextSupplier, "contextSupplier");
    }

    @Override
    public boolean allows(final EnhancedRedefinitionRequest request) {
        try {
            return request != null && allowsRequest(request) && allowsRuntime(request.classChanges().getFirst());
        } catch (final RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private boolean allowsRequest(final EnhancedRedefinitionRequest request) {
        if (request.classifiedTier() != ReloadTier.CONTEXT_REBUILD
            || request.changedSourcePaths().size() != 1
            || request.classChanges().size() != 1) {
            return false;
        }
        final Path source = request.changedSourcePaths().getFirst();
        if (!source.isAbsolute() || !source.equals(source.normalize()) || source.getFileName() == null
            || !source.getFileName().toString().endsWith(".java")) {
            return false;
        }
        final EnhancedRedefinitionRequest.ClassChange change = request.classChanges().getFirst();
        final String internalName = change.binaryName().replace('.', '/');
        final int simpleNameStart = change.binaryName().lastIndexOf('.') + 1;
        final String simpleName = change.binaryName().substring(simpleNameStart);
        if (!change.owningSource().equals(source)
            || !change.topLevel()
            || simpleName.indexOf('$') >= 0
            || !source.getFileName().toString().equals(simpleName + ".java")
            || change.loadedClass().isEmpty()
            || !change.loadedClass().get().getName().equals(change.binaryName())
            || !change.previousShape().internalName().equals(internalName)
            || !change.currentShape().internalName().equals(internalName)
            || !ShapeComparator.compare(change.previousShape(), change.currentShape()).equals(change.delta())) {
            return false;
        }
        final ClassShape previous = change.previousShape();
        final ClassShape current = change.currentShape();
        return (previous.classAnnotations().equals(List.of(SERVICE_DESCRIPTOR))
                || previous.classAnnotations().equals(List.of(COMPONENT_DESCRIPTOR)))
            && current.classAnnotations().equals(previous.classAnnotations())
            && EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(previous, current);
    }

    private boolean allowsRuntime(final EnhancedRedefinitionRequest.ClassChange change) {
        final Class<?> loadedClass = change.loadedClass().orElseThrow();
        final Service service = loadedClass.getDeclaredAnnotation(Service.class);
        final Component component = loadedClass.getDeclaredAnnotation(Component.class);
        if ((service == null || !service.value().isEmpty())
            && (component == null || !component.value().isEmpty())) {
            return false;
        }
        final ConfigurableApplicationContext context = contextSupplier.get();
        if (context == null || !context.isActive() || context.getParent() != null) {
            return false;
        }
        final ConfigurableListableBeanFactory beanFactory = context.getBeanFactory();
        String candidateName = null;
        Object candidate = null;
        for (final String beanName : beanFactory.getSingletonNames()) {
            final Object singleton = beanFactory.getSingleton(beanName);
            if (singleton != null && singleton.getClass() == loadedClass) {
                if (candidate != null) {
                    return false;
                }
                candidateName = beanName;
                candidate = singleton;
            }
        }
        return candidate != null
            && !AopUtils.isAopProxy(candidate)
            && !beanFactory.isFactoryBean(candidateName);
    }

}
