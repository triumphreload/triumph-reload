package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import groovy.lang.ExpandoMetaClass;
import groovy.lang.GroovySystem;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.support.GenericApplicationContext;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

class GrailsGormDataServiceEnhancedRedefinitionPolicyTest {
    private static final Path SOURCE = Path.of("grails-app/services/DataService.groovy").toAbsolutePath();
    private static final MemberShape FINDER = new MemberShape("findByName", "(Ljava/lang/String;)Ljava/lang/Object;",
        1025, List.of());
    private static final MemberShape GENERATED = new MemberShape("findByName", FINDER.descriptor(), 1,
        List.of("Lgrails/gorm/transactions/ReadOnly;", "Lorg/grails/datastore/gorm/services/Implemented;"));

    @Test
    void abandonedApprovalNeverInvalidatesAnEarlierFamily() {
        for (final String path : List.of("rollback", "rollback-unrelated", "publication", "unrelated", "denied")) {
            try (var context = context(new $DataServiceImplementation())) {
                final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
                final var handler = new GormDataServiceRefreshingHandler(policy,
                    sources -> PostRedefinitionOutcome.success(Duration.ZERO, "refreshed"));
                final var approved = request(false, false);
                assertTrue(policy.allows(approved));
                if (path.startsWith("rollback")) {
                    handler.afterRollback(List.of(SOURCE));
                } else if (path.equals("publication")) {
                    handler.afterPublication(List.of(SOURCE));
                } else if (path.equals("denied")) {
                    assertFalse(policy.allows(request(true, false)));
                }
                final var custom = new ExpandoMetaClass(DataService.class, false, true);
                custom.initialize();
                GroovySystem.getMetaClassRegistry().setMetaClass(DataService.class, custom);
                try {
                    handler.afterRedefinition(List.of(SOURCE),
                        Optional.of(path.endsWith("unrelated")
                            ? request(false, false) : approved),
                        List.of(DataService.class, $DataServiceImplementation.class));
                    assertSame(custom, GroovySystem.getMetaClassRegistry().getMetaClass(DataService.class), path);
                } finally {
                    GroovySystem.getMetaClassRegistry().removeMetaClass(DataService.class);
                }
            }
        }
    }

    @Test
    void abandonedApprovalDoesNotRetainOldContextBean() throws Exception {
        final var active = new AtomicReference<GenericApplicationContext>();
        final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(active::get);
        final WeakReference<Object> bean = approveAndCloseContext(policy, active);
        for (int attempt = 0; attempt < 100 && bean.get() != null; attempt++) {
            System.gc();
            Thread.sleep(10);
        }
        assertNull(bean.get(), "approval must not strongly retain a bean after context replacement");
        Reference.reachabilityFence(policy);
    }

    private static WeakReference<Object> approveAndCloseContext(
        final GrailsGormDataServiceEnhancedRedefinitionPolicy policy,
        final AtomicReference<GenericApplicationContext> active
    ) {
        final var bean = new $DataServiceImplementation();
        try (var context = context(bean)) {
            active.set(context);
            assertTrue(policy.allows(request(false, false)));
        }
        active.set(null);
        return new WeakReference<>(bean);
    }

    @Test
    void approvesCompletePairAndKeepsInjectedAndRegistryInstances() {
        final var bean = new $DataServiceImplementation();
        try (var context = context(bean)) {
            final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
            final var approved = request(false, false);
            assertTrue(policy.allows(approved));
            assertTrue(context.getBean("dataService") == bean);
            assertTrue(bean.getDatastore().getService(DataService.class) == bean);
            policy.refreshAfterRedefinition(Optional.of(approved),
                List.of(DataService.class, $DataServiceImplementation.class));
        }
    }

