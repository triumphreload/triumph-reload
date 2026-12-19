package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

class SpringPlainSingletonEnhancedRedefinitionPolicyTest {
    private static final String BINARY_NAME = PolicyTestService.class.getName();
    private static final String INTERNAL_NAME = BINARY_NAME.replace('.', '/');
    private static final Path SOURCE = Path.of("src/test/java/com/triumphinteractive/reload/spring/PolicyTestService.java")
        .toAbsolutePath().normalize();
    private static final String SERVICE = "Lorg/springframework/stereotype/Service;";
    private static final String COMPONENT = "Lorg/springframework/stereotype/Component;";
    private static final String REPOSITORY = "Lorg/springframework/stereotype/Repository;";
    private static final MemberShape FIELD = new MemberShape(
        "marker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of());
    private static final MemberShape METHOD = new MemberShape(
        "added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of());

    @Test
    void allowsExactAdditionAndRemovalForAlreadyCreatedPlainSingleton() {
        try (var context = contextWith("service", new PolicyTestService())) {
            assertTrue(policy(context).allows(request(baseShape(), changedShape(FIELD, METHOD))));
            assertTrue(policy(context).allows(request(changedShape(FIELD, METHOD), baseShape())));
        }
    }

    @Test
    void allowsOnlyPlainUnnamedComponentWithUniqueSingleton() {
        final String binary = PolicyTestComponent.class.getName();
        final String internal = binary.replace('.', '/');
        final Path source = SOURCE.resolveSibling("PolicyTestComponent.java");
        final var before = shape(internal, List.of(), List.of(), List.of(COMPONENT));
        final var after = shape(internal, List.of(FIELD), List.of(METHOD), List.of(COMPONENT));
        final var valid = request(source, source, true, binary, Optional.of(PolicyTestComponent.class), before, after);
        try (var context = contextWith("component", new PolicyTestComponent())) {
            assertTrue(policy(context).allows(valid));
            assertFalse(policy(context).allows(request(source, source, true, binary,
                Optional.of(PolicyTestComponent.class), before,
                shape(internal, List.of(FIELD), List.of(METHOD), List.of(REPOSITORY)))));
            assertFalse(policy(context).allows(request(source, source, true, binary,
                Optional.of(PolicyTestComponent.class),
                shape(internal, List.of(), List.of(), List.of(REPOSITORY)),
                shape(internal, List.of(FIELD), List.of(METHOD), List.of(REPOSITORY)))));
            assertFalse(policy(context).allows(request(source, source, true, binary,
                Optional.of(PolicyTestComponent.class),
                shape(internal, List.of(), List.of(), List.of(COMPONENT, SERVICE)), after)));
        }
        try (var ambiguous = new AnnotationConfigApplicationContext()) {
            ambiguous.getBeanFactory().registerSingleton("one", new PolicyTestComponent());
            ambiguous.getBeanFactory().registerSingleton("two", new PolicyTestComponent());
            ambiguous.refresh();
            assertFalse(policy(ambiguous).allows(valid));
        }
        try (var proxied = contextWith("proxy", new ProxyFactory(new PolicyTestComponent()).getProxy())) {
            assertFalse(policy(proxied).allows(valid));
        }
    }

    @Test
    void requestCanonicalConstructorsNormalizeSourceOwnership() {
        final Path relative = Path.of("src/../src/test/java/com/triumphinteractive/reload/spring/PolicyTestService.java");
        final EnhancedRedefinitionRequest request = request(relative, relative, true, BINARY_NAME,
            Optional.of(PolicyTestService.class), baseShape(), changedShape(FIELD, METHOD));

        assertTrue(request.changedSourcePaths().getFirst().isAbsolute());
        assertEquals(relative.toAbsolutePath().normalize(), request.changedSourcePaths().getFirst());
        assertEquals(relative.toAbsolutePath().normalize(), request.classChanges().getFirst().owningSource());
    }

    @Test
    void deniesWrongTierOwnershipNestedSecondaryAndSourceName() {
        try (var context = contextWith("service", new PolicyTestService())) {
            final var policy = policy(context);
            assertFalse(policy.allows(withTier(validRequest(), ReloadTier.IN_PLACE)));
            assertFalse(policy.allows(request(SOURCE, SOURCE.resolveSibling("Other.java"), true, BINARY_NAME,
                Optional.of(PolicyTestService.class), baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(policy.allows(request(SOURCE, SOURCE, false, BINARY_NAME,
                Optional.of(PolicyTestService.class), baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(policy.allows(request(SOURCE.resolveSibling("Different.java"), SOURCE.resolveSibling("Different.java"),
                true, BINARY_NAME, Optional.of(PolicyTestService.class), baseShape(), changedShape(FIELD, METHOD))));
            final var extra = validRequest().classChanges().getFirst();
            assertFalse(policy.allows(new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(SOURCE),
                List.of(extra, extra))));
            assertFalse(policy.allows(new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD,
                List.of(SOURCE, SOURCE.resolveSibling("Other.java")), List.of(extra))));
        }
    }

    @Test
    void deniesNameLoadingAndClassAnnotationMismatches() {
        try (var context = contextWith("service", new PolicyTestService())) {
            final var policy = policy(context);
            assertFalse(policy.allows(request(SOURCE, SOURCE, true, "com.triumphinteractive.reload.spring.Other",
                Optional.of(PolicyTestService.class), baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(policy.allows(request(SOURCE, SOURCE, true, BINARY_NAME, Optional.empty(),
                baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(policy.allows(request(shape(INTERNAL_NAME, List.of(), List.of(), List.of()),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(METHOD), List.of()))));
            final String explicit = SERVICE + "{value=str:5:named}";
            assertFalse(policy.allows(request(shape(INTERNAL_NAME, List.of(), List.of(), List.of(explicit)),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(METHOD), List.of(explicit)))));
            assertFalse(policy.allows(request(shape("other/Name", List.of(), List.of(), List.of(SERVICE)),
                changedShape(FIELD, METHOD))));
        }
    }

    @Test
    void allowsArbitraryUnannotatedMembersButDeniesAffectedAnnotationsAndClassShapeChanges() {
        try (var context = contextWith("service", new PolicyTestService())) {
            final var policy = policy(context);
            assertFalse(policy.allows(request(baseShape(), changedShape(
                new MemberShape("marker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of("Lexample/Marker;")), METHOD))));
            assertFalse(policy.allows(request(baseShape(), changedShape(FIELD,
                new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of("Lexample/Marker;"))))));
            assertTrue(policy.allows(request(baseShape(), changedShape(
                new MemberShape("marker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of(), List.of("signature")), METHOD))));
            assertTrue(policy.allows(request(baseShape(), changedShape(FIELD,
                new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of(), List.of("throws"))))));
            assertTrue(policy.allows(request(baseShape(), changedShape(
                new MemberShape("marker", "I", Opcodes.ACC_PRIVATE, List.of()), METHOD))));
            assertTrue(policy.allows(request(baseShape(), changedShape(FIELD,
                new MemberShape("<init>", "()V", Opcodes.ACC_PUBLIC, List.of())))));
            assertTrue(policy.allows(request(baseShape(), changedShape(FIELD,
                new MemberShape("added", "()V", Opcodes.ACC_PUBLIC, List.of())))));
            assertTrue(policy.allows(request(baseShape(), shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(SERVICE)))));
            assertTrue(policy.allows(request(shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(SERVICE)), baseShape())));
            assertTrue(policy.allows(request(baseShape(), shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(SERVICE)))));
            assertTrue(policy.allows(request(shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(SERVICE)), baseShape())));
            assertTrue(policy.allows(request(baseShape(), shape(INTERNAL_NAME,
                List.of(FIELD, new MemberShape("other", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of())),
                List.of(METHOD), List.of(SERVICE)))));
            assertTrue(policy.allows(request(shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(SERVICE)),
                shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(SERVICE)))));
            assertTrue(policy.allows(request(shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(SERVICE)),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(SERVICE)))));
            final ClassShape changedAccess = new ClassShape(INTERNAL_NAME, "java/lang/Object", List.of(),
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, List.of(FIELD), List.of(METHOD), List.of(SERVICE),
                "", List.of(), List.of(), List.of());
            assertFalse(policy.allows(request(baseShape(), changedAccess)));
            final ClassShape changedMetadata = new ClassShape(INTERNAL_NAME, "java/lang/Object", List.of(),
                Opcodes.ACC_PUBLIC, List.of(FIELD), List.of(METHOD), List.of(SERVICE),
                "", List.of(), List.of(), List.of(), List.of("signature"));
            assertFalse(policy.allows(request(baseShape(), changedMetadata)));
        }
    }

    @Test
    void deniesProxyLazyFactoryAmbiguousParentInactiveAndExceptionsWithoutEagerCreation() throws Exception {
        final ProxyFactory proxyFactory = new ProxyFactory(new PolicyTestService());
        try (var proxy = contextWith("service", proxyFactory.getProxy())) {
            assertFalse(policy(proxy).allows(validRequest()));
        }

        final AtomicInteger constructions = new AtomicInteger();
        try (var lazy = new AnnotationConfigApplicationContext()) {
            lazy.registerBean("service", PolicyTestService.class, () -> {
                constructions.incrementAndGet();
                return new PolicyTestService();
            }, definition -> definition.setLazyInit(true));
            lazy.refresh();
            assertFalse(policy(lazy).allows(validRequest()));
            assertEquals(0, constructions.get());
        }

        try (var factory = contextWith("service", new ServiceFactoryBean())) {
            assertFalse(policy(factory).allows(validRequest()));
        }
        try (var named = contextWith("namedService", new NamedPolicyTestService())) {
            final String binaryName = NamedPolicyTestService.class.getName();
            final String internalName = binaryName.replace('.', '/');
            final Path source = SOURCE.resolveSibling("NamedPolicyTestService.java");
            assertFalse(policy(named).allows(request(source, source, true, binaryName,
                Optional.of(NamedPolicyTestService.class),
                shape(internalName, List.of(), List.of(), List.of(SERVICE)),
                shape(internalName, List.of(FIELD), List.of(METHOD), List.of(SERVICE)))));
        }
        try (var ambiguous = new AnnotationConfigApplicationContext()) {
            ambiguous.getBeanFactory().registerSingleton("one", new PolicyTestService());
            ambiguous.getBeanFactory().registerSingleton("two", new PolicyTestService());
            ambiguous.refresh();
            assertFalse(policy(ambiguous).allows(validRequest()));
        }
        try (var parent = contextWith("parentService", new PolicyTestService());
             var child = new AnnotationConfigApplicationContext()) {
            child.setParent(parent);
            child.refresh();
            assertFalse(policy(child).allows(validRequest()));
        }
        final var inactive = contextWith("service", new PolicyTestService());
        inactive.close();
        assertFalse(policy(inactive).allows(validRequest()));
        assertFalse(new SpringPlainSingletonEnhancedRedefinitionPolicy(() -> {
            throw new IllegalStateException("boom");
        }).allows(validRequest()));
        assertFalse(new SpringPlainSingletonEnhancedRedefinitionPolicy(() -> null).allows(validRequest()));
    }

    private static SpringPlainSingletonEnhancedRedefinitionPolicy policy(AnnotationConfigApplicationContext context) {
        return new SpringPlainSingletonEnhancedRedefinitionPolicy(() -> context);
    }

    private static AnnotationConfigApplicationContext contextWith(String name, Object singleton) {
        final var context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton(name, singleton);
        context.refresh();
        return context;
    }

    private static EnhancedRedefinitionRequest validRequest() {
        return request(baseShape(), changedShape(FIELD, METHOD));
    }

    private static EnhancedRedefinitionRequest request(ClassShape previous, ClassShape current) {
        return request(SOURCE, SOURCE, true, BINARY_NAME, Optional.of(PolicyTestService.class), previous, current);
    }

    private static EnhancedRedefinitionRequest request(
        Path changedSource, Path owningSource, boolean topLevel, String binaryName, Optional<Class<?>> loaded,
        ClassShape previous, ClassShape current
    ) {
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(changedSource), List.of(
            new EnhancedRedefinitionRequest.ClassChange(binaryName, owningSource, topLevel, loaded, previous, current,
                ShapeComparator.compare(previous, current))));
    }

    private static EnhancedRedefinitionRequest withTier(EnhancedRedefinitionRequest request, ReloadTier tier) {
        return new EnhancedRedefinitionRequest(tier, request.changedSourcePaths(), request.classChanges());
    }

    private static ClassShape baseShape() {
        return shape(INTERNAL_NAME, List.of(), List.of(), List.of(SERVICE));
    }

    private static ClassShape changedShape(MemberShape field, MemberShape method) {
        return shape(INTERNAL_NAME, List.of(field), List.of(method), List.of(SERVICE));
    }

    private static ClassShape shape(
        String internalName, List<MemberShape> fields, List<MemberShape> methods, List<String> annotations
    ) {
        return new ClassShape(internalName, "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            fields, methods, annotations, "", List.of(), List.of(), List.of());
    }

    private static final class ServiceFactoryBean implements FactoryBean<PolicyTestService> {
        @Override
        public PolicyTestService getObject() {
            return new PolicyTestService();
        }

        @Override
        public Class<?> getObjectType() {
            return PolicyTestService.class;
        }
    }
}
