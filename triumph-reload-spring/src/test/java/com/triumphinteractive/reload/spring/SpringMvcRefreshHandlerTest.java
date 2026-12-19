package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

class SpringMvcRefreshHandlerTest {
    private static final List<Path> SOURCES = List.of(Path.of("TestController.java"));

    @Test
    void replacesOldRoutesAndWarmArgumentMetadataWithoutReplacingController() throws Exception {
        try (var context = context()) {
            final var mapping = context.getBean(RequestMappingHandlerMapping.class);
            final var controller = context.getBean(TestController.class);
            final MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            assertEquals("{\"value\":\"book:6\"}", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/current/book?count=6"))
                .andReturn().getResponse().getContentAsString());
            mapping.getHandlerMethods().keySet().forEach(mapping::unregisterMapping);
            final var options = new RequestMappingInfo.BuilderConfiguration();
            options.setPatternParser(mapping.getPatternParser());
            mapping.registerMapping(RequestMappingInfo.paths("/removed").options(options).build(), "controller",
                TestController.class.getMethod("current", String.class, int.class));
            final var refresh = new SpringMvcRefreshHandler(() -> context, changingMetadata());
            try (var scope = refresh.beforeRedefinition(SOURCES)) {
                assertNotNull(scope);
                assertTrue(refresh.afterRedefinition(SOURCES).success());
            }
            assertSame(controller, context.getBean(TestController.class));
            assertEquals(404, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/removed")).andReturn().getResponse().getStatus());
            assertEquals("{\"value\":\"pen:9\"}", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/current/pen?count=9"))
                .andReturn().getResponse().getContentAsString());
        }
    }

    @Test
    void requestLookupWaitsAcrossMutationAndRefreshFence() throws Exception {
        try (var context = context(); var executor = Executors.newSingleThreadExecutor()) {
            final var refresh = new SpringMvcRefreshHandler(() -> context);
            final var mapping = context.getBean(RequestMappingHandlerMapping.class);
            final CountDownLatch entered = new CountDownLatch(1);
            java.util.concurrent.Future<Object> lookup;
            try (var scope = refresh.beforeRedefinition(SOURCES)) {
                assertNotNull(scope);
                lookup = executor.submit(() -> {
                    final var request = new MockHttpServletRequest("GET", "/current/book");
                    ServletRequestPathUtils.parseAndCache(request);
                    entered.countDown();
                    return mapping.getHandler(request);
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> lookup.get(100, TimeUnit.MILLISECONDS));
                assertTrue(refresh.afterRedefinition(SOURCES).success());
            }
            assertNotNull(lookup.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedRegistrationRestoresPreviousRegistryAndReportsFailure() throws Exception {
        try (var context = context()) {
            final var mapping = context.getBean(RequestMappingHandlerMapping.class);
            mapping.getHandlerMethods().keySet().forEach(mapping::unregisterMapping);
            final var options = new RequestMappingInfo.BuilderConfiguration();
            options.setPatternParser(mapping.getPatternParser());
            final var conflict = RequestMappingInfo.paths("/current/{item}")
                .methods(org.springframework.web.bind.annotation.RequestMethod.GET).options(options).build();
            final var foreign = new ForeignController();
            mapping.registerMapping(conflict, foreign, ForeignController.class.getMethod("other"));
            final var before = mapping.getHandlerMethods();
            final var outcome = new SpringMvcRefreshHandler(() -> context).afterRedefinition(SOURCES);
            assertFalse(outcome.success());
            assertTrue(outcome.detail().contains("Ambiguous mapping"), outcome.detail());
            assertEquals(before, mapping.getHandlerMethods());
        }
    }

    @Test
    void optionalCallbackLoadsWithoutMvcOnTheClasspath() throws Exception {
        final String name = SpringMvcRefreshHandler.class.getName();
        final ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(final String requested, final boolean resolve)
                throws ClassNotFoundException {
                if (requested.startsWith("org.springframework.web.servlet.")) {
                    throw new ClassNotFoundException(requested);
                }
                if (requested.equals(name)) {
                    synchronized (getClassLoadingLock(requested)) {
                        Class<?> type = findLoadedClass(requested);
                        if (type == null) {
                            try (var stream = getParent().getResourceAsStream(requested.replace('.', '/') + ".class")) {
                                final byte[] bytes = java.util.Objects.requireNonNull(stream).readAllBytes();
                                type = defineClass(requested, bytes, 0, bytes.length);
                            } catch (final java.io.IOException failure) {
                                throw new ClassNotFoundException(requested, failure);
                            }
                        }
                        if (resolve) { resolveClass(type); }
                        return type;
                    }
                }
                return super.loadClass(requested, resolve);
            }
        };
        final Class<?> type = Class.forName(name, true, loader);
        final var callback = (com.triumphinteractive.reload.engine.PostRedefinitionHandler)
            type.getMethod("optional", java.util.function.Supplier.class)
                .invoke(null, (java.util.function.Supplier<Object>) () -> null);
        assertTrue(callback.afterRedefinition(List.of()).success());
    }

    @Test
    void unknownCustomArgumentResolverFailsClosed() {
        try (var context = context()) {
            final var adapter = context.getBean(RequestMappingHandlerAdapter.class);
            adapter.setCustomArgumentResolvers(List.of(new org.springframework.web.method.support
                .HandlerMethodArgumentResolverComposite()));
            assertFalse(SpringMvcRefreshHandler.supports(context));
        }
    }

    @Test
    void unsupportedAdapterFailsClosed() {
        try (var context = context()) {
            context.getBeanFactory().registerSingleton("customAdapter", new RequestMappingHandlerAdapter() { });
            assertFalse(SpringMvcRefreshHandler.supports(context));
            assertFalse(new SpringMvcRefreshHandler(() -> context).afterRedefinition(SOURCES).success());
        }
    }

    @Test
    void unchangedMvcMetadataReloadsWithCustomArgumentResolver() throws Exception {
        try (var context = context()) {
            final MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            context.getBean(RequestMappingHandlerAdapter.class).setCustomArgumentResolvers(List.of(
                new org.springframework.web.method.support.HandlerMethodArgumentResolverComposite()));
            assertFalse(SpringMvcRefreshHandler.supports(context));
            final var refresh = new SpringMvcRefreshHandler(() -> context);
            try (var scope = refresh.beforeRedefinition(SOURCES)) {
                assertNotNull(scope);
                final var outcome = refresh.afterRedefinition(SOURCES);
                assertTrue(outcome.success(), outcome.detail());
                assertTrue(outcome.detail().contains("metadata unchanged"), outcome.detail());
            }
            assertEquals("{\"value\":\"pen:2\"}", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/current/pen?count=2"))
                .andReturn().getResponse().getContentAsString());
        }
    }

    @Test
    void unchangedMvcMetadataReloadsWithMappingSubclass() {
        try (var context = context()) {
            context.getBeanFactory().registerSingleton("customMapping", new RequestMappingHandlerMapping() { });
            assertFalse(SpringMvcRefreshHandler.supports(context));
            final var refresh = new SpringMvcRefreshHandler(() -> context);
            try (var scope = refresh.beforeRedefinition(SOURCES)) {
                assertNotNull(scope);
                final var outcome = refresh.afterRedefinition(SOURCES);
                assertTrue(outcome.success(), outcome.detail());
            }
        }
    }

    @Test
    void changedMvcMetadataWithCustomArgumentResolverFailsClosed() {
        try (var context = context()) {
            context.getBean(RequestMappingHandlerAdapter.class).setCustomArgumentResolvers(List.of(
                new org.springframework.web.method.support.HandlerMethodArgumentResolverComposite()));
            final var refresh = new SpringMvcRefreshHandler(() -> context, changingMetadata());
            try (var scope = refresh.beforeRedefinition(SOURCES)) {
                assertNotNull(scope);
                final var outcome = refresh.afterRedefinition(SOURCES);
                assertFalse(outcome.success());
                assertTrue(outcome.detail().contains("Unsupported Spring MVC"), outcome.detail());
            }
        }
    }

    @Test
    void alreadyDispatchedRequestRepublishesRetainedParameterMetadataAfterEviction() throws Exception {
        try (var context = context(); var executor = Executors.newSingleThreadExecutor()) {
            final var mapping = context.getBean(RequestMappingHandlerMapping.class);
            final var resolver = context.getBean(RequestMappingHandlerAdapter.class).getArgumentResolvers().stream()
                .filter(org.springframework.web.method.annotation.RequestParamMethodArgumentResolver.class::isInstance)
                .findFirst().orElseThrow();
            final var request = new MockHttpServletRequest("GET", "/current/book");
            request.setParameter("count", "3");
            ServletRequestPathUtils.parseAndCache(request);
            final var dispatched = (org.springframework.web.method.HandlerMethod)
                mapping.getHandler(request).getHandler();
            final var cache = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(
                resolver, "namedValueInfoCache");
            resolver.resolveArgument(dispatched.getMethodParameters()[1], null,
                new org.springframework.web.context.request.ServletWebRequest(request), null);
            assertTrue(cache.containsKey(dispatched.getMethodParameters()[1]));
            final CountDownLatch refreshed = new CountDownLatch(1);
            final var inFlight = executor.submit(() -> {
                assertTrue(refreshed.await(5, TimeUnit.SECONDS));
                return resolver.resolveArgument(dispatched.getMethodParameters()[1], null,
                    new org.springframework.web.context.request.ServletWebRequest(request), null);
            });
            final var refresh = new SpringMvcRefreshHandler(() -> context, changingMetadata());
            try (var scope = refresh.beforeRedefinition(SOURCES)) {
                assertNotNull(scope);
                assertTrue(refresh.afterRedefinition(SOURCES).success());
            }
            final var current = (org.springframework.web.method.HandlerMethod)
                mapping.getHandler(request).getHandler();
            assertNotSame(dispatched, current);
            assertFalse(cache.containsKey(current.getMethodParameters()[1]));
            refreshed.countDown();
            assertEquals("3", inFlight.get(5, TimeUnit.SECONDS));
            // Equal keys let the old frame repopulate the cache, so retained handler parameter
            // metadata changes must stay outside in-place refresh.
            assertTrue(cache.containsKey(current.getMethodParameters()[1]));
        }
    }

    @Test
    void staleDeclaredMethodsRepublishCannotHideFreshMappings() throws Exception {
        try (var context = context(); var executor = Executors.newSingleThreadExecutor()) {
            final var mapping = context.getBean(RequestMappingHandlerMapping.class);
            final CountDownLatch discoveryStarted = new CountDownLatch(1);
            final CountDownLatch staleRepublished = new CountDownLatch(1);
            final var inFlight = executor.submit(() -> {
                assertTrue(discoveryStarted.await(5, TimeUnit.SECONDS));
                declaredMethodsCache().put(TestController.class, new java.lang.reflect.Method[0]);
                staleRepublished.countDown();
                return true;
            });
            SpringMvcRefreshHandler.beforeMappingDiscovery = () -> {
                discoveryStarted.countDown();
                try {
                    assertTrue(staleRepublished.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
            };
            try {
                final var refresh = new SpringMvcRefreshHandler(() -> context, changingMetadata());
                try (var scope = refresh.beforeRedefinition(SOURCES)) {
                    assertNotNull(scope);
                    final var outcome = refresh.afterRedefinition(SOURCES);
                    assertTrue(outcome.success(), outcome.detail());
                }
                final var request = new MockHttpServletRequest("GET", "/current/book");
                request.setParameter("count", "4");
                ServletRequestPathUtils.parseAndCache(request);
                final var handler = (org.springframework.web.method.HandlerMethod) mapping.getHandler(request)
                    .getHandler();
                assertEquals(TestController.class.getDeclaredMethod("current", String.class, int.class),
                    handler.getMethod());
            } finally {
                SpringMvcRefreshHandler.beforeMappingDiscovery = () -> { };
                executor.shutdownNow();
            }
            assertTrue(inFlight.get(5, TimeUnit.SECONDS));
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<Class<?>, java.lang.reflect.Method[]> declaredMethodsCache() throws Exception {
        final var field = org.springframework.util.ReflectionUtils.class.getDeclaredField("declaredMethodsCache");
        field.setAccessible(true);
        return (java.util.Map<Class<?>, java.lang.reflect.Method[]>) field.get(null);
    }

    @Test
    void genericInterfaceBridgeAndAddedEndpointRegisterOnce() throws Exception {
        final List<Path> sources = List.of(Path.of("GenericApiController.java"));
        try (var context = genericContext()) {
            final var mapping = context.getBean(RequestMappingHandlerMapping.class);
            final MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            assertEquals("existing:book", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/existing?value=book"))
                .andReturn().getResponse().getContentAsString());
            assertEquals("added", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/added"))
                .andReturn().getResponse().getContentAsString());
            final var refresh = new SpringMvcRefreshHandler(() -> context, changingMetadata());
            try (var scope = refresh.beforeRedefinition(sources)) {
                assertNotNull(scope);
                final var outcome = refresh.afterRedefinition(sources);
                assertTrue(outcome.success(), outcome.detail());
            }
            final var existing = mapping.getHandlerMethods().values().stream()
                .map(org.springframework.web.method.HandlerMethod::getMethod)
                .filter(method -> method.getName().equals("existing"))
                .toList();
            assertEquals(1, existing.size(), existing.toString());
            assertFalse(existing.getFirst().isBridge());
            assertEquals(String.class, existing.getFirst().getParameterTypes()[0]);
            assertEquals("existing:book", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/existing?value=book"))
                .andReturn().getResponse().getContentAsString());
            assertEquals("added", mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/added"))
                .andReturn().getResponse().getContentAsString());
        }
    }

    @Test
    void mvcMetadataCoversAnnotatedHandlerMethodsOnly() {
        final String metadata = SpringMvcRefreshHandler.mvcMetadata(TestController.class).toString();
        assertTrue(metadata.contains("current(") && metadata.contains("RequestParam"), metadata);
        assertEquals(List.of(), SpringMvcRefreshHandler.mvcMetadata(ForeignController.class));
    }

    private static java.util.function.Function<Class<?>, Object> changingMetadata() {
        final var reads = new java.util.concurrent.atomic.AtomicInteger();
        return type -> reads.incrementAndGet();
    }

    private static AnnotationConfigWebApplicationContext context() {
        final var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(MvcConfiguration.class);
        context.refresh();
        return context;
    }

    private static AnnotationConfigWebApplicationContext genericContext() {
        final var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(GenericMvcConfiguration.class);
        context.refresh();
        return context;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class MvcConfiguration {
        @Bean TestController controller() { return new TestController(); }
    }

    @RestController
    static class TestController {
        @GetMapping("/current/{item}")
        public Map<String, String> current(@PathVariable("item") final String item,
                                           @RequestParam("count") final int count) {
            return Map.of("value", item + ":" + count);
        }
    }

    static class ForeignController {
        public String other() { return "foreign"; }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class GenericMvcConfiguration {
        @Bean GenericApiController genericApiController() { return new GenericApiController(); }
    }

    interface Api<T> {
        @GetMapping("/existing")
        String existing(@RequestParam("value") T value);
    }

    @RestController
    static class GenericApiController implements Api<String> {
        @Override
        public String existing(final String value) {
            return "existing:" + value;
        }

        @GetMapping("/added")
        public String added() {
            return "added";
        }
    }
}