    @Test
    void consumesOnlyTheExactRequestWithTheRequiredMutations() {
        for (final String path : List.of("approved", "equal-request", "missing-root", "missing-implementation",
            "no-request", "legacy")) {
            try (var context = context(new $DataServiceImplementation())) {
                final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
                final var pair = request(false, false);
                final var approved = new EnhancedRedefinitionRequest(pair.classifiedTier(),
                    List.of(SOURCE, Path.of("grails-app/domain/Unchanged.groovy")), pair.classChanges());
                assertTrue(policy.allows(approved));
                final var custom = new ExpandoMetaClass(DataService.class, false, true);
                custom.initialize();
                GroovySystem.getMetaClassRegistry().setMetaClass(DataService.class, custom);
                try {
                    final var types = List.<Class<?>>of(DataService.class, $DataServiceImplementation.class);
                    if (path.equals("legacy")) {
                        new GormDataServiceRefreshingHandler(policy,
                            sources -> PostRedefinitionOutcome.success(Duration.ZERO, "refreshed"))
                            .afterRedefinition(List.of(SOURCE));
                    } else {
                        final var seen = path.equals("equal-request")
                            ? new EnhancedRedefinitionRequest(approved.classifiedTier(), approved.changedSourcePaths(),
                                approved.classChanges()) : approved;
                        policy.refreshAfterRedefinition(path.equals("no-request") ? Optional.empty() : Optional.of(seen),
                            path.equals("missing-root") ? List.of($DataServiceImplementation.class)
                                : path.equals("missing-implementation") ? List.of(DataService.class) : types);
                    }
                    if (path.equals("approved")) {
                        assertNotSame(custom, GroovySystem.getMetaClassRegistry().getMetaClass(DataService.class));
                        GroovySystem.getMetaClassRegistry().setMetaClass(DataService.class, custom);
                    } else {
                        assertSame(custom, GroovySystem.getMetaClassRegistry().getMetaClass(DataService.class), path);
                    }
                    policy.refreshAfterRedefinition(Optional.of(approved), types);
                    assertSame(custom, GroovySystem.getMetaClassRegistry().getMetaClass(DataService.class),
                        "Every callback must consume the approval, even on mismatch");
                } finally {
                    GroovySystem.getMetaClassRegistry().removeMetaClass(DataService.class);
                }
            }
        }
    }

    @Test
    void approvesGeneratedClosureAdditionsAndRemovalsButNotAnUnrelatedGeneratedClass() {
        try (var context = context(new $DataServiceImplementation())) {
            final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
            final var pair = request(false, false);
            final String impl = $DataServiceImplementation.class.getName().replace('.', '/');
            final var added = new ClassShape(impl + "$_findByName_closure7", "groovy/lang/Closure", List.of(), 1,
                List.of(), List.of(), List.of(), impl, List.of(), List.of(), List.of());
            final var removed = new ClassShape(impl + "$_findAllByStatus_closure6", "groovy/lang/Closure", List.of(), 1,
                List.of(), List.of(), List.of(), impl, List.of(), List.of(), List.of());
            assertTrue(policy.allows(new EnhancedRedefinitionRequest(pair.classifiedTier(), pair.changedSourcePaths(),
                pair.classChanges(), List.of(
                    new EnhancedRedefinitionRequest.GeneratedOutputChange(
                        added.internalName().replace('/', '.'), SOURCE, Optional.empty(), Optional.of(added)),
                    new EnhancedRedefinitionRequest.GeneratedOutputChange(
                        removed.internalName().replace('/', '.'), SOURCE, Optional.of(removed), Optional.empty())))));
            assertFalse(policy.allows(new EnhancedRedefinitionRequest(pair.classifiedTier(), pair.changedSourcePaths(),
                pair.classChanges(), List.of(new EnhancedRedefinitionRequest.GeneratedOutputChange(
                    "unrelated.Closure", SOURCE, Optional.empty(), Optional.of(added))))));
        }
    }

    @Test
    void removalFieldChangeAndIncompletePairMustRebuildBeforeMutation() {
        try (var context = context(new $DataServiceImplementation())) {
            final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
            assertFalse(policy.allows(request(true, false)));
            assertFalse(policy.allows(request(false, true)));
            final var pair = request(false, false);
            assertFalse(policy.allows(new EnhancedRedefinitionRequest(pair.classifiedTier(), pair.changedSourcePaths(),
                List.of(pair.classChanges().getFirst()))));
        }
    }

