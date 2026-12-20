package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.RestController;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.EnhancedMemberChangeValidator;

/**
 * Approves member-only enhanced redefinition for a live plain Grails Java REST controller.
 */
public final class GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy implements EnhancedRedefinitionPolicy {
    private static final String REST_CONTROLLER = "Lorg/springframework/web/bind/annotation/RestController;";
    private final Supplier<? extends ConfigurableApplicationContext> contextSupplier;

    /** Creates a fail-closed policy over the currently active application context. */
    public GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(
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

    static boolean allowsRequest(final EnhancedRedefinitionRequest request) {
        if (request.classifiedTier() != ReloadTier.CONTEXT_REBUILD || request.statelessGormFinder()
            || !request.generatedOutputChanges().isEmpty() || request.changedSourcePaths().size() != 1
            || request.classChanges().size() != 1) {
            return false;
        }
        final Path source = request.changedSourcePaths().getFirst();
        if (!source.isAbsolute() || !source.equals(source.normalize()) || source.getFileName() == null
            || !source.getFileName().toString().endsWith(".java")
            || ArtefactClassifier.classify(source) != GrailsArtefactType.CONTROLLER) {
            return false;
        }
        final EnhancedRedefinitionRequest.ClassChange change = request.classChanges().getFirst();
        if (!change.topLevel() || !source.equals(change.owningSource()) || change.loadedClass().isEmpty()) {
            return false;
        }
        final Class<?> loadedClass = change.loadedClass().get();
        if (loadedClass.isAnnotation() || loadedClass.isEnum() || loadedClass.isInterface() || loadedClass.isRecord()
            || loadedClass.isSynthetic() || groovy.lang.GroovyObject.class.isAssignableFrom(loadedClass)) {
            return false;
        }
        final String internalName = change.binaryName().replace('.', '/');
        final ClassShape previous = change.previousShape();
        final ClassShape current = change.currentShape();
        return source.getFileName().toString().equals(loadedClass.getSimpleName() + ".java")
            && loadedClass.getName().equals(change.binaryName()) && previous.internalName().equals(internalName)
            && current.internalName().equals(internalName) && previous.classAnnotations().equals(List.of(REST_CONTROLLER))
            && current.classAnnotations().equals(List.of(REST_CONTROLLER))
            && ShapeComparator.compare(previous, current).equals(change.delta())
            && EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(previous, current);
    }

    private boolean allowsRuntime(final EnhancedRedefinitionRequest.ClassChange change) {
        final Class<?> loadedClass = change.loadedClass().orElseThrow();
        final RestController annotation = loadedClass.getDeclaredAnnotation(RestController.class);
        if (annotation == null || !annotation.value().isEmpty()) {
            return false;
        }
        final ConfigurableApplicationContext context = contextSupplier.get();
        return context != null && context.isActive()
            && ControllerRefreshEvidence.hasUniquePlainJavaTarget(context.getBeanFactory(), loadedClass);
    }
}
