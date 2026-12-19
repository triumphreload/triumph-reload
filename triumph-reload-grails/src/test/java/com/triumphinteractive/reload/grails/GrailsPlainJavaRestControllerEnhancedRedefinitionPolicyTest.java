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
import org.springframework.web.bind.annotation.RestController;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

class GrailsPlainJavaRestControllerEnhancedRedefinitionPolicyTest {
    private static final String REST_CONTROLLER = "Lorg/springframework/web/bind/annotation/RestController;";
    private static final MemberShape FIELD = member("marker", "Ljava/lang/String;", 2);
    private static final MemberShape METHOD = member("added", "()Ljava/lang/String;", 1);

    @Test
    void allowsExactAdditionAndRemovalForPlainJavaControllerArtefact() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            assertTrue(policy(context).allows(validRequest(false)));
            assertTrue(policy(context).allows(validRequest(true)));
        }
    }

    @Test
    void allowsProvenPairWhenCompilerRenamesSyntheticLambdas() {
        final MemberShape previousLambda = member("lambda$command$1",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x100A);
        final MemberShape currentLambda = member("lambda$command$0",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x100A);
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(previousLambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, currentLambda), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, currentLambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(), List.of(previousLambda), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(previousLambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(), List.of(currentLambda), List.of(REST_CONTROLLER)))));
        }
    }

    @Test
    void allowsArbitraryUnannotatedSyntheticMemberChanges() {
        final MemberShape lambda = member("lambda$command$1",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x100A);
        final MemberShape renamedLambda = member("lambda$command$0",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x100A);
        final MemberShape extraLambda = member("lambda$other$0",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x100A);
        final MemberShape changedDescriptor = member("lambda$command$0", "()Z", 0x100A);
        final MemberShape changedAccess = member("lambda$command$0",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x1009);
        final MemberShape changedMetadata = new MemberShape("lambda$command$0",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x100A, List.of(), List.of("signature"));
        final MemberShape bridge = member("command",
            "(Lorg/apache/grails/core/cli/ApplicationCommand;)Z", 0x1041);
        final MemberShape syntheticField = member("val$captured", "Ljava/lang/Object;", 0x1012);
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, renamedLambda, extraLambda), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda, extraLambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, renamedLambda), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, changedDescriptor), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, changedAccess), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, changedMetadata), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, bridge), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD, syntheticField), List.of(METHOD), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, renamedLambda, lambda), List.of(REST_CONTROLLER)))));
            assertTrue(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(lambda, renamedLambda), List.of(REST_CONTROLLER)),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD, renamedLambda), List.of(REST_CONTROLLER)))));
        }
    }

    @Test
    void allowsOneProvenFieldOrMethodInOneDirectionOnly() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            final var current = policy(context);
            final ClassShape base = baseShape(PlainController.class);
            final ClassShape fieldOnly = shape(PlainController.class, List.of(FIELD), List.of(), List.of(REST_CONTROLLER));
            final ClassShape methodOnly = shape(PlainController.class, List.of(), List.of(METHOD), List.of(REST_CONTROLLER));
            assertTrue(current.allows(request(PlainController.class, base, fieldOnly)));
            assertTrue(current.allows(request(PlainController.class, fieldOnly, base)));
            assertTrue(current.allows(request(PlainController.class, base, methodOnly)));
            assertTrue(current.allows(request(PlainController.class, methodOnly, base)));
            assertTrue(current.allows(request(PlainController.class, fieldOnly, methodOnly)));
            assertTrue(current.allows(request(PlainController.class, methodOnly, fieldOnly)));
        }
    }

    @Test
    void requiresExactRequestSourceOwnershipAndTopLevelIdentity() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            final EnhancedRedefinitionRequest valid = validRequest(false);
            assertFalse(policy(context).allows(null));
            assertFalse(policy(context).allows(copy(valid, ReloadTier.IN_PLACE, valid.changedSourcePaths(), valid.classChanges())));
            assertFalse(policy(context).allows(copy(valid, valid.classifiedTier(),
                List.of(source("PlainController.java"), source("OtherController.java")), valid.classChanges())));
            assertFalse(policy(context).allows(copy(valid, valid.classifiedTier(), valid.changedSourcePaths(),
                List.of(valid.classChanges().getFirst(), valid.classChanges().getFirst()))));
            assertFalse(policy(context).allows(withChange(valid, change("OtherController", source("PlainController.java"), true,
                Optional.of(PlainController.class), baseShape(PlainController.class), changedShape(PlainController.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainController.class.getName(), source("Other.java"), true,
                Optional.of(PlainController.class), baseShape(PlainController.class), changedShape(PlainController.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainController.class.getName(), source("PlainController.java"), false,
                Optional.of(PlainController.class), baseShape(PlainController.class), changedShape(PlainController.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainController.class.getName() + "$Nested",
                source("PlainController.java"), true, Optional.of(PlainController.class), baseShape(PlainController.class),
                changedShape(PlainController.class)))));
            assertFalse(policy(context).allows(withChange(valid, change(PlainController.class.getName(), source("PlainController.java"), true,
                Optional.empty(), baseShape(PlainController.class), changedShape(PlainController.class)))));
        }
    }

    @Test
    void rejectsNonJavaAndMismatchedDeltaRequests() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            final EnhancedRedefinitionRequest valid = validRequest(false);
            assertFalse(policy(context).allows(withRawSource(valid, source("PlainController.txt"))));
            assertFalse(policy(context).allows(withDelta(valid, baseShape(PlainController.class), baseShape(PlainController.class))));
        }
    }

    @Test
    void requiresExactDirectControllerAnnotationInBytecodeAndAtRuntime() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new UnannotatedController())) {
            assertFalse(policy(context).allows(request(UnannotatedController.class,
                baseShape(UnannotatedController.class), changedShape(UnannotatedController.class))));
        }
        try (GenericApplicationContext context = contextWithSingleton("controller", new NamedController())) {
            assertFalse(policy(context).allows(request(NamedController.class,
                baseShape(NamedController.class), changedShape(NamedController.class))));
        }
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            assertFalse(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(), List.of(REST_CONTROLLER, "Ldemo/Other;")),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER, "Ldemo/Other;")))));
            assertFalse(policy(context).allows(request(PlainController.class,
                shape(PlainController.class, List.of(), List.of(), List.of(REST_CONTROLLER + "{value=str:1:x}")),
                shape(PlainController.class, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER + "{value=str:1:x}")))));
        }
        assertEquals("", PlainController.class.getDeclaredAnnotation(RestController.class).value());
    }

    @Test
    void allowsArbitraryUnannotatedMembersButRejectsAffectedAnnotationsAndNonMemberShape() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            for (final MemberShape field : List.of(member("f", "Ljava/lang/String;", 1),
                member("f", "Ljava/lang/String;", 10), annotated("f", "Ljava/lang/String;", 2),
                new MemberShape("f", "Ljava/lang/String;", 2, List.of(), List.of("signature")))) {
                assertEquals(field.annotations().isEmpty(), policy(context).allows(request(PlainController.class, baseShape(PlainController.class),
                    shape(PlainController.class, List.of(field), List.of(METHOD), List.of(REST_CONTROLLER)))));
            }
            for (final MemberShape method : List.of(member("m", "()V", 9), member("m", "()V", 1025),
                annotated("m", "()V", 1), member("<init>", "(I)V", 1),
                new MemberShape("m", "()Ljava/lang/String;", 1, List.of(), List.of("throws")))) {
                assertEquals(method.annotations().isEmpty(), policy(context).allows(request(PlainController.class, baseShape(PlainController.class),
                    shape(PlainController.class, List.of(FIELD), List.of(method), List.of(REST_CONTROLLER)))));
            }
            final ClassShape changedAccess = new ClassShape(PlainController.class.getName().replace('.', '/'), "java/lang/Object",
                List.of(), 17, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER), "", List.of(), List.of(), List.of());
            assertFalse(policy(context).allows(request(PlainController.class, baseShape(PlainController.class), changedAccess)));
            final ClassShape changedMetadata = new ClassShape(PlainController.class.getName().replace('.', '/'),
                "java/lang/Object", List.of(), 1, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER), "", List.of(),
                List.of(), List.of(), List.of("signature"));
            assertFalse(policy(context).allows(request(PlainController.class, baseShape(PlainController.class), changedMetadata)));
            assertTrue(policy(context).allows(request(PlainController.class, baseShape(PlainController.class),
                shape(PlainController.class, List.of(FIELD, member("extra", "I", 2)), List.of(METHOD), List.of(REST_CONTROLLER)))));
        }
    }

    @Test
    void allowsPrimitiveFieldDescriptor() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            assertTrue(policy(context).allows(request(PlainController.class, baseShape(PlainController.class),
                shape(PlainController.class, List.of(member("f", "I", 2)), List.of(METHOD), List.of(REST_CONTROLLER)))));
        }
    }

    @Test
    void allowsPrimitiveReturningMethodDescriptor() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            assertTrue(policy(context).allows(request(PlainController.class, baseShape(PlainController.class),
                shape(PlainController.class, List.of(FIELD), List.of(member("m", "()I", 1)), List.of(REST_CONTROLLER)))));
        }
    }

    @Test
    void rejectsNonConcreteLoadedClassKinds() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            for (final Class<?> type : List.of(ControllerAnnotation.class, ControllerEnum.class, ControllerInterface.class,
                ControllerRecord.class, SYNTHETIC_CONTROLLER)) {
                assertFalse(policy(context).allows(request(type, baseShape(type), changedShape(type))));
            }
        }
    }

    @Test
    void scansFreshContextAndParentsByIdentityWithoutInstantiationOrFallback() {
        final AtomicInteger constructions = new AtomicInteger();
        try (GenericApplicationContext lazy = new GenericApplicationContext()) {
            lazy.registerBean(PlainController.class, () -> { constructions.incrementAndGet(); return new PlainController(); },
                definition -> definition.setLazyInit(true));
            lazy.refresh();
            assertFalse(policy(lazy).allows(validRequest(false)));
            assertEquals(0, constructions.get());
        }
        try (GenericApplicationContext mixed = new GenericApplicationContext()) {
            mixed.getBeanFactory().registerSingleton("controller", new PlainController());
            mixed.registerBean("lazyController", PlainController.class,
                () -> { constructions.incrementAndGet(); return new PlainController(); },
                definition -> definition.setLazyInit(true));
            mixed.refresh();
            assertFalse(policy(mixed).allows(validRequest(false)));
            assertEquals(0, constructions.get());
        }
        try (GenericApplicationContext parent = contextWithSingleton("parentController", new PlainController());
             GenericApplicationContext child = new GenericApplicationContext(parent)) {
            child.refresh();
            assertTrue(policy(child).allows(validRequest(false)));
        }
        try (GenericApplicationContext parent = contextWithSingleton("controller", new PlainController());
             GenericApplicationContext child = new GenericApplicationContext(parent)) {
            child.registerBean("controller", PlainController.class,
                () -> { constructions.incrementAndGet(); return new PlainController(); },
                definition -> definition.setLazyInit(true));
            child.refresh();
            assertFalse(policy(child).allows(validRequest(false)));
            assertEquals(0, constructions.get());
        }
        try (GenericApplicationContext parent = contextWithSingleton("parentController", new PlainController());
             GenericApplicationContext child = contextWithParentSingleton(parent, "childController", new PlainController())) {
            assertFalse(policy(child).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = contextWithSingleton("controller", new EqualController())) {
            assertFalse(policy(context).allows(validRequest(false)));
        }
        final EqualController first = new EqualController();
        final EqualController second = new EqualController();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("one", first);
            context.getBeanFactory().registerSingleton("two", second);
            context.refresh();
            assertFalse(policy(context).allows(request(EqualController.class, baseShape(EqualController.class), changedShape(EqualController.class))));
        }
        try (GenericApplicationContext approved = contextWithSingleton("controller", new PlainController());
             GenericApplicationContext replacement = contextWithSingleton("replacementController", new PlainController());
             GenericApplicationContext empty = new GenericApplicationContext()) {
            empty.refresh();
            final AtomicReference<GenericApplicationContext> current = new AtomicReference<>(approved);
            final GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy switchingPolicy =
                new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(current::get);
            for (int cycle = 0; cycle < 3; cycle++) {
                final Object singleton = current.get().getBeanFactory().getSingleton(
                    current.get() == approved ? "controller" : "replacementController");
                assertTrue(switchingPolicy.allows(validRequest(false)));
                assertTrue(switchingPolicy.allows(validRequest(true)));
                assertTrue(singleton == current.get().getBeanFactory().getSingleton(
                    current.get() == approved ? "controller" : "replacementController"));
                current.set(current.get() == approved ? replacement : approved);
            }
            current.set(empty);
            assertFalse(switchingPolicy.allows(validRequest(false)));
        }
    }

    @Test
    void rejectsProxyFactoryAmbiguityInactiveClassMismatchAndSupplierFailures() {
        final ProxyFactory proxyFactory = new ProxyFactory(new PlainController());
        try (GenericApplicationContext context = contextWithSingleton("controller", proxyFactory.getProxy())) {
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = contextWithSingleton("factory", new ControllerFactory())) {
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("controller", new PlainController());
            context.registerBean("factory", ControllerFactory.class);
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("factory", ControllerFactory.class);
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("controller", new PlainController());
            context.getBeanFactory().registerSingleton("proxy", proxyFactory.getProxy());
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("one", new PlainController());
            context.getBeanFactory().registerSingleton("two", new PlainController());
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        final PlainController duplicate = new PlainController();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("one", duplicate);
            context.getBeanFactory().registerSingleton("two", duplicate);
            context.refresh();
            assertFalse(policy(context).allows(validRequest(false)));
        }
        final GenericApplicationContext inactive = contextWithSingleton("controller", new PlainController());
        inactive.close();
        assertFalse(policy(inactive).allows(validRequest(false)));
        assertFalse(new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(() -> null).allows(validRequest(false)));
        assertFalse(new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(() -> { throw new IllegalStateException("boom"); })
            .allows(validRequest(false)));
        assertFalse(new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(() -> { throw new LinkageError("boom"); })
            .allows(validRequest(false)));
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            final EnhancedRedefinitionRequest valid = validRequest(false);
            assertFalse(policy(context).allows(withChange(valid, change(String.class.getName(), source("String.java"), true,
                Optional.of(PlainController.class), baseShape(PlainController.class), changedShape(PlainController.class)))));
        }
    }

    @Test
    void rejectsEveryOtherArtefactLocation() {
        try (GenericApplicationContext context = contextWithSingleton("controller", new PlainController())) {
            for (final Path path : List.of(Path.of("grails-app/services/demo/PlainController.java"),
                Path.of("grails-app/domain/demo/PlainController.java"), Path.of("grails-app/taglib/demo/PlainController.java"),
                Path.of("grails-app/controllers/demo/AuthInterceptor.java"), Path.of("grails-app/controllers/UrlMappings.java"),
                Path.of("grails-app/commands/demo/PlainController.java"), Path.of("grails-app/views/demo/plain.gsp"),
                Path.of("src/main/java/demo/PlainController.java"), Path.of("grails-app/controllers/demo/PlainController.groovy"))) {
                assertFalse(policy(context).allows(withSource(validRequest(false), path)), path.toString());
            }
        }
    }

    private static GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy policy(final GenericApplicationContext context) {
        return new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(() -> context);
    }

    private static GenericApplicationContext contextWithSingleton(final String name, final Object singleton) {
        final GenericApplicationContext context = new GenericApplicationContext();
        context.getBeanFactory().registerSingleton(name, singleton);
        context.refresh();
        return context;
    }

    private static GenericApplicationContext contextWithParentSingleton(final GenericApplicationContext parent, final String name,
        final Object singleton) {
        final GenericApplicationContext context = new GenericApplicationContext(parent);
        context.getBeanFactory().registerSingleton(name, singleton);
        context.refresh();
        return context;
    }

    private static EnhancedRedefinitionRequest validRequest(final boolean removal) {
        return removal ? request(PlainController.class, changedShape(PlainController.class), baseShape(PlainController.class))
            : request(PlainController.class, baseShape(PlainController.class), changedShape(PlainController.class));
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
        return withRawSource(request, path.toAbsolutePath().normalize());
    }

    private static EnhancedRedefinitionRequest withRawSource(final EnhancedRedefinitionRequest request, final Path source) {
        final var old = request.classChanges().getFirst();
        return new EnhancedRedefinitionRequest(request.classifiedTier(), List.of(source), List.of(change(old.binaryName(),
            source, old.topLevel(), old.loadedClass(), old.previousShape(), old.currentShape())));
    }

    private static EnhancedRedefinitionRequest withDelta(final EnhancedRedefinitionRequest request, final ClassShape previous,
        final ClassShape current) {
        final var old = request.classChanges().getFirst();
        return new EnhancedRedefinitionRequest(request.classifiedTier(), request.changedSourcePaths(), List.of(
            new EnhancedRedefinitionRequest.ClassChange(old.binaryName(), old.owningSource(), old.topLevel(), old.loadedClass(),
                old.previousShape(), old.currentShape(), ShapeComparator.compare(previous, current))));
    }

    private static ClassShape baseShape(final Class<?> type) {
        return shape(type, List.of(), List.of(), List.of(REST_CONTROLLER));
    }

    private static ClassShape changedShape(final Class<?> type) {
        return shape(type, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER));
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
        return Path.of("grails-app/controllers/com/triumphinteractive/reload/grails", fileName).toAbsolutePath().normalize();
    }

    @RestController
    static class PlainController { }

    @RestController("named")
    static class NamedController { }

    static class UnannotatedController { }

    @RestController
    static final class EqualController {
        @Override public boolean equals(final Object ignored) { return true; }
        @Override public int hashCode() { return 1; }
    }

    @RestController
    enum ControllerEnum { VALUE }

    @RestController
    interface ControllerInterface { }

    record ControllerRecord() { }

    @interface ControllerAnnotation { }

    private static final Class<?> SYNTHETIC_CONTROLLER = ((Runnable) () -> { }).getClass();

    @Service
    static class PlainService { }

    static final class ControllerFactory implements FactoryBean<PlainController> {
        @Override public PlainController getObject() { return new PlainController(); }
        @Override public Class<?> getObjectType() { return PlainController.class; }
    }
}
