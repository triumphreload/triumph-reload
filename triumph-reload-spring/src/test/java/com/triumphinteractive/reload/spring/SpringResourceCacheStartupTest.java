package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.CachingResourceResolver;
import org.springframework.web.servlet.resource.CachingResourceTransformer;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.servlet.resource.ResourceUrlProvider;
import com.triumphinteractive.reload.engine.EvictionOutcome;

final class SpringResourceCacheStartupTest {
    @Test
    void rejectsOldResolvedResourceAfterPublicationBeforeTransformation(@TempDir final Path directory) throws Exception {
        assertResolutionTransformationRace(directory, false);
    }

    @Test
    void preservesResourceProvenanceAcrossSeparateCaches(@TempDir final Path directory) throws Exception {
        assertResolutionTransformationRace(directory, true);
    }

    private static void assertResolutionTransformationRace(final Path directory, final boolean separateCaches) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources/static"));
        final Path output = Files.createDirectories(directory.resolve("output/static"));
        final Path source = Files.writeString(root.resolve("site.js"), "old");
        Files.writeString(output.resolve("site.js"), "old");
        final java.util.concurrent.CountDownLatch resolved = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch resume = new java.util.concurrent.CountDownLatch(1);
        final AtomicBoolean pause = new AtomicBoolean(true);
        final SpringApplication application = new SpringApplication(BootApplication.class);
        application.setDefaultProperties(Map.of(
            "server.port", "0", "server.address", "127.0.0.1", "spring.main.banner-mode", "off",
            "triumph.reload.attach", "auto", "spring.web.resources.static-locations", output.toUri().toString(),
            "spring.web.resources.chain.cache", "true", "spring.web.resources.chain.strategy.content.enabled", "true",
            "spring.web.resources.chain.strategy.content.paths", "/**"));
        application.addInitializers(context -> context.getBeanFactory().addBeanPostProcessor(
            new org.springframework.beans.factory.config.BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(final Object bean, final String name) {
                    if (bean instanceof SimpleUrlHandlerMapping mapping) {
                        for (final Object candidate : mapping.getUrlMap().values()) {
                            if (candidate instanceof ResourceHttpRequestHandler handler) {
                                final java.util.ArrayList<org.springframework.web.servlet.resource.ResourceTransformer> chain =
                                    new java.util.ArrayList<>();
                                chain.add((request, resource, next) -> {
                                    if (pause.compareAndSet(true, false)) {
                                        resolved.countDown();
                                        try {
                                            assertTrue(resume.await(30, java.util.concurrent.TimeUnit.SECONDS));
                                        } catch (final InterruptedException failure) {
                                            Thread.currentThread().interrupt();
                                            throw new IOException(failure);
                                        }
                                    }
                                    return next.transform(request, resource);
                                });
                                chain.addAll(handler.getResourceTransformers());
                                if (separateCaches) {
                                    chain.replaceAll(transformer -> transformer instanceof CachingResourceTransformer
                                        ? new CachingResourceTransformer(new GenerationResourceCache(new ConcurrentMapCache("separate")))
                                        : transformer);
                                }
                                handler.setResourceTransformers(chain);
                            }
                        }
                    }
                    return bean;
                }
            }));
        try (ServletWebServerApplicationContext context = (ServletWebServerApplicationContext) application.run();
             HttpClient client = HttpClient.newHttpClient()) {
            final String base = "http://127.0.0.1:" + context.getWebServer().getPort();
            final java.util.concurrent.CompletableFuture<HttpResponse<String>> oldRequest = client.sendAsync(
                HttpRequest.newBuilder(URI.create(base + versionedUrl("old"))).GET().build(), HttpResponse.BodyHandlers.ofString());
            try {
                assertTrue(resolved.await(30, java.util.concurrent.TimeUnit.SECONDS));
                Files.writeString(source, "new");
                final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                    () -> context, List.of(root.getParent()), output.getParent()).evict(List.of(source));
                assertTrue(outcome.success(), outcome::detail);
            } finally {
                resume.countDown();
            }
            assertEquals(200, oldRequest.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode());
            for (int lookup = 0; lookup < 2; lookup++) {
                final HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create(base + versionedUrl("new"))).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertEquals("new", response.body());
                assertEquals("W/\"" + org.springframework.util.DigestUtils.md5DigestAsHex(
                    "new".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\"", response.headers().firstValue("ETag").orElseThrow());
            }
        } finally {
            resume.countDown();
        }
    }

    @Test
    void decoratesAndEvictsJdkProxiedMappedHandler(@TempDir final Path directory) throws Exception {
        assertProxiedHandler(directory, true, false);
    }

    @Test
    void rejectsUndecoratedJdkProxiedHandlerBeforePublication(@TempDir final Path directory) throws Exception {
        assertProxiedHandler(directory, false, false);
    }

    @Test
    void rejectsOpaqueJdkProxiedHandlerBeforePublication(@TempDir final Path directory) throws Exception {
        assertProxiedHandler(directory, false, true);
    }

    @Test
    void opaqueProxiedControllerInMappingDoesNotFailStartup() {
        final org.springframework.aop.framework.ProxyFactory factory = new org.springframework.aop.framework.ProxyFactory();
        factory.setTarget((org.springframework.web.servlet.mvc.Controller) (request, response) -> null);
        factory.setInterfaces(org.springframework.web.servlet.mvc.Controller.class);
        factory.setOpaque(true);
        final Object proxy = factory.getProxy();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().addBeanPostProcessor(new SpringResourceCachePostProcessor());
            context.registerBean("mapping", SimpleUrlHandlerMapping.class, () -> {
                final SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
                mapping.setUrlMap(Map.of("/controller", proxy));
                return mapping;
            });
            context.refresh();
            assertTrue(context.isActive());
        }
    }

    private static void assertProxiedHandler(final Path directory, final boolean decorate, final boolean opaque) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("site.js"), "new");
        final Path published = Files.writeString(output.resolve("site.js"), "old");
        final ResourceHttpRequestHandler target = new ResourceHttpRequestHandler();
        target.setResourceResolvers(List.of(new CachingResourceResolver(new ConcurrentMapCache("resources"))));
        target.afterPropertiesSet();
        final org.springframework.aop.framework.ProxyFactory factory = new org.springframework.aop.framework.ProxyFactory();
        factory.setTarget(target);
        factory.setInterfaces(org.springframework.web.HttpRequestHandler.class);
        factory.setOpaque(opaque);
        final Object proxy = factory.getProxy();
        assertTrue(java.lang.reflect.Proxy.isProxyClass(proxy.getClass()));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            if (decorate) {
                context.getBeanFactory().addBeanPostProcessor(new SpringResourceCachePostProcessor());
                context.registerBean("mapping", SimpleUrlHandlerMapping.class, () -> {
                    final SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
                    mapping.setUrlMap(Map.of("/**", proxy));
                    return mapping;
                });
            } else {
                final SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
                mapping.setDefaultHandler(proxy);
                context.getBeanFactory().registerSingleton("mapping", mapping);
            }
            context.getBeanFactory().registerSingleton("proxiedHandler", proxy);
            context.refresh();
            final org.springframework.cache.Cache cache = ((CachingResourceResolver) target.getResourceResolvers().getFirst()).getCache();
            cache.get("cached", String.class);
            cache.put("cached", "old");
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(() -> context, List.of(root), output).evict(List.of(source));
            assertEquals(decorate, outcome.success(), outcome::detail);
            assertEquals(decorate ? "new" : "old", Files.readString(published));
            if (decorate) {
                assertInstanceOf(GenerationResourceCache.class, cache);
                assertEquals(null, cache.get("cached", String.class));
                assertTrue(outcome.detail().contains("Cleared 1"), outcome::detail);
            }
        }
    }

    @Test
    void decoratesBootDefaultChainBeforeServerStartsAndRefreshesHashedUrls(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources/static"));
        final Path output = Files.createDirectories(directory.resolve("output/static"));
        final Path source = Files.writeString(root.resolve("site.js"), "old");
        Files.writeString(output.resolve("site.js"), "old");
        final SpringApplication application = new SpringApplication(BootApplication.class);
        application.setDefaultProperties(Map.of(
            "server.port", "0", "server.address", "127.0.0.1", "spring.main.banner-mode", "off",
            "triumph.reload.attach", "auto", "spring.web.resources.static-locations", output.toUri().toString(),
            "spring.web.resources.chain.cache", "true", "spring.web.resources.chain.strategy.content.enabled", "true",
            "spring.web.resources.chain.strategy.content.paths", "/**"));
        try (ServletWebServerApplicationContext context = (ServletWebServerApplicationContext) application.run()) {
            assertTrue(context.getBean(AtomicBoolean.class).get(), "decorators must precede server start");
            final ResourceUrlProvider provider = context.getBean(ResourceUrlProvider.class);
            final ResourceHttpRequestHandler handler = provider.getHandlerMap().get("/**");
            final CachingResourceResolver resolver = (CachingResourceResolver) handler.getResourceResolvers().getFirst();
            final CachingResourceTransformer transformer = (CachingResourceTransformer) handler.getResourceTransformers().getFirst();
            assertInstanceOf(GenerationResourceCache.class, resolver.getCache());
            assertSame(resolver.getCache(), transformer.getCache());
            final String oldUrl = provider.getForLookupPath("/site.js");
            assertEquals(versionedUrl("old"), oldUrl);
            try (HttpClient client = HttpClient.newHttpClient()) {
                assertEquals("old", get(client, context, oldUrl));
                Files.writeString(source, "new");
                final EvictionOutcome result = new SpringResourceEvictionHandler(
                    () -> context, List.of(root.getParent()), output.getParent()).evict(List.of(source));
                assertTrue(result.success(), result::detail);
                final String newUrl = provider.getForLookupPath("/site.js");
                assertEquals(versionedUrl("new"), newUrl);
                assertEquals("new", get(client, context, newUrl));
                assertEquals(newUrl, provider.getForLookupPath("/site.js"));
                assertSame(resolver, handler.getResourceResolvers().getFirst());
            }
        }
    }

    @Test
    void leavesUndecoratedLiveChainUntouchedAndFailsBeforePublication(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("site.js"), "new");
        final Path published = Files.writeString(output.resolve("site.js"), "old");
        final ConcurrentMapCache cache = new ConcurrentMapCache("resources");
        final CachingResourceResolver resolver = new CachingResourceResolver(cache);
        final ResourceHttpRequestHandler handler = new ResourceHttpRequestHandler();
        handler.setResourceResolvers(List.of(resolver));
        handler.afterPropertiesSet();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
            mapping.setDefaultHandler(handler);
            context.getBeanFactory().registerSingleton("resourceMapping", mapping);
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(() -> context, List.of(root), output)
                .evict(List.of(source));
            assertFalse(result.success(), result::detail);
            assertFalse(result.terminal(), result::detail);
            assertTrue(result.detail().contains("not decorated at initialization"), result::detail);
            assertSame(cache, resolver.getCache());
            assertSame(resolver, handler.getResourceResolvers().getFirst());
            assertEquals("old", Files.readString(published));
        }
    }

    @Test
    void decoratesHandlerBeansBeforeInitializationAndPreservesContentCodings() {
        final ConcurrentMapCache cache = new ConcurrentMapCache("resources");
        final CachingResourceResolver original = new CachingResourceResolver(cache);
        original.setContentCodings(List.of("gzip"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().addBeanPostProcessor(new SpringResourceCachePostProcessor());
            context.registerBean("resources", ResourceHttpRequestHandler.class, () -> {
                final ResourceHttpRequestHandler handler = new ResourceHttpRequestHandler();
                handler.setResourceResolvers(List.of(original));
                handler.setResourceTransformers(List.of(new CachingResourceTransformer(cache)));
                return handler;
            });
            context.refresh();
            final ResourceHttpRequestHandler handler = context.getBean(ResourceHttpRequestHandler.class);
            final CachingResourceResolver resolver = (CachingResourceResolver) handler.getResourceResolvers().getFirst();
            assertInstanceOf(GenerationResourceCache.class, resolver.getCache());
            assertEquals(List.of("gzip"), resolver.getContentCodings());
            assertSame(resolver.getCache(), ((CachingResourceTransformer) handler.getResourceTransformers().getFirst()).getCache());
            assertSame(cache, original.getCache());
        }
    }

    @Test
    void autoConfigurationIsInertWhenAutoAttachIsDisabled() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "test", Map.of("triumph.reload.attach", "launcher")));
            context.register(SpringResourceCacheAutoConfiguration.class);
            context.refresh();
            assertFalse(context.containsBean("triumphResourceCachePostProcessor"));
        }
    }

    @Test
    void reclaimsRetiredEntriesAfterRepeatedEarlyPublicationFailures(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("site.js"), "new");
        final ConcurrentMapCache delegate = new ConcurrentMapCache("resources");
        final GenerationResourceCache cache = new GenerationResourceCache(delegate);
        final ResourceHttpRequestHandler resourceHandler = new ResourceHttpRequestHandler();
        resourceHandler.setResourceResolvers(List.of(new CachingResourceResolver(cache)));
        resourceHandler.afterPropertiesSet();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("resourceHandler", resourceHandler);
            context.refresh();
            final SpringResourceOutputPublisher publisher = new SpringResourceOutputPublisher(
                List.of(root), output, target -> { }, (input, target) -> { throw new IOException("injected early failure"); });
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(() -> context, publisher);
            for (int attempt = 0; attempt < 5; attempt++) {
                cache.get("refill", String.class);
                cache.put("refill", "old");
                assertEquals(1, delegate.getNativeCache().size());
                final EvictionOutcome result = handler.evict(List.of(source));
                assertFalse(result.success(), result::detail);
                assertTrue(result.detail().contains("injected early failure"), result::detail);
                assertTrue(delegate.getNativeCache().isEmpty(), "retired generation must be reclaimed");
            }
        }
    }

    private static String get(final HttpClient client, final ServletWebServerApplicationContext context, final String path)
        throws IOException, InterruptedException {
        final HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(
            "http://127.0.0.1:" + context.getWebServer().getPort() + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    private static String versionedUrl(final String content) {
        return "/site-" + org.springframework.util.DigestUtils.md5DigestAsHex(
            content.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".js";
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class BootApplication {
        @Bean
        AtomicBoolean initializedBeforeServer() {
            return new AtomicBoolean();
        }

        @Bean
        SmartInitializingSingleton startupProbe(final org.springframework.context.ConfigurableApplicationContext context,
            final AtomicBoolean initializedBeforeServer) {
            return () -> {
                final SimpleUrlHandlerMapping resourceHandlerMapping = context.getBean(
                    "resourceHandlerMapping", SimpleUrlHandlerMapping.class);
                final ResourceHttpRequestHandler handler =
                    (ResourceHttpRequestHandler) resourceHandlerMapping.getHandlerMap().get("/**");
                final CachingResourceResolver resolver = (CachingResourceResolver) handler.getResourceResolvers().getFirst();
                assertInstanceOf(GenerationResourceCache.class, resolver.getCache());
                initializedBeforeServer.set(true);
            };
        }
    }
}