    @Test
    void classBasedProxyAndOpaqueJdkProxyMustRebuildRatherThanBypassAdvice() {
        final var target = new $DataServiceImplementation();
        for (final boolean classBased : List.of(true, false)) {
            final var factory = new ProxyFactory(target);
            factory.setProxyTargetClass(classBased);
            final Object proxy = factory.getProxy();
            try (var context = context(proxy)) {
                assertFalse(new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context)
                    .allows(request(false, false)));
            }
        }
    }

    @Test
    void ambiguousBeansAndStaleRegistryMustRebuild() {
        final var bean = new $DataServiceImplementation();
        try (var context = context(bean)) {
            final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
            context.getBeanFactory().registerSingleton("otherService", new $DataServiceImplementation());
            assertFalse(policy.allows(request(false, false)));
        }
        try (var context = context(bean)) {
            bean.datastore.registered = new Object();
            assertFalse(new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context)
                .allows(request(false, false)));
        }
    }

    @Test
    void springAdviceAnnotationsOnANewFinderOfAnUnproxiedServiceMustRebuild() {
        try (var context = context(new $DataServiceImplementation())) {
            final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
            final List<String> gorm = GENERATED.annotations();
            assertTrue(policy.allows(request(List.of("Lgrails/gorm/services/Query;{value=[from Data]}"),
                concat(gorm, "Lgroovy/transform/Generated;"))));
            for (final String advice : List.of("Lorg/springframework/cache/annotation/Cacheable;{value=[names]}",
                "Lorg/springframework/cache/annotation/CacheEvict;", "Lorg/springframework/scheduling/annotation/Async;",
                "Lorg/springframework/transaction/annotation/Transactional;",
                "Lorg/springframework/security/access/prepost/PreAuthorize;{value=hasRole('A')}",
                "Lgrails/plugin/cache/Cacheable;{value=[names]}")) {
                assertFalse(policy.allows(request(List.of(advice), gorm)), advice);
                assertFalse(policy.allows(request(List.of(), concat(gorm, advice))), advice);
            }
        }
    }

    @Test
    void nonSingletonFactoryBeanProductMustRebuild() {
        try (var context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("dataService",
                new org.springframework.beans.factory.FactoryBean<DataService>() {
                    @Override
                    public DataService getObject() { return new $DataServiceImplementation(); }

                    @Override
                    public Class<?> getObjectType() { return $DataServiceImplementation.class; }

                    @Override
                    public boolean isSingleton() { return false; }
                });
            context.refresh();
            assertTrue(context.getBeanFactory().containsSingleton("dataService"));
            assertFalse(context.getBeanFactory().isSingleton("dataService"));
            assertFalse(new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context)
                .allows(request(false, false)));
        }
    }

    private static List<String> concat(final List<String> values, final String value) {
        final var copy = new java.util.ArrayList<>(values);
        copy.add(value);
        return copy;
    }

    private static EnhancedRedefinitionRequest request(final List<String> rootAnnotations, final List<String> generated) {
        final MemberShape finder = new MemberShape(FINDER.name(), FINDER.descriptor(), FINDER.accessFlags(),
            rootAnnotations);
        final MemberShape implemented = new MemberShape(GENERATED.name(), GENERATED.descriptor(),
            GENERATED.accessFlags(), generated);
        final ClassShape rootOld = shape(DataService.class, List.of(), List.of());
        final ClassShape implOld = shape($DataServiceImplementation.class, List.of(), List.of());
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(SOURCE), List.of(
            change(DataService.class, rootOld, shape(DataService.class, List.of(), List.of(finder))),
            change($DataServiceImplementation.class, implOld,
                shape($DataServiceImplementation.class, List.of(), List.of(implemented)))));
    }

    private static GenericApplicationContext context(final Object bean) {
        final var context = new GenericApplicationContext();
        context.getBeanFactory().registerSingleton("dataService", bean);
        context.refresh();
        return context;
    }

    private static EnhancedRedefinitionRequest request(final boolean removal, final boolean field) {
        final ClassShape rootOld = shape(DataService.class, List.of(), List.of());
        final ClassShape rootNew = shape(DataService.class, List.of(), List.of(FINDER));
        final ClassShape implOld = shape($DataServiceImplementation.class, List.of(), List.of());
        final ClassShape implNew = shape($DataServiceImplementation.class,
            field ? List.of(new MemberShape("state", "I", 1, List.of())) : List.of(), List.of(GENERATED));
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(SOURCE), List.of(
            change(DataService.class, removal ? rootNew : rootOld, removal ? rootOld : rootNew),
            change($DataServiceImplementation.class, removal ? implNew : implOld, removal ? implOld : implNew)));
    }

    private static EnhancedRedefinitionRequest.ClassChange change(
        final Class<?> type, final ClassShape previous, final ClassShape current
    ) {
        return new EnhancedRedefinitionRequest.ClassChange(type.getName(), SOURCE, type == DataService.class,
            Optional.of(type), previous, current, ShapeComparator.compare(previous, current));
    }

    private static ClassShape shape(final Class<?> type, final List<MemberShape> fields, final List<MemberShape> methods) {
        return new ClassShape(type.getName().replace('.', '/'), type.getSuperclass().getName().replace('.', '/'),
            List.of(), type.getModifiers(), fields, methods, List.of("Lgrails/gorm/services/Service;"), "",
            List.of(), List.of(), List.of());
    }

    public static class Registry {
        Object registered;

        public Object getService(final Class<?> type) {
            return registered;
        }
    }
}

abstract class DataService implements Runnable { }

class $DataServiceImplementation extends DataService {
    final GrailsGormDataServiceEnhancedRedefinitionPolicyTest.Registry datastore =
        new GrailsGormDataServiceEnhancedRedefinitionPolicyTest.Registry();

    $DataServiceImplementation() {
        datastore.registered = this;
    }

    public GrailsGormDataServiceEnhancedRedefinitionPolicyTest.Registry getDatastore() {
        return datastore;
    }

    public Object getTransactionManager() {
        return this;
    }

    public void run() { }
}
