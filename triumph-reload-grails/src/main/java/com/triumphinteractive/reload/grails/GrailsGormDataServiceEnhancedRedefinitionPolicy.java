package com.triumphinteractive.reload.grails;

import java.lang.reflect.Modifier;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

/** Approves additive GORM AST service methods as one generated family, never as separate classes. */
public final class GrailsGormDataServiceEnhancedRedefinitionPolicy implements EnhancedRedefinitionPolicy {
    private static final String SERVICE = "Lgrails/gorm/services/Service;";
    private static final String IMPLEMENTED = "Lorg/grails/datastore/gorm/services/Implemented;";
    private static final String GENERATED = "Lgroovy/transform/Generated;";
    private final Supplier<? extends ConfigurableApplicationContext> contextSupplier;
    private Set<Class<?>> approvedMutationTypes = Set.of();
    private List<Class<?>> approvedDispatchTypes = List.of();
    private List<WeakReference<Object>> approvedInstances = List.of();
    private EnhancedRedefinitionRequest approvedRequest;

    /** Creates a pre-mutation policy over the active context. */
    public GrailsGormDataServiceEnhancedRedefinitionPolicy(
        final Supplier<? extends ConfigurableApplicationContext> contextSupplier
    ) {
        this.contextSupplier = Objects.requireNonNull(contextSupplier, "contextSupplier");
    }

