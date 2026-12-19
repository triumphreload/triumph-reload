package com.triumphinteractive.reload.spring;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.RestController;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.EnhancedMemberChangeValidator;

/** Approves member-only enhanced redefinition for a live plain Spring REST controller. */
public final class SpringPlainRestControllerEnhancedRedefinitionPolicy implements EnhancedRedefinitionPolicy {
    private static final String REST_CONTROLLER_DESCRIPTOR = "Lorg/springframework/web/bind/annotation/RestController;";
    private final Supplier<? extends ConfigurableApplicationContext> contextSupplier;

    /** Creates a policy backed by the current application context supplier. */
    public SpringPlainRestControllerEnhancedRedefinitionPolicy(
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
            || request.changedSourcePaths().size() != 1 || request.classChanges().size() != 1) {
            return false;
        }
        final Path source = request.changedSourcePaths().getFirst();
        if (!source.isAbsolute() || !source.equals(source.normalize()) || source.getFileName() == null
            || !source.getFileName().toString().endsWith(".java")) {
            return false;
        }
        final EnhancedRedefinitionRequest.ClassChange change = request.classChanges().getFirst();
        final String internalName = change.binaryName().replace('.', '/');
        final String simpleName = change.binaryName().substring(change.binaryName().lastIndexOf('.') + 1);
        final ClassShape previous = change.previousShape();
        final ClassShape current = change.currentShape();
        return source.equals(change.owningSource()) && change.topLevel() && simpleName.indexOf('$') < 0
            && source.getFileName().toString().equals(simpleName + ".java") && change.loadedClass().isPresent()
            && change.loadedClass().get().getName().equals(change.binaryName())
            && previous.internalName().equals(internalName) && current.internalName().equals(internalName)
            && ShapeComparator.compare(previous, current).equals(change.delta())
            && previous.classAnnotations().equals(List.of(REST_CONTROLLER_DESCRIPTOR))
            && current.classAnnotations().equals(List.of(REST_CONTROLLER_DESCRIPTOR))
            && SpringMvcMemberChanges.allows(previous, current, change.loadedClass().get());
    }

    private boolean allowsRuntime(final EnhancedRedefinitionRequest.ClassChange change) {
        final Class<?> loadedClass = change.loadedClass().orElseThrow();
        final RestController controller = loadedClass.getDeclaredAnnotation(RestController.class);
        if (controller == null || !controller.value().isEmpty()) {
            return false;
        }
        final ConfigurableApplicationContext context = contextSupplier.get();
        if (context == null || !context.isActive() || context.getParent() != null) {
            return false;
        }
        final ConfigurableListableBeanFactory beans = context.getBeanFactory();
        final Set<String> matchingNames = new HashSet<>(
            List.of(beans.getBeanNamesForType(loadedClass, true, false)));
        for (final String name : beans.getSingletonNames()) {
            final Object singleton = beans.getSingleton(name);
            if (singleton != null && AopUtils.getTargetClass(singleton) == loadedClass) {
                matchingNames.add(name);
            }
        }
        Object candidate = null;
        for (final String name : matchingNames) {
            final Object singleton = beans.getSingleton(name);
            if (singleton == null || beans.isFactoryBean(name) || singleton.getClass() != loadedClass
                || AopUtils.isAopProxy(singleton) || candidate != null) {
                return false;
            }
            candidate = singleton;
        }
        return candidate != null
            && (EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(change.previousShape(), change.currentShape())
                || SpringMvcRefreshHandler.supports(context));
    }

}
