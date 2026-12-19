package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.objectweb.asm.Opcodes;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.core.ShapeDelta;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

class SpringPlainRestControllerEnhancedRedefinitionPolicyTest {
    private static final String BINARY_NAME = PolicyTestRestController.class.getName();
    private static final String INTERNAL_NAME = BINARY_NAME.replace('.', '/');
    private static final String REST_CONTROLLER = "Lorg/springframework/web/bind/annotation/RestController;";
    private static final Path SOURCE = Path.of("src/test/java/com/triumphinteractive/reload/spring/PolicyTestRestController.java")
        .toAbsolutePath().normalize();
    private static final MemberShape FIELD = member("marker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE);
    private static final MemberShape METHOD = member("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC);

    @Test
    void allowsExactAdditionAndRemovalForAlreadyCreatedPlainController() {
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            assertTrue(policy(context).allows(request(baseShape(), changedShape(FIELD, METHOD))));
            assertTrue(policy(context).allows(request(changedShape(FIELD, METHOD), baseShape())));
        }
    }

    @Test
    void allowsOnlyNewMvcHandlerMethodsWithSupportedLiveMvcInfrastructure() {
        final var mapped = new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC,
            List.of("Lorg/springframework/web/bind/annotation/GetMapping;{value=str:6:/added}"));
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            assertFalse(policy(context).allows(request(baseShape(), changedShape(FIELD, mapped))));
            context.registerBean("mapping", org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
            context.registerBean("adapter", org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter.class);
            context.getBean("mapping");
            context.getBean("adapter");
            assertTrue(policy(context).allows(request(baseShape(), changedShape(FIELD, mapped))));
            assertFalse(policy(context).allows(request(changedShape(FIELD, mapped), baseShape())));
            assertFalse(policy(context).allows(request(changedShape(FIELD, mapped), changedShape(FIELD,
                new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC,
                    List.of("Lorg/springframework/web/bind/annotation/GetMapping;{value=str:8:/changed}"))))));
        }
    }

    @Test
    void deniesExistingHandlerChangesIncludingRemovedSignatureReaddWithDifferentParameters() {
        final String descriptor = "(I)Ljava/lang/String;";
        final List<String> mapping = List.of("Lorg/springframework/web/bind/annotation/GetMapping;{value=str:6:/items}");
        final var count = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, mapping, List.of(
            "parameter-annotation#3:1:015:runtime-visible54:Lorg/springframework/web/bind/annotation/RequestParam;",
            "parameter#3:1:05:count1:0"));
        final var quantity = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, mapping, List.of(
            "parameter-annotation#3:1:015:runtime-visible54:Lorg/springframework/web/bind/annotation/RequestParam;",
            "parameter#3:1:08:quantity1:0"));
        final var header = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, mapping, List.of(
            "parameter-annotation#3:1:015:runtime-visible55:Lorg/springframework/web/bind/annotation/RequestHeader;",
            "parameter#3:1:05:count1:0"));
        final var renamedMethod = new MemberShape("stock", descriptor, Opcodes.ACC_PUBLIC, mapping, quantity
            .declarationMetadata());
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            context.registerBean("mapping", org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
            context.registerBean("adapter", org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter.class);
            context.getBean("mapping");
            context.getBean("adapter");
            assertTrue(policy(context).allows(request(changedShape(FIELD), changedShape(FIELD, count))));
            assertFalse(policy(context).allows(request(changedShape(FIELD, count), changedShape(FIELD, quantity))));
            assertFalse(policy(context).allows(request(changedShape(FIELD, count), changedShape(FIELD, header))));
            assertFalse(policy(context).allows(request(changedShape(FIELD, count), changedShape(FIELD, renamedMethod))));
        }
    }

    @Test
    void deniesAnnotatedChangesToPreExistingSignaturesEvenWhenMvcAnnotationsAreInherited() {
        final String descriptor = "(I)Ljava/lang/String;";
        final var inherited = member("items", descriptor, Opcodes.ACC_PUBLIC);
        final var locallyMapped = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC,
            List.of("Lorg/springframework/web/bind/annotation/GetMapping;{value=str:6:/items}"));
        final var parameterized = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, List.of(), List.of(
            "parameter-annotation#3:1:015:runtime-visible54:Lorg/springframework/web/bind/annotation/RequestParam;",
            "parameter#3:1:05:count1:0"));
        final var throwsOnly = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, List.of(), List.of("throws"));
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            context.registerBean("mapping", org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
            context.registerBean("adapter", org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter.class);
            context.getBean("mapping");
            context.getBean("adapter");
            assertFalse(policy(context).allows(request(changedShape(FIELD, inherited), changedShape(FIELD, locallyMapped))));
            assertFalse(policy(context).allows(request(changedShape(FIELD, inherited), changedShape(FIELD, parameterized))));
            assertTrue(policy(context).allows(request(changedShape(FIELD, inherited), changedShape(FIELD, throwsOnly))));
        }
    }

    @Test
    void deniesMetadataChangesOnHandlersWhoseMvcAnnotationsAreInherited() {
        final String descriptor = "(I)Ljava/lang/String;";
        final var plain = member("items", descriptor, Opcodes.ACC_PUBLIC);
        final var thrown = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, List.of(), List.of("throws"));
        final var renamed = new MemberShape("items", descriptor, Opcodes.ACC_PUBLIC, List.of(), List.of(
            "parameter#3:1:08:quantity1:0"));
        final var helper = member("helper", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC);
        final var helperThrown = new MemberShape("helper", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of(),
            List.of("throws"));
        try (var context = contextWith("controller", new InheritedItemsController())) {
            final var current = policy(context);
            assertFalse(current.allows(inheritedRequest(InheritedItemsController.class, plain, thrown)));
            assertFalse(current.allows(inheritedRequest(InheritedItemsController.class, plain, renamed)));
            assertFalse(current.allows(inheritedRequest(InheritedItemsController.class, plain, null)));
            assertTrue(current.allows(inheritedRequest(InheritedItemsController.class, helper, helperThrown)));
        }
        try (var context = contextWith("controller", new InheritedItemsSubclass())) {
            assertFalse(policy(context).allows(inheritedRequest(InheritedItemsSubclass.class, plain, thrown)));
        }
    }

    @Test
    void deniesNullAndMalformedRequestIdentity() {
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            final var current = policy(context);
            final var valid = validRequest();
            final var change = valid.classChanges().getFirst();
            assertFalse(current.allows(null));
            assertFalse(current.allows(withTier(valid, ReloadTier.IN_PLACE)));
            assertFalse(current.allows(new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD,
                List.of(SOURCE, SOURCE.resolveSibling("Other.java")), List.of(change))));
            assertFalse(current.allows(new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(SOURCE),
                List.of(change, change))));
            assertFalse(current.allows(request(SOURCE, SOURCE.resolveSibling("Other.java"), true, BINARY_NAME,
                Optional.of(PolicyTestRestController.class), baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE.resolveSibling("Other.java"), SOURCE.resolveSibling("Other.java"),
                true, BINARY_NAME, Optional.of(PolicyTestRestController.class), baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE, SOURCE, false, BINARY_NAME, Optional.of(PolicyTestRestController.class),
                baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE, SOURCE, true, BINARY_NAME + "$Nested",
                Optional.of(PolicyTestRestController.class), baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE, SOURCE, true, BINARY_NAME, Optional.empty(),
                baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE, SOURCE, true, BINARY_NAME, Optional.of(String.class),
                baseShape(), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE, SOURCE, true, BINARY_NAME, Optional.of(PolicyTestRestController.class),
                shape("other/Name", List.of(), List.of(), List.of(REST_CONTROLLER)), changedShape(FIELD, METHOD))));
            assertFalse(current.allows(request(SOURCE, SOURCE, true, BINARY_NAME, Optional.of(PolicyTestRestController.class),
                baseShape(), changedShape(FIELD, METHOD), ShapeComparator.compare(baseShape(), baseShape()))));
        }
    }

    @Test
    void deniesBytecodeAndRuntimeControllerAnnotationMismatches() {
        try (var service = contextWith("service", new PolicyTestService())) {
            assertFalse(policy(service).allows(request(PolicyTestService.class,
                shape(PolicyTestService.class, List.of(), List.of(), List.of(REST_CONTROLLER)),
                shape(PolicyTestService.class, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER)))));
        }
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            final var current = policy(context);
            assertFalse(current.allows(request(shape(INTERNAL_NAME, List.of(), List.of(), List.of()),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(METHOD), List.of()))));
            assertFalse(current.allows(request(shape(INTERNAL_NAME, List.of(), List.of(),
                List.of(REST_CONTROLLER, "Lexample/Other;")), shape(INTERNAL_NAME, List.of(FIELD), List.of(METHOD),
                List.of(REST_CONTROLLER, "Lexample/Other;")))));
            final String explicit = REST_CONTROLLER + "{value=str:5:named}";
            assertFalse(current.allows(request(shape(INTERNAL_NAME, List.of(), List.of(), List.of(explicit)),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(METHOD), List.of(explicit)))));
        }
        try (var named = contextWith("named", new NamedPolicyTestRestController())) {
            assertFalse(policy(named).allows(request(NamedPolicyTestRestController.class,
                shape(NamedPolicyTestRestController.class, List.of(), List.of(), List.of(REST_CONTROLLER)),
                shape(NamedPolicyTestRestController.class, List.of(FIELD), List.of(METHOD), List.of(REST_CONTROLLER)))));
        }
        assertEquals("", PolicyTestRestController.class.getDeclaredAnnotation(RestController.class).value());
    }

    @Test
    void allowsArbitraryUnannotatedMembersCountsDirectionsAndMetadata() {
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            final var current = policy(context);
            assertFalse(current.allows(request(baseShape(), changedShape(
                new MemberShape("marker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of("Lexample/Marker;")), METHOD))));
            assertFalse(current.allows(request(baseShape(), changedShape(FIELD,
                new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of("Lexample/Marker;"))))));
            assertTrue(current.allows(request(baseShape(), changedShape(
                new MemberShape("marker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of(), List.of("signature")), METHOD))));
            assertTrue(current.allows(request(baseShape(), changedShape(FIELD,
                new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of(), List.of("throws"))))));
            assertTrue(current.allows(request(baseShape(), changedShape(
                member("marker", "I", Opcodes.ACC_PRIVATE), METHOD))));
            assertTrue(current.allows(request(baseShape(), changedShape(FIELD,
                member("<init>", "()V", Opcodes.ACC_PUBLIC)))));
            assertTrue(current.allows(request(baseShape(), changedShape(FIELD,
                member("added", "()V", Opcodes.ACC_PUBLIC)))));
            assertTrue(current.allows(request(baseShape(), changedShape(FIELD,
                METHOD, member("extra", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC)))));
            assertTrue(current.allows(request(baseShape(),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(REST_CONTROLLER)))));
            assertTrue(current.allows(request(
                shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(REST_CONTROLLER)), baseShape())));
            assertTrue(current.allows(request(baseShape(),
                shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(REST_CONTROLLER)))));
            assertTrue(current.allows(request(
                shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(REST_CONTROLLER)), baseShape())));
            assertTrue(current.allows(request(shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(REST_CONTROLLER)),
                shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(REST_CONTROLLER)))));
            assertTrue(current.allows(request(shape(INTERNAL_NAME, List.of(), List.of(METHOD), List.of(REST_CONTROLLER)),
                shape(INTERNAL_NAME, List.of(FIELD), List.of(), List.of(REST_CONTROLLER)))));
        }
    }

    @ParameterizedTest
    @MethodSource("forbiddenFieldFlags")
    void allowsEveryValidFieldModifier(final int flags) {
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            assertTrue(policy(context).allows(request(baseShape(), changedShape(
                member("marker", "Ljava/lang/String;", flags), METHOD))));
        }
    }

    @ParameterizedTest
    @MethodSource("forbiddenMethodFlags")
    void allowsEveryValidMethodModifier(final int flags) {
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            assertTrue(policy(context).allows(request(baseShape(), changedShape(FIELD,
                member("added", "()Ljava/lang/String;", flags)))));
        }
    }

    @ParameterizedTest
    @MethodSource("changedNonMemberShapes")
    void deniesEveryNonMemberShapeMutation(final ClassShape currentShape) {
        try (var context = contextWith("controller", new PolicyTestRestController())) {
            assertFalse(policy(context).allows(request(baseShape(), currentShape)));
        }
    }

    @Test
    void deniesProxyLazyFactoryAmbiguityParentInactiveAndSupplierFailuresWithoutEagerCreation() {
        final ProxyFactory proxyFactory = new ProxyFactory(new PolicyTestRestController());
        try (var proxy = contextWith("controller", proxyFactory.getProxy())) {
            assertFalse(policy(proxy).allows(validRequest()));
        }
        try (var mixedProxy = new AnnotationConfigApplicationContext()) {
            mixedProxy.getBeanFactory().registerSingleton("controller", new PolicyTestRestController());
            mixedProxy.getBeanFactory().registerSingleton("proxy", proxyFactory.getProxy());
            mixedProxy.refresh();
            assertFalse(policy(mixedProxy).allows(validRequest()));
        }

        final AtomicInteger constructions = new AtomicInteger();
        try (var lazy = new AnnotationConfigApplicationContext()) {
            lazy.registerBean("controller", PolicyTestRestController.class, () -> {
                constructions.incrementAndGet();
                return new PolicyTestRestController();
            }, definition -> definition.setLazyInit(true));
            lazy.refresh();
            assertFalse(policy(lazy).allows(validRequest()));
            assertEquals(0, constructions.get());
        }
        try (var mixedLazy = new AnnotationConfigApplicationContext()) {
            mixedLazy.getBeanFactory().registerSingleton("controller", new PolicyTestRestController());
            mixedLazy.registerBean("lazyController", PolicyTestRestController.class, () -> {
                constructions.incrementAndGet();
                return new PolicyTestRestController();
            }, definition -> definition.setLazyInit(true));
            mixedLazy.refresh();
            assertFalse(policy(mixedLazy).allows(validRequest()));
            assertEquals(0, constructions.get());
        }

        try (var factory = contextWith("factory", new ControllerFactoryBean())) {
            assertFalse(policy(factory).allows(validRequest()));
        }
        try (var mixedFactory = new AnnotationConfigApplicationContext()) {
            mixedFactory.getBeanFactory().registerSingleton("controller", new PolicyTestRestController());
            mixedFactory.getBeanFactory().registerSingleton("factory", new ControllerFactoryBean());
            mixedFactory.refresh();
            assertFalse(policy(mixedFactory).allows(validRequest()));
        }
        try (var empty = new AnnotationConfigApplicationContext()) {
            empty.refresh();
            assertFalse(policy(empty).allows(validRequest()));
        }
        try (var ambiguous = new AnnotationConfigApplicationContext()) {
            ambiguous.getBeanFactory().registerSingleton("one", new PolicyTestRestController());
            ambiguous.getBeanFactory().registerSingleton("two", new PolicyTestRestController());
            ambiguous.refresh();
            assertFalse(policy(ambiguous).allows(validRequest()));
        }
        try (var parent = contextWith("parentController", new PolicyTestRestController());
             var child = new AnnotationConfigApplicationContext()) {
            child.setParent(parent);
            child.refresh();
            assertFalse(policy(child).allows(validRequest()));
        }
        final var inactive = contextWith("controller", new PolicyTestRestController());
        inactive.close();
        assertFalse(policy(inactive).allows(validRequest()));
        assertFalse(new SpringPlainRestControllerEnhancedRedefinitionPolicy(() -> null).allows(validRequest()));
        assertFalse(new SpringPlainRestControllerEnhancedRedefinitionPolicy(() -> {
            throw new IllegalStateException("boom");
        }).allows(validRequest()));
    }

    private static SpringPlainRestControllerEnhancedRedefinitionPolicy policy(
        final AnnotationConfigApplicationContext context
    ) {
        return new SpringPlainRestControllerEnhancedRedefinitionPolicy(() -> context);
    }

    private static AnnotationConfigApplicationContext contextWith(final String name, final Object singleton) {
        final var context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton(name, singleton);
        context.refresh();
        return context;
    }

    private static EnhancedRedefinitionRequest validRequest() {
        return request(baseShape(), changedShape(FIELD, METHOD));
    }

    private static EnhancedRedefinitionRequest request(final ClassShape previous, final ClassShape current) {
        return request(SOURCE, SOURCE, true, BINARY_NAME, Optional.of(PolicyTestRestController.class), previous, current);
    }

    private static EnhancedRedefinitionRequest request(final Class<?> type, final ClassShape previous, final ClassShape current) {
        final Path source = SOURCE.resolveSibling(type.getSimpleName() + ".java");
        return request(source, source, true, type.getName(), Optional.of(type), previous, current);
    }

    private static EnhancedRedefinitionRequest inheritedRequest(
        final Class<?> type, final MemberShape before, final MemberShape after
    ) {
        return request(type,
            shape(type, List.of(), before == null ? List.of() : List.of(before), List.of(REST_CONTROLLER)),
            shape(type, List.of(), after == null ? List.of() : List.of(after), List.of(REST_CONTROLLER)));
    }

    private static EnhancedRedefinitionRequest request(final Path changedSource, final Path owningSource, final boolean topLevel,
        final String binaryName, final Optional<Class<?>> loadedClass, final ClassShape previous, final ClassShape current) {
        return request(changedSource, owningSource, topLevel, binaryName, loadedClass, previous, current,
            ShapeComparator.compare(previous, current));
    }

    private static EnhancedRedefinitionRequest request(final Path changedSource, final Path owningSource, final boolean topLevel,
        final String binaryName, final Optional<Class<?>> loadedClass, final ClassShape previous, final ClassShape current,
        final ShapeDelta delta) {
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(changedSource), List.of(
            new EnhancedRedefinitionRequest.ClassChange(binaryName, owningSource, topLevel, loadedClass, previous, current, delta)));
    }

    private static EnhancedRedefinitionRequest withTier(final EnhancedRedefinitionRequest request, final ReloadTier tier) {
        return new EnhancedRedefinitionRequest(tier, request.changedSourcePaths(), request.classChanges());
    }

    private static ClassShape baseShape() {
        return shape(INTERNAL_NAME, List.of(), List.of(), List.of(REST_CONTROLLER));
    }

    private static ClassShape changedShape(final MemberShape field, final MemberShape... methods) {
        return shape(INTERNAL_NAME, List.of(field), List.of(methods), List.of(REST_CONTROLLER));
    }

    private static ClassShape shape(final Class<?> type, final List<MemberShape> fields, final List<MemberShape> methods,
        final List<String> annotations) {
        return shape(type.getName().replace('.', '/'), fields, methods, annotations);
    }

    private static ClassShape shape(final String internalName, final List<MemberShape> fields, final List<MemberShape> methods,
        final List<String> annotations) {
        return new ClassShape(internalName, "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC, fields, methods,
            annotations, "", List.of(), List.of(), List.of());
    }

    private static Stream<Integer> forbiddenFieldFlags() {
        return Stream.of(0, Opcodes.ACC_PUBLIC, Opcodes.ACC_PROTECTED, Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
            Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, Opcodes.ACC_PRIVATE | Opcodes.ACC_VOLATILE,
            Opcodes.ACC_PRIVATE | Opcodes.ACC_TRANSIENT, Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC);
    }

    private static Stream<Integer> forbiddenMethodFlags() {
        return Stream.of(0, Opcodes.ACC_PRIVATE, Opcodes.ACC_PROTECTED, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
            Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNCHRONIZED,
            Opcodes.ACC_PUBLIC | Opcodes.ACC_BRIDGE, Opcodes.ACC_PUBLIC | Opcodes.ACC_VARARGS,
            Opcodes.ACC_PUBLIC | Opcodes.ACC_NATIVE, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STRICT, Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC);
    }

    private static Stream<ClassShape> changedNonMemberShapes() {
        return Stream.of(
            changedShapeWithClassDetails("example/Other", List.of(), Opcodes.ACC_PUBLIC, "", List.of(), List.of(), List.of(),
                List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of("example/Marker"), Opcodes.ACC_PUBLIC, "", List.of(),
                List.of(), List.of(), List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of(), Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "", List.of(),
                List.of(), List.of(), List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of(), Opcodes.ACC_PUBLIC, "example/NestHost", List.of(),
                List.of(), List.of(), List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of(), Opcodes.ACC_PUBLIC, "", List.of("example/Member"),
                List.of(), List.of(), List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of(), Opcodes.ACC_PUBLIC, "", List.of(),
                List.of("example/Permitted"), List.of(), List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of(), Opcodes.ACC_PUBLIC, "", List.of(), List.of(),
                List.of("component:Ljava/lang/String;"), List.of()),
            changedShapeWithClassDetails("java/lang/Object", List.of(), Opcodes.ACC_PUBLIC, "", List.of(), List.of(), List.of(),
                List.of("signature")));
    }

    private static ClassShape changedShapeWithClassDetails(final String superName, final List<String> interfaces,
        final int accessFlags, final String nestHost, final List<String> nestMembers, final List<String> permittedSubclasses,
        final List<String> recordComponents, final List<String> declarationMetadata) {
        return new ClassShape(INTERNAL_NAME, superName, interfaces, accessFlags, List.of(FIELD), List.of(METHOD),
            List.of(REST_CONTROLLER), nestHost, nestMembers, permittedSubclasses, recordComponents, declarationMetadata);
    }

    private static MemberShape member(final String name, final String descriptor, final int access) {
        return new MemberShape(name, descriptor, access, List.of());
    }

    @RestController("named")
    static class NamedPolicyTestRestController { }

    @Service
    static class PolicyTestService { }

    static final class ControllerFactoryBean implements FactoryBean<PolicyTestRestController> {
        @Override public PolicyTestRestController getObject() { return new PolicyTestRestController(); }
        @Override public Class<?> getObjectType() { return PolicyTestRestController.class; }
    }
}

interface InheritedItemsApi {
    @GetMapping("/items")
    String items(@RequestParam("count") int count);
}

@RestController
class InheritedItemsController implements InheritedItemsApi {
    @Override
    public String items(final int count) {
        return Integer.toString(count);
    }
}

class InheritedItemsBase {
    @GetMapping("/base")
    public String items(final int count) {
        return "base";
    }
}

@RestController
class InheritedItemsSubclass extends InheritedItemsBase {
    @Override
    public String items(final int count) {
        return "sub";
    }
}
