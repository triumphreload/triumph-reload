package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import com.triumphinteractive.reload.engine.PostRedefinitionHandler;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

class GormDataServiceRefreshingHandlerTest {
    @Test
    void forwardsScopePublicationAndRollbackWithoutInvalidatingDataServices() {
        final List<String> events = new ArrayList<>();
        final List<Path> sources = List.of(Path.of("grails-app/services/DataService.groovy"));
        final PostRedefinitionOutcome expected = PostRedefinitionOutcome.failure(Duration.ZERO, "delegated");
        final PostRedefinitionHandler.RedefinitionScope scope = () -> events.add("close");
        final var handler = new GormDataServiceRefreshingHandler(() -> events.add("refresh"),
            new PostRedefinitionHandler() {
                @Override
                public RedefinitionScope beforeRedefinition(final List<Path> seen) {
                    assertSame(sources, seen);
                    events.add("before");
                    return scope;
                }

                @Override
                public PostRedefinitionOutcome afterRedefinition(final List<Path> seen) {
                    throw new AssertionError("Not a redefinition callback");
                }

                @Override
                public PostRedefinitionOutcome afterPublication(final List<Path> seen) {
                    assertSame(sources, seen);
                    events.add("publication");
                    return expected;
                }

                @Override
                public PostRedefinitionOutcome afterRollback(final List<Path> seen) {
                    assertSame(sources, seen);
                    events.add("rollback");
                    return expected;
                }
            });

        assertSame(scope, handler.beforeRedefinition(sources));
        assertSame(expected, handler.afterPublication(sources));
        assertSame(expected, handler.afterRollback(sources));
        scope.close();
        assertEquals(List.of("before", "publication", "rollback", "close"), events);
    }

