package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.stereotype.Service;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

class GrailsPlainJavaServiceEnhancedRedefinitionPolicyTest {
    private static final String SERVICE = "Lorg/springframework/stereotype/Service;";
    private static final MemberShape CONSTRUCTOR = member("<init>", "()V", 1);
    private static final MemberShape EXISTING_METHOD = member("message", "()Ljava/lang/String;", 1);
    private static final MemberShape FIELD = member("addedField", "Ljava/lang/String;", 2);
    private static final MemberShape METHOD = member("addedMethod", "()Ljava/lang/String;", 1);

    @Test
    void allowsOnlyTheProvenAdditionAndRemovalPair() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            assertTrue(policy(context).allows(validRequest(false)));
            assertTrue(policy(context).allows(validRequest(true)));
        }
    }

    @Test
    void allowsOneProvenFieldOrMethodInOneDirectionOnly() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            final var current = policy(context);
            final ClassShape base = baseShape(PlainService.class);
            final ClassShape fieldOnly = shape(PlainService.class, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD), List.of(SERVICE));
            final ClassShape methodOnly = shape(PlainService.class, List.of(), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE));
            assertTrue(current.allows(request(PlainService.class, base, fieldOnly)));
            assertTrue(current.allows(request(PlainService.class, fieldOnly, base)));
            assertTrue(current.allows(request(PlainService.class, base, methodOnly)));
            assertTrue(current.allows(request(PlainService.class, methodOnly, base)));
            assertTrue(current.allows(request(PlainService.class, fieldOnly, methodOnly)));
            assertTrue(current.allows(request(PlainService.class, methodOnly, fieldOnly)));
        }
    }

    @Test
    void requiresExactRequestSourceOwnershipAndTopLevelIdentity() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            final EnhancedRedefinitionRequest valid = validRequest(false);
            assertFalse(policy(context).allows(copy(valid, ReloadTier.IN_PLACE, valid.changedSourcePaths(), valid.classChanges())));
            assertFalse(policy(context).allows(copy(valid, valid.classifiedTier(),
                List.of(source("PlainService.java"), source("OtherService.java")), valid.classChanges())));
            assertFalse(policy(context).allows(copy(valid, valid.classifiedTier(), valid.changedSourcePaths(),
                List.of(valid.classChanges().getFirst(), valid.classChanges().getFirst()))));
            assertFalse(policy(context).allows(withChange(valid, change("OtherService", source("PlainService.java"), true,
                Optional.of(PlainService.class), baseShape(PlainService.class), changedShape(PlainService.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainService.class.getName(), source("Other.java"), true,
                Optional.of(PlainService.class), baseShape(PlainService.class), changedShape(PlainService.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainService.class.getName(), source("PlainService.java"), false,
                Optional.of(PlainService.class), baseShape(PlainService.class), changedShape(PlainService.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainService.class.getName() + "$Nested",
                source("PlainService.java"), true, Optional.of(PlainService.class), baseShape(PlainService.class),
                changedShape(PlainService.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainService.class.getName(), source("PlainService.java"), true,
                Optional.empty(), baseShape(PlainService.class), changedShape(PlainService.class)))));
        }
    }

    @Test
    void requiresExactDirectServiceAnnotationInBytecodeAndAtRuntime() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            assertFalse(policy(context).allows(request(UnannotatedService.class,
                shape(UnannotatedService.class, List.of(), List.of(CONSTRUCTOR, EXISTING_METHOD), List.of()),
                shape(UnannotatedService.class, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of()))));
            assertFalse(policy(context).allows(request(NamedService.class,
                shape(NamedService.class, List.of(), List.of(CONSTRUCTOR, EXISTING_METHOD), List.of(SERVICE)),
                shape(NamedService.class, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE)))));
            assertFalse(policy(context).allows(request(PlainService.class,
                shape(PlainService.class, List.of(), List.of(CONSTRUCTOR, EXISTING_METHOD), List.of(SERVICE, "Ldemo/Other;")),
                shape(PlainService.class, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE, "Ldemo/Other;")))));
            assertFalse(policy(context).allows(request(PlainService.class,
                shape(PlainService.class, List.of(), List.of(CONSTRUCTOR, EXISTING_METHOD), List.of(SERVICE + "{value=str:1:x}")),
                shape(PlainService.class, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE + "{value=str:1:x}")))));
        }
        assertEquals("", PlainService.class.getDeclaredAnnotation(Service.class).value());
    }

    @Test
    void allowsArbitraryUnannotatedMembersButRejectsAffectedAnnotationsAndNonMemberShape() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            for (final MemberShape field : List.of(member("f", "Ljava/lang/String;", 1),
                member("f", "Ljava/lang/String;", 10), annotated("f", "Ljava/lang/String;", 2),
                new MemberShape("f", "Ljava/lang/String;", 2, List.of(), List.of("signature")))) {
                assertEquals(field.annotations().isEmpty(), policy(context).allows(request(PlainService.class, baseShape(PlainService.class),
                    shape(PlainService.class, List.of(field), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE)))));
            }
            for (final MemberShape method : List.of(member("m", "()V", 9), member("m", "()V", 1025),
                annotated("m", "()V", 1), member("<init>", "(I)V", 1),
                new MemberShape("m", "()Ljava/lang/String;", 1, List.of(), List.of("throws")))) {
                assertEquals(method.annotations().isEmpty(), policy(context).allows(request(PlainService.class, baseShape(PlainService.class),
                    shape(PlainService.class, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, method), List.of(SERVICE)))));
            }
            final ClassShape changedAccess = new ClassShape(PlainService.class.getName().replace('.', '/'), "java/lang/Object",
                List.of(), 17, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE), "",
                List.of(), List.of(), List.of());
            assertFalse(policy(context).allows(request(PlainService.class, baseShape(PlainService.class), changedAccess)));
            final ClassShape changedMetadata = new ClassShape(PlainService.class.getName().replace('.', '/'),
                "java/lang/Object", List.of(), 1, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD),
                List.of(SERVICE), "", List.of(), List.of(), List.of(), List.of("signature"));
            assertFalse(policy(context).allows(request(PlainService.class, baseShape(PlainService.class), changedMetadata)));
            assertTrue(policy(context).allows(request(PlainService.class, baseShape(PlainService.class),
                shape(PlainService.class, List.of(FIELD, member("extra", "I", 2)),
                    List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE)))));
        }
    }

    @Test
    void allowsPrimitiveFieldDescriptor() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            assertTrue(policy(context).allows(request(PlainService.class, baseShape(PlainService.class),
                shape(PlainService.class, List.of(member("f", "I", 2)),
                    List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE)))));
        }
    }

    @Test
    void allowsPrimitiveReturningMethodDescriptor() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            assertTrue(policy(context).allows(request(PlainService.class, baseShape(PlainService.class),
                shape(PlainService.class, List.of(FIELD),
                    List.of(CONSTRUCTOR, EXISTING_METHOD, member("m", "()I", 1)), List.of(SERVICE)))));
        }
    }

    @Test
    void scansFreshContextAndParentsByIdentityWithoutInstantiationOrFallback() {
        final AtomicInteger constructions = new AtomicInteger();
        try (GenericApplicationContext lazy = new GenericApplicationContext()) {
            lazy.registerBean(PlainService.class, () -> { constructions.incrementAndGet(); return new PlainService(); },
                definition -> definition.setLazyInit(true));
            lazy.refresh();
            assertFalse(policy(lazy).allows(validRequest(false)));
            assertEquals(0, constructions.get());
        }
        try (GenericApplicationContext parent = contextWithSingleton("parentService", new PlainService());
             GenericApplicationContext child = new GenericApplicationContext(parent)) {
            child.refresh();
            assertTrue(policy(child).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = contextWithSingleton("plainService", new EqualService())) {
            assertFalse(policy(context).allows(validRequest(false)));
        }
        final EqualService first = new EqualService();
        final EqualService second = new EqualService();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("one", first);
            context.getBeanFactory().registerSingleton("two", second);
            context.refresh();
            assertFalse(policy(context).allows(request(EqualService.class, baseShape(EqualService.class), changedShape(EqualService.class))));
        }
        try (GenericApplicationContext approved = contextWithSingleton("plainService", new PlainService());
              GenericApplicationContext replacement = contextWithSingleton("replacementService", new PlainService());
              GenericApplicationContext empty = new GenericApplicationContext()) {
            empty.refresh();
            final AtomicReference<GenericApplicationContext> current = new AtomicReference<>(approved);
            final GrailsPlainJavaServiceEnhancedRedefinitionPolicy switchingPolicy =
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(current::get);
            for (int cycle = 0; cycle < 3; cycle++) {
                final Object singleton = current.get().getBeanFactory().getSingleton(
                    current.get() == approved ? "plainService" : "replacementService");
                assertTrue(switchingPolicy.allows(validRequest(false)));
                assertTrue(switchingPolicy.allows(validRequest(true)));
                assertTrue(singleton == current.get().getBeanFactory().getSingleton(
                    current.get() == approved ? "plainService" : "replacementService"));
                current.set(current.get() == approved ? replacement : approved);
            }
            current.set(empty);
            assertFalse(switchingPolicy.allows(validRequest(false)));
        }
    }

    @Test
    void rejectsProxyFactoryAmbiguityInactiveClassMismatchAndExceptions() {
        final ProxyFactory proxyFactory = new ProxyFactory(new PlainService());
        try (GenericApplicationContext context = contextWithSingleton("plainService", proxyFactory.getProxy())) {
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = contextWithSingleton("factory", new ServiceFactory())) {
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("factory", ServiceFactory.class);
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("one", new PlainService());
            context.getBeanFactory().registerSingleton("two", new PlainService());
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        final PlainService duplicate = new PlainService();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("one", duplicate);
            context.getBeanFactory().registerSingleton("two", duplicate);
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        final GenericApplicationContext inactive = contextWithSingleton("plainService", new PlainService());
        inactive.close();
        assertFalse(policy(inactive).allows(validRequest(false)));
        assertFalse(new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> { throw new IllegalStateException("boom"); })
            .allows(validRequest(false)));
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            final EnhancedRedefinitionRequest valid = validRequest(false);
            assertFalse(policy(context).allows(withChange(valid, change(String.class.getName(), source("String.java"), true,
                Optional.of(PlainService.class), baseShape(PlainService.class), changedShape(PlainService.class)))));
        }
    }

    @Test
    void rejectsEveryOtherArtefactLocation() {
        try (GenericApplicationContext context = contextWithSingleton("plainService", new PlainService())) {
            for (final Path path : List.of(Path.of("grails-app/controllers/demo/PlainService.java"),
                Path.of("grails-app/domain/demo/PlainService.java"), Path.of("grails-app/taglib/demo/PlainService.java"),
                Path.of("grails-app/controllers/demo/AuthInterceptor.java"),
                Path.of("grails-app/controllers/UrlMappings.java"),
                Path.of("grails-app/commands/demo/PlainService.java"), Path.of("grails-app/conf/application.groovy"),
                Path.of("src/main/resources/application.yml"), Path.of("grails-app/views/demo/plain.gsp"),
                Path.of("src/main/java/demo/PlainService.java"),
                Path.of("grails-app/services/demo/PlainService.groovy"))) {
                assertFalse(policy(context).allows(withSource(validRequest(false), path)), path.toString());
            }
        }
    }

    private static GrailsPlainJavaServiceEnhancedRedefinitionPolicy policy(final GenericApplicationContext context) {
        return new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context);
    }

    private static GenericApplicationContext contextWithSingleton(final String name, final Object singleton) {
        final GenericApplicationContext context = new GenericApplicationContext();
        context.getBeanFactory().registerSingleton(name, singleton);
        context.refresh();
        return context;
    }

    private static EnhancedRedefinitionRequest validRequest(final boolean removal) {
        return removal ? request(PlainService.class, changedShape(PlainService.class), baseShape(PlainService.class))
            : request(PlainService.class, baseShape(PlainService.class), changedShape(PlainService.class));
    }

    private static EnhancedRedefinitionRequest request(final Class<?> type, final ClassShape previous, final ClassShape current) {
        final Path source = source(type.getSimpleName() + ".java");
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(source),
            List.of(change(type.getName(), source, true, Optional.of(type), previous, current)));
    }

    private static EnhancedRedefinitionRequest.ClassChange change(final String name, final Path owner, final boolean topLevel,
        final Optional<Class<?>> loaded, final ClassShape previous, final ClassShape current) {
        return new EnhancedRedefinitionRequest.ClassChange(name, owner, topLevel, loaded, previous, current,
            ShapeComparator.compare(previous, current));
    }

    private static EnhancedRedefinitionRequest copy(final EnhancedRedefinitionRequest request, final ReloadTier tier,
        final List<Path> sources, final List<EnhancedRedefinitionRequest.ClassChange> changes) {
        return new EnhancedRedefinitionRequest(tier, sources, changes);
    }

    private static EnhancedRedefinitionRequest withChange(final EnhancedRedefinitionRequest request,
        final EnhancedRedefinitionRequest.ClassChange change) {
        return copy(request, request.classifiedTier(), request.changedSourcePaths(), List.of(change));
    }

    private static EnhancedRedefinitionRequest withSource(final EnhancedRedefinitionRequest request, final Path path) {
        final Path source = path.toAbsolutePath().normalize();
        final var old = request.classChanges().getFirst();
        return new EnhancedRedefinitionRequest(request.classifiedTier(), List.of(source), List.of(change(old.binaryName(),
            source, old.topLevel(), old.loadedClass(), old.previousShape(), old.currentShape())));
    }

    private static ClassShape baseShape(final Class<?> type) {
        return shape(type, List.of(), List.of(CONSTRUCTOR, EXISTING_METHOD), List.of(SERVICE));
    }

    private static ClassShape changedShape(final Class<?> type) {
        return shape(type, List.of(FIELD), List.of(CONSTRUCTOR, EXISTING_METHOD, METHOD), List.of(SERVICE));
    }

    private static ClassShape shape(final Class<?> type, final List<MemberShape> fields,
        final List<MemberShape> methods, final List<String> annotations) {
        return new ClassShape(type.getName().replace('.', '/'), "java/lang/Object", List.of(), 1, fields, methods,
            annotations, "", List.of(), List.of(), List.of());
    }

    private static MemberShape member(final String name, final String descriptor, final int access) {
        return new MemberShape(name, descriptor, access, List.of());
    }

    private static MemberShape annotated(final String name, final String descriptor, final int access) {
        return new MemberShape(name, descriptor, access, List.of("Ldemo/Member;"));
    }

    private static Path source(final String fileName) {
        return Path.of("grails-app/services/com/triumphinteractive/reload/grails", fileName).toAbsolutePath().normalize();
    }

    @Service
    static class PlainService { }

    @Service("named")
    static class NamedService { }

    static class UnannotatedService { }

    @Service
    static final class EqualService {
        @Override public boolean equals(final Object ignored) { return true; }
        @Override public int hashCode() { return 1; }
    }

    static final class ServiceFactory implements FactoryBean<PlainService> {
        @Override public PlainService getObject() { return new PlainService(); }
        @Override public Class<?> getObjectType() { return PlainService.class; }
    }
}