    @Override
    public boolean allows(final EnhancedRedefinitionRequest request) {
        clearApproval();
        try {
            return request != null && approve(request);
        } catch (final ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private boolean approve(final EnhancedRedefinitionRequest request) throws ReflectiveOperationException {
        if (request.classifiedTier() != ReloadTier.CONTEXT_REBUILD) {
            return false;
        }
        final var roots = request.classChanges().stream().filter(change -> change.topLevel()
            && change.delta().structural() && hasAnnotation(change.currentShape().classAnnotations(), SERVICE)).toList();
        if (roots.size() != 1) {
            return false;
        }
        final var root = roots.getFirst();
        final Path source = root.owningSource();
        final Class<?> service = root.loadedClass().orElseThrow();
        if (!source.getFileName().toString().equals(service.getSimpleName() + ".groovy")
            || ArtefactClassifier.classify(source) != GrailsArtefactType.SERVICE
            || !Modifier.isAbstract(service.getModifiers()) || service.isInterface()
            || !additiveMethods(root.previousShape(), root.currentShape(), false)) {
            return false;
        }
        final String implementationName = service.getPackageName() + ".$" + service.getSimpleName() + "Implementation";
        final var implementations = request.classChanges().stream()
            .filter(change -> change.binaryName().equals(implementationName)).toList();
        if (implementations.size() != 1) {
            return false;
        }
        final var implementation = implementations.getFirst();
        final Class<?> implementationType = implementation.loadedClass().orElseThrow();
        if (implementationType.getSuperclass() != service || !source.equals(implementation.owningSource())
            || !implementation.currentShape().superName().equals(root.currentShape().internalName())
            || !hasAnnotation(implementation.currentShape().classAnnotations(), SERVICE)
            || !additiveMethods(implementation.previousShape(), implementation.currentShape(), true)) {
            return false;
        }
        final List<MemberShape> added = additions(root.previousShape(), root.currentShape());
        // An unproxied service has no advice chain, so Spring-advised annotations on a new finder
        // (@Cacheable, Spring @Transactional, @Async, @PreAuthorize, ...) would silently not apply.
        if (!additions(implementation.previousShape(), implementation.currentShape()).stream()
            .allMatch(GrailsGormDataServiceEnhancedRedefinitionPolicy::gormAnnotationsOnly)) {
            return false;
        }
        if (added.isEmpty() || added.stream().anyMatch(method -> !gormAnnotationsOnly(method)
            || !Modifier.isPublic(method.accessFlags())
            || !Modifier.isAbstract(method.accessFlags())
            || implementation.currentShape().methods().stream().noneMatch(candidate ->
                candidate.name().equals(method.name()) && candidate.descriptor().equals(method.descriptor())
                    && Modifier.isPublic(candidate.accessFlags()) && !Modifier.isAbstract(candidate.accessFlags())
                    && hasAnnotation(candidate.annotations(), IMPLEMENTED)
                    && (hasAnnotation(candidate.annotations(), "Lgrails/gorm/transactions/ReadOnly;")
                        || hasAnnotation(candidate.annotations(), "Lgrails/gorm/transactions/Transactional;"))))) {
            return false;
        }
        final Set<String> names = new HashSet<>();
        final List<Class<?>> types = new ArrayList<>();
        for (final var change : request.classChanges()) {
            if (!names.add(change.binaryName()) || !ShapeComparator.compare(
                change.previousShape(), change.currentShape()).equals(change.delta())) {
                return false;
            }
            if (change.owningSource().equals(source)) {
                if (!change.binaryName().equals(service.getName()) && !change.binaryName().equals(implementationName)
                    && (!closure(change.currentShape(), implementationName)
                        || change.delta().structural())) {
                    return false;
                }
                if (!change.currentShape().internalName().replace('/', '.').equals(change.binaryName())
                    || change.loadedClass().filter(type -> !type.getName().equals(change.binaryName())).isPresent()) {
                    return false;
                }
                change.loadedClass().ifPresent(types::add);
            } else if (change.delta().structural()) {
                return false;
            }
        }
        for (final var output : request.generatedOutputChanges()) {
            final ClassShape shape = output.currentShape().orElseGet(output.previousShape()::orElseThrow);
            if (!source.equals(output.owningSource()) || !names.add(output.binaryName())
                || !shape.internalName().replace('/', '.').equals(output.binaryName())
                || !closure(shape, implementationName)) {
                return false;
            }
        }
        final ConfigurableApplicationContext context = contextSupplier.get();
        if (context == null || !context.isActive()) {
            return false;
        }
        final List<Object> instances = new ArrayList<>();
        BeanFactory factory = context.getBeanFactory();
        while (factory instanceof ConfigurableListableBeanFactory beans) {
            for (final String name : beans.getBeanNamesForType(service, true, false)) {
                if (!beans.containsSingleton(name) || !beans.isSingleton(name)) {
                    return false;
                }
                if (request.statelessGormFinder() && beans.containsBeanDefinition(name)) {
                    final var definition = beans.getMergedBeanDefinition(name);
                    if (definition.getInitMethodName() != null || definition.getDestroyMethodName() != null) {
                        return false;
                    }
                }
                final Object bean = beans.getBean(name);
                if (AopUtils.isAopProxy(bean) || bean.getClass() != implementationType) {
                    // A new inherited CGLIB method bypasses the old callback table and can run on
                    // an uninitialised proxy receiver. Recreating it cannot repair opaque dependents.
                    return false;
                }
                if (instances.stream().noneMatch(instance -> instance == bean)) {
                    instances.add(bean);
                }
            }
            factory = beans instanceof HierarchicalBeanFactory hierarchy ? hierarchy.getParentBeanFactory() : null;
        }
        if (instances.size() != 1) {
            return false;
        }
        final Object bean = instances.getFirst();
        final Object datastore = implementationType.getMethod("getDatastore").invoke(bean);
        final Object transactionManager = implementationType.getMethod("getTransactionManager").invoke(bean);
        if (datastore == null || transactionManager == null) {
            return false;
        }
        final Object registered = datastore.getClass().getMethod("getService", Class.class).invoke(datastore, service);
        if (registered == null || registered.getClass() != implementationType || AopUtils.isAopProxy(registered)) {
            return false;
        }
        instances.add(registered);
        if (!GroovyDispatchCacheInvalidator.canInvalidate(types, instances)) {
            return false;
        }
        approvedMutationTypes = Set.of(service, implementationType);
        approvedDispatchTypes = List.copyOf(types);
        approvedInstances = instances.stream().map(WeakReference::new).toList();
        approvedRequest = request;
        return true;
    }

    /** Clears generated-class dispatch state after the engine's atomic JVM redefine. */
    public void refreshAfterRedefinition(
        final Optional<EnhancedRedefinitionRequest> request,
        final List<Class<?>> redefinedClasses
    ) {
        if (!tryRefreshAfterRedefinition(request, redefinedClasses)) {
            throw new IllegalStateException("Redefined classes did not match the approved GORM service family");
        }
    }

    /**
     * Clears generated-class dispatch state and returns {@code false} when a stateless finder's
     * redefined classes do not match the approved service family (allowing callers to fail upward
     * to a context rebuild instead of forcing an unrecoverable JVM restart).
     */
    boolean tryRefreshAfterRedefinition(
        final Optional<EnhancedRedefinitionRequest> request,
        final List<Class<?>> redefinedClasses
    ) {
        final List<Class<?>> types = approvedDispatchTypes;
        final List<Object> instances = approvedInstances.stream().map(WeakReference::get)
            .filter(Objects::nonNull).toList();
        final boolean matches = approvedRequest != null && request.orElse(null) == approvedRequest
            && !approvedMutationTypes.isEmpty() && redefinedClasses.containsAll(approvedMutationTypes);
        clearApproval();
        if (request.isPresent() && request.orElseThrow().statelessGormFinder()
            && (!matches || !Set.copyOf(types).containsAll(redefinedClasses))) {
            return false;
        }
        if (matches) {
            GroovyDispatchCacheInvalidator.invalidate(types, instances);
        }
        return true;
    }

    /** Discards a pre-mutation approval when no JVM redefinition consumes it. */
    public void clearApproval() {
        approvedMutationTypes = Set.of();
        approvedDispatchTypes = List.of();
        approvedInstances = List.of();
        approvedRequest = null;
    }

    private static boolean closure(final ClassShape shape, final String implementationName) {
        return shape.internalName().replace('/', '.').startsWith(implementationName + "$_")
            && shape.superName().equals("groovy/lang/Closure")
            && shape.nestHost().replace('/', '.').equals(implementationName);
    }

    private static boolean gormAnnotationsOnly(final MemberShape method) {
        return method.annotations().stream().allMatch(annotation -> annotation.startsWith("Lgrails/gorm/")
            || annotation.startsWith("Lorg/grails/datastore/gorm/") || hasAnnotation(List.of(annotation), GENERATED));
    }

    private static boolean hasAnnotation(final List<String> annotations, final String descriptor) {
        return annotations.stream().anyMatch(annotation -> annotation.equals(descriptor)
            || annotation.startsWith(descriptor + "{"));
    }

    private static List<MemberShape> additions(final ClassShape previous, final ClassShape current) {
        return current.methods().stream().filter(method -> !previous.methods().contains(method)).toList();
    }

    private static boolean additiveMethods(final ClassShape previous, final ClassShape current, final boolean generated) {
        return previous.internalName().equals(current.internalName())
            && previous.superName().equals(current.superName()) && previous.interfaces().equals(current.interfaces())
            && previous.accessFlags() == current.accessFlags()
            && previous.classAnnotations().equals(current.classAnnotations())
            && previous.fields().equals(current.fields()) && current.methods().containsAll(previous.methods())
            && previous.nestHost().equals(current.nestHost())
            && previous.permittedSubclasses().equals(current.permittedSubclasses())
            && previous.recordComponents().equals(current.recordComponents())
            && metadata(previous, generated).equals(metadata(current, generated))
            && (generated || previous.nestMembers().equals(current.nestMembers()))
            && additions(previous, current).stream().noneMatch(method -> method.name().startsWith("<")
                || Modifier.isStatic(method.accessFlags()));
    }

    private static List<String> metadata(final ClassShape shape, final boolean generated) {
        return shape.declarationMetadata().stream()
            .filter(value -> !generated || !value.startsWith("inner#")).toList();
    }
}