    @Test
    void productionWrapperReturnsContextRebuildInsteadOfThrowingOnStatelessFinderMismatch() throws Exception {
        final var source = Path.of("grails-app/services/sample/DataService.groovy");
        final var sources = List.of(source);
        final var context = new org.springframework.context.support.GenericApplicationContext();
        context.refresh();
        try {
            final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
            final var runtime = (GrailsRuntime) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { GrailsRuntime.class },
                (proxy, method, args) -> GrailsOperationResult.completed());
            final var grailsHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(), runtime, ignored -> List.of());
            final var wrapper = new GormDataServiceRefreshingHandler(policy, grailsHandler);
            final byte[] stringBytes;
            try (var stream = String.class.getResourceAsStream("String.class")) {
                stringBytes = stream.readAllBytes();
            }
            final var shape = com.triumphinteractive.reload.core.ClassShapeReader.read(stringBytes);
            final var change = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest.ClassChange(
                String.class.getName(), source, true, Optional.of(String.class), shape, shape,
                com.triumphinteractive.reload.core.ShapeComparator.compare(shape, shape));
            final var finderRequest = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest(
                com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, sources,
                List.of(change), List.of(), true);
            final var finderScope = wrapper.beforeFinderRedefinition(sources, finderRequest);
            try {
                final PostRedefinitionOutcome outcome = wrapper.afterRedefinition(
                    sources, Optional.of(finderRequest), List.of(String.class));
                assertTrue(outcome.contextRebuildRequired(), outcome::detail);
                assertFalse(outcome.success());
            } finally {
                finderScope.close();
            }
        } finally {
            context.close();
        }
    }

    @Test
    void refreshesDataServicesBeforeForwardingAfterRedefinition() {
        final List<String> events = new ArrayList<>();
        final List<Path> sources = List.of(Path.of("grails-app/services/DataService.groovy"));
        final PostRedefinitionOutcome expected = PostRedefinitionOutcome.failure(
            Duration.ofMillis(4), "delegate failure");
        final var handler = new GormDataServiceRefreshingHandler(() -> events.add("refresh"), seen -> {
            events.add(seen == sources ? "delegate" : "delegate-copy");
            return expected;
        });

        assertSame(expected, handler.afterRedefinition(sources));
        assertEquals(List.of("refresh", "delegate"), events);
    }

    @Test
    void refreshFailureDoesNotCallTheDelegate() {
        final List<String> events = new ArrayList<>();
        final var handler = new GormDataServiceRefreshingHandler(() -> {
            events.add("refresh");
            throw new IllegalStateException("dispatch cache unavailable");
        }, sources -> {
            events.add("delegate");
            return PostRedefinitionOutcome.success(Duration.ZERO, "delegated");
        });

        final IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> handler.afterRedefinition(List.of()));
        assertEquals("dispatch cache unavailable", failure.getMessage());
        assertEquals(List.of("refresh"), events);
    }

    @Test
    void forwardsTransactionMetadataAfterRefreshingDataServices() {
        final List<String> events = new ArrayList<>();
        final List<Path> sources = List.of(Path.of("grails-app/services/DataService.groovy"));
        final Optional<com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest> request = Optional.empty();
        final List<Class<?>> types = List.of(String.class);
        final var expected = PostRedefinitionOutcome.success(Duration.ZERO, "delegated");
        final var handler = new GormDataServiceRefreshingHandler(() -> events.add("refresh"),
            new PostRedefinitionHandler() {
                @Override
                public PostRedefinitionOutcome afterRedefinition(final List<Path> seen) {
                    throw new AssertionError("Transaction metadata was discarded");
                }

                @Override
                public PostRedefinitionOutcome afterRedefinition(final List<Path> seen,
                    final Optional<com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest> seenRequest,
                    final List<Class<?>> seenTypes) {
                    assertSame(sources, seen);
                    assertSame(request, seenRequest);
                    assertSame(types, seenTypes);
                    events.add("delegate");
                    return expected;
                }
            });
        assertSame(expected, handler.afterRedefinition(sources, request, types));
        assertEquals(List.of("refresh", "delegate"), events);
    }

    @Test
    void rejectsMissingPolicyOrDelegate() {
        final PostRedefinitionHandler delegate = sources -> PostRedefinitionOutcome.success(
            Duration.ZERO, "unused");
        final NullPointerException missingPolicy = assertThrows(NullPointerException.class,
            () -> new GormDataServiceRefreshingHandler(
                (GrailsGormDataServiceEnhancedRedefinitionPolicy) null, delegate));
        assertEquals("dataServicePolicy", missingPolicy.getMessage());

        final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> null);
        final NullPointerException missingDelegate = assertThrows(NullPointerException.class,
            () -> new GormDataServiceRefreshingHandler(policy, null));
        assertEquals("delegate", missingDelegate.getMessage());
    }

    /**
     * Inherited interface defaults do not call the delegate. This fails after a merge that adds
     * {@code afterPublication} or {@code afterRollback} until this class overrides and forwards them.
     */
    @Test
    void overridesEveryNonStaticPostRedefinitionHandlerMethod() {
        final List<Method> interfaceMethods = nonStaticInterfaceMethods(PostRedefinitionHandler.class);
        assertFalse(interfaceMethods.isEmpty());
        for (final Method method : interfaceMethods) {
            final Method override = declaredOverride(method);
            assertEquals(GormDataServiceRefreshingHandler.class, override.getDeclaringClass(), method::toString);
            assertFalse(Modifier.isAbstract(override.getModifiers()), method::toString);
            assertFalse(override.isDefault(), method::toString);
            assertTrue(Modifier.isPublic(override.getModifiers()), method::toString);
        }
    }

    private static Method declaredOverride(final Method method) {
        try {
            return GormDataServiceRefreshingHandler.class.getDeclaredMethod(
                method.getName(), method.getParameterTypes());
        } catch (final NoSuchMethodException missing) {
            throw new AssertionError("GormDataServiceRefreshingHandler must override and forward "
                + method.getName() + " to the delegate. An inherited PostRedefinitionHandler default "
                + "does not call the delegate. " + method, missing);
        }
    }

    private static List<Method> nonStaticInterfaceMethods(final Class<?> type) {
        final List<Method> methods = new ArrayList<>();
        collectNonStaticInterfaceMethods(type, methods, new HashSet<>());
        return methods;
    }

    private static void collectNonStaticInterfaceMethods(
        final Class<?> type,
        final List<Method> methods,
        final Set<Class<?>> seen
    ) {
        if (type == null || !type.isInterface() || !seen.add(type)) {
            return;
        }
        for (final Method method : type.getDeclaredMethods()) {
            final int modifiers = method.getModifiers();
            if (method.isSynthetic() || method.isBridge() || Modifier.isStatic(modifiers)
                || !Modifier.isPublic(modifiers)) {
                continue;
            }
            methods.add(method);
        }
        for (final Class<?> parent : type.getInterfaces()) {
            collectNonStaticInterfaceMethods(parent, methods, seen);
        }
    }
}
