package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.context.support.ResourceBundleMessageSource;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.core.ReloadListener;

final class SpringResourceEvictionHandlerTest {
    @Test
    void rejectsResolverPutFromBeforePublication(@TempDir final Path directory) throws Exception {
        assertResourceChainRace(directory, false, false);
    }

    @Test
    void rejectsResolverPutFromRolledBackPublication(@TempDir final Path directory) throws Exception {
        assertResourceChainRace(directory, false, true);
    }

    @Test
    void rejectsTransformerPutFromBeforePublication(@TempDir final Path directory) throws Exception {
        assertResourceChainRace(directory, true, false);
    }

    @Test
    void rejectsTransformerPutFromRolledBackPublication(@TempDir final Path directory) throws Exception {
        assertResourceChainRace(directory, true, true);
    }

    @Test
    void isolatesResolverLookupAlreadyRunningAtFirstDiscovery(@TempDir final Path directory) throws Exception {
        assertResourceChainRace(directory, false, false, true);
    }

    @Test
    void isolatesTransformerLookupAlreadyRunningAtFirstDiscovery(@TempDir final Path directory) throws Exception {
        assertResourceChainRace(directory, true, false, true);
    }

    private static void assertResourceChainRace(
        final Path directory, final boolean transformation, final boolean rollback
    ) throws Exception {
        assertResourceChainRace(directory, transformation, rollback, false);
    }

    private static void assertResourceChainRace(
        final Path directory, final boolean transformation, final boolean rollback, final boolean firstDiscovery
    ) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("site.js"), "old");
        final Path published = Files.writeString(output.resolve("site.js"), "old");
        final org.springframework.cache.Cache cache =
            new GenerationResourceCache(new org.springframework.cache.concurrent.ConcurrentMapCache("resources"));
        final org.springframework.web.servlet.resource.CachingResourceResolver resolver =
            new org.springframework.web.servlet.resource.CachingResourceResolver(cache);
        final org.springframework.web.servlet.resource.CachingResourceTransformer transformer =
            new org.springframework.web.servlet.resource.CachingResourceTransformer(cache);
        final PutBoundary boundary = new PutBoundary();
        final java.util.concurrent.atomic.AtomicInteger computations = new java.util.concurrent.atomic.AtomicInteger();
        final org.springframework.web.servlet.resource.ResourceResolver pauseResolver =
            new org.springframework.web.servlet.resource.ResourceResolver() {
                @Override
                public org.springframework.core.io.Resource resolveResource(
                    final jakarta.servlet.http.HttpServletRequest request, final String path,
                    final List<? extends org.springframework.core.io.Resource> locations,
                    final org.springframework.web.servlet.resource.ResourceResolverChain chain
                ) {
                    return chain.resolveResource(request, path, locations);
                }

                @Override
                public String resolveUrlPath(
                    final String path, final List<? extends org.springframework.core.io.Resource> locations,
                    final org.springframework.web.servlet.resource.ResourceResolverChain chain
                ) {
                    final String result = chain.resolveUrlPath(path, locations);
                    computations.incrementAndGet();
                    boundary.pause();
                    return result;
                }
            };
        final org.springframework.web.servlet.resource.ResourceHttpRequestHandler resourceHandler =
            new org.springframework.web.servlet.resource.ResourceHttpRequestHandler();
        resourceHandler.setLocations(List.of(new org.springframework.core.io.FileSystemResource(output.toString() + "/")));
        resourceHandler.setResourceResolvers(List.of(resolver, pauseResolver,
            new org.springframework.web.servlet.resource.VersionResourceResolver().addContentVersionStrategy("/**"),
            new org.springframework.web.servlet.resource.PathResourceResolver()));
        resourceHandler.setResourceTransformers(List.of(transformer));
        resourceHandler.afterPropertiesSet();
        final org.springframework.web.servlet.resource.ResourceUrlProvider provider =
            new org.springframework.web.servlet.resource.ResourceUrlProvider();
        provider.setHandlerMap(java.util.Map.of("/**", resourceHandler));
        final List<org.springframework.core.io.Resource> locations =
            List.of(new org.springframework.core.io.FileSystemResource(output.toString() + "/"));
        final org.springframework.web.servlet.resource.PathResourceResolver pathResolver =
            new org.springframework.web.servlet.resource.PathResourceResolver();
        final org.springframework.web.servlet.resource.ResourceResolverChain pathChain =
            new org.springframework.web.servlet.resource.ResourceResolverChain() {
                @Override
                public org.springframework.core.io.Resource resolveResource(
                    final jakarta.servlet.http.HttpServletRequest request, final String path,
                    final List<? extends org.springframework.core.io.Resource> resourceLocations
                ) {
                    return pathResolver.resolveResource(request, path, resourceLocations, this);
                }

                @Override
                public String resolveUrlPath(
                    final String path, final List<? extends org.springframework.core.io.Resource> resourceLocations
                ) {
                    return pathResolver.resolveUrlPath(path, resourceLocations, this);
                }
            };
        final org.springframework.web.servlet.resource.ResourceTransformerChain transformChain =
            new org.springframework.web.servlet.resource.ResourceTransformerChain() {
                @Override
                public org.springframework.web.servlet.resource.ResourceResolverChain getResolverChain() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public org.springframework.core.io.Resource transform(
                    final jakarta.servlet.http.HttpServletRequest request, final org.springframework.core.io.Resource input
                ) throws IOException {
                    final byte[] bytes = input.getContentAsByteArray();
                    computations.incrementAndGet();
                    boundary.pause();
                    return new org.springframework.web.servlet.resource.TransformedResource(input, bytes);
                }
            };
        final java.util.concurrent.Callable<String> lookup = () -> transformation
            ? transformer.transform(null, resolver.resolveResource(null, "site.js", locations, pathChain), transformChain)
                .getContentAsString(StandardCharsets.UTF_8)
            : provider.getForLookupPath("/site.js");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
             java.util.concurrent.ExecutorService requests = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            context.getBeanFactory().registerSingleton("resourceUrlProvider", provider);
            context.refresh();
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(() -> context, List.of(root), output);
            if (!firstDiscovery) {
                assertTrue(handler.evict(List.of(source)).success());
            }
            Files.writeString(source, "new");
            final AtomicReference<java.util.concurrent.Future<String>> pending = new AtomicReference<>();
            if (rollback) {
                context.getBeanFactory().registerSingleton("failOnce", new ReloadableResourceBundleMessageSource() {
                    private boolean fail = true;

                    @Override
                    public void clearCache() {
                        if (fail) {
                            fail = false;
                            pending.set(requests.submit(lookup));
                            boundary.awaitComputed();
                            throw new IllegalStateException("injected eviction failure");
                        }
                    }
                });
            } else {
                pending.set(requests.submit(lookup));
                boundary.awaitComputed();
            }
            try {
                final EvictionOutcome result = handler.evict(List.of(source));
                assertEquals(!rollback, result.success(), result::detail);
                assertFalse(result.terminal(), result::detail);
            } finally {
                boundary.resume.countDown();
            }
            final String interruptedValue = pending.get().get(10, TimeUnit.SECONDS);
            final String interruptedContent = rollback ? "new" : "old";
            final String expectedContent = rollback ? "old" : "new";
            assertEquals(transformation ? interruptedContent : versionedUrl(interruptedContent), interruptedValue);
            assertEquals(expectedContent, Files.readString(published));
            assertEquals(transformation ? expectedContent : versionedUrl(expectedContent), lookup.call());
            final int afterMiss = computations.get();
            assertEquals(transformation ? expectedContent : versionedUrl(expectedContent), lookup.call());
            assertEquals(afterMiss, computations.get(), "second lookup must use the cache");
        } finally {
            boundary.resume.countDown();
        }
    }

    private static String versionedUrl(final String content) {
        return "/site-" + org.springframework.util.DigestUtils.md5DigestAsHex(content.getBytes(StandardCharsets.UTF_8)) + ".js";
    }

    private static final class PutBoundary {
        private final CountDownLatch computed = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        void pause() {
            computed.countDown();
            try {
                assertTrue(resume.await(10, TimeUnit.SECONDS), "lookup was not resumed");
            } catch (final InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }

        void awaitComputed() {
            try {
                assertTrue(computed.await(10, TimeUnit.SECONDS), "lookup never reached cache-put boundary");
            } catch (final InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }
    }

    @Test
    void publishesWithMvcUnavailableToTheApplicationClassLoader(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("site.js"), "new");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setClassLoader(new ClassLoader(context.getClassLoader()) {
                @Override
                protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("org.springframework.web.servlet.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(() -> context, List.of(root), output)
                .evict(List.of(source));
            assertTrue(result.success(), result::detail);
            assertEquals("new", Files.readString(output.resolve("site.js")));
        }
    }

    @Test
    void refusesUnknownCacheWrappersBeforePublishing(@TempDir final Path directory) throws Exception {
        final org.springframework.cache.Cache cache = new org.springframework.cache.support.NoOpCache("opaque");
        assertUnsupportedResourceComponent(directory,
            new org.springframework.web.servlet.resource.CachingResourceResolver(cache));
    }

    @Test
    void refusesProxiedResolversBeforePublishing(@TempDir final Path directory) throws Exception {
        final org.springframework.web.servlet.resource.ResourceResolver target =
            new org.springframework.web.servlet.resource.CachingResourceResolver(
                new org.springframework.cache.concurrent.ConcurrentMapCache("resources"));
        final org.springframework.web.servlet.resource.ResourceResolver proxy =
            (org.springframework.web.servlet.resource.ResourceResolver) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {org.springframework.web.servlet.resource.ResourceResolver.class},
                (instance, method, arguments) -> method.invoke(target, arguments));
        assertUnsupportedResourceComponent(directory, proxy);
    }

    private static void assertUnsupportedResourceComponent(
        final Path directory, final org.springframework.web.servlet.resource.ResourceResolver resolver
    ) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("site.js"), "new");
        final Path published = Files.writeString(output.resolve("site.js"), "old");
        final org.springframework.web.servlet.resource.ResourceHttpRequestHandler resourceHandler =
            new org.springframework.web.servlet.resource.ResourceHttpRequestHandler();
        resourceHandler.setResourceResolvers(List.of(resolver, new org.springframework.web.servlet.resource.PathResourceResolver()));
        resourceHandler.afterPropertiesSet();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("resources", resourceHandler);
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(() -> context, List.of(root), output)
                .evict(List.of(source));
            assertFalse(result.success(), result::detail);
            assertFalse(result.terminal(), result::detail);
            assertEquals("old", Files.readString(published));
        }
    }

    @Test
    void refreshesContentVersionedResourceUrls(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output/static"));
        final Path source = Files.writeString(root.resolve("site.js"), "alert('new');");
        Files.writeString(output.resolve("site.js"), "alert('old');");
        final org.springframework.cache.concurrent.ConcurrentMapCache cache =
            new org.springframework.cache.concurrent.ConcurrentMapCache("resources");
        final org.springframework.web.servlet.resource.ResourceHttpRequestHandler resourceHandler =
            new org.springframework.web.servlet.resource.ResourceHttpRequestHandler();
        resourceHandler.setLocations(List.of(new org.springframework.core.io.FileSystemResource(output.toString() + "/")));
        resourceHandler.setResourceResolvers(List.of(
            new org.springframework.web.servlet.resource.CachingResourceResolver(new GenerationResourceCache(cache)),
            new org.springframework.web.servlet.resource.VersionResourceResolver().addContentVersionStrategy("/**"),
            new org.springframework.web.servlet.resource.PathResourceResolver()));
        resourceHandler.afterPropertiesSet();
        final org.springframework.web.servlet.resource.ResourceUrlProvider provider =
            new org.springframework.web.servlet.resource.ResourceUrlProvider();
        provider.setHandlerMap(java.util.Map.of("/**", resourceHandler));
        final String oldUrl = provider.getForLookupPath("/site.js");
        assertTrue(oldUrl != null && !oldUrl.equals("/site.js"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("resourceUrlProvider", provider);
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(List.of(source));
            assertTrue(result.success(), result::detail);
            final String expected = "/site-" + org.springframework.util.DigestUtils.md5DigestAsHex(
                Files.readAllBytes(source)) + ".js";
            assertEquals(expected, provider.getForLookupPath("/site.js"));
        }
    }

    @Test
    void reconcilesEveryResourceChainCacheAfterAPartialClearFailure(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output/static"));
        final Path source = Files.writeString(root.resolve("site.js"), "alert('new');");
        Files.writeString(output.resolve("site.js"), "alert('old');");
        final java.util.concurrent.atomic.AtomicBoolean failNextClear = new java.util.concurrent.atomic.AtomicBoolean(true);
        final FailFirstClearCache first = new FailFirstClearCache("first", failNextClear);
        final FailFirstClearCache second = new FailFirstClearCache("second", failNextClear);
        first.put("site.js", "new");
        second.put("site.js", "new");
        final org.springframework.web.servlet.resource.ResourceHttpRequestHandler resourceHandler =
            new org.springframework.web.servlet.resource.ResourceHttpRequestHandler();
        resourceHandler.setLocations(List.of(new org.springframework.core.io.FileSystemResource(output.toString() + "/")));
        resourceHandler.setResourceResolvers(List.of(
            new org.springframework.web.servlet.resource.CachingResourceResolver(new GenerationResourceCache(first)),
            new org.springframework.web.servlet.resource.CachingResourceResolver(new GenerationResourceCache(second)),
            new org.springframework.web.servlet.resource.PathResourceResolver()));
        resourceHandler.afterPropertiesSet();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("resourceHandler", resourceHandler);
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output.getParent()).evict(List.of(source));
            assertFalse(result.success());
            assertFalse(result.terminal(), result::detail);
        }
        assertEquals("alert('old');", Files.readString(output.resolve("site.js")));
        assertTrue(first.getNativeCache().isEmpty(), "first resource-chain cache must be reconciled");
        assertTrue(second.getNativeCache().isEmpty(), "second resource-chain cache must be reconciled");
    }

    @Test
    void reconcilesTemplateCacheWhenAResourceChainClearFails(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path template = Files.writeString(root.resolve("page.html"), "<h1>new</h1>");
        final Path published = Files.writeString(output.resolve("page.html"), "<h1>old</h1>");
        final FailFirstClearCache failing = new FailFirstClearCache(
            "resources", new java.util.concurrent.atomic.AtomicBoolean(true));
        final org.springframework.web.servlet.resource.ResourceHttpRequestHandler resourceHandler =
            new org.springframework.web.servlet.resource.ResourceHttpRequestHandler();
        resourceHandler.setLocations(List.of(new org.springframework.core.io.FileSystemResource(output.toString() + "/")));
        resourceHandler.setResourceResolvers(List.of(
            new org.springframework.web.servlet.resource.CachingResourceResolver(new GenerationResourceCache(failing)),
            new org.springframework.web.servlet.resource.PathResourceResolver()));
        resourceHandler.afterPropertiesSet();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final RepopulatingTemplateEngine engine = new RepopulatingTemplateEngine(published);
            context.getBeanFactory().registerSingleton("resourceHandler", resourceHandler);
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(List.of(template));
            assertFalse(result.success());
            assertFalse(result.terminal(), result::detail);
            assertTrue(engine.clears >= 1, "template cache must be reconciled after rollback");
            assertEquals("<h1>old</h1>", engine.cached);
        }
        assertEquals("<h1>old</h1>", Files.readString(published));
    }

    static final class FailFirstClearCache extends org.springframework.cache.concurrent.ConcurrentMapCache {
        private final java.util.concurrent.atomic.AtomicBoolean failNextClear;

        FailFirstClearCache(final String name, final java.util.concurrent.atomic.AtomicBoolean failNextClear) {
            super(name);
            this.failNextClear = failNextClear;
        }

        @Override
        public void clear() {
            if (failNextClear.compareAndSet(true, false)) {
                throw new IllegalStateException("cache eviction failed");
            }
            super.clear();
        }
    }

    @Test
    void publishesChangedResourceBeforeEvictingCaches(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        final byte[] changed = {(byte) 0, (byte) 255, (byte) 42};
        Files.write(source, changed);
        Files.writeString(output, "message=original");

        try (AnnotationConfigApplicationContext context = messageSourceContext()) {
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));

            assertTrue(outcome.success(), outcome::detail);
            assertArrayEquals(changed, Files.readAllBytes(output));
        }
    }

    @Test
    void publishesTemplateAndClearsOptionalTemplateEngine(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path outputRoot = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path template = sourceRoot.resolve("templates/page.html");
        Files.createDirectories(template.getParent());
        Files.writeString(template, "<h1>new</h1>");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final StubTemplateEngine engine = new StubTemplateEngine();
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();

            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputRoot).evict(List.of(template));

            assertTrue(result.success(), result::detail);
            assertEquals(1, engine.clears);
            assertEquals("<h1>new</h1>", Files.readString(outputRoot.resolve("templates/page.html")));
        }
    }

    @Test
    void templateClearDoesNotHideMissingMessageCache(@TempDir final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path messages = root.resolve("messages.properties");
        final Path template = root.resolve("templates/page.html");
        Files.createDirectories(template.getParent());
        Files.createDirectories(output.resolve("templates"));
        Files.writeString(messages, "greeting=new");
        Files.writeString(template, "<h1>new</h1>");
        Files.writeString(output.resolve("messages.properties"), "greeting=old");
        Files.writeString(output.resolve("templates/page.html"), "<h1>old</h1>");
        final java.util.Properties cached = new java.util.Properties();
        cached.setProperty("greeting", "cached-old");
        final ResourceBundleMessageSource bundle = new ResourceBundleMessageSource();
        bundle.setCommonMessages(cached);
        assertEquals("cached-old", bundle.getMessage("greeting", null, Locale.ROOT));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final RepopulatingTemplateEngine engine = new RepopulatingTemplateEngine(
                output.resolve("templates/page.html"));
            context.getBeanFactory().registerSingleton("messageSource", bundle);
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();

            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(List.of(messages, template));

            assertFalse(result.success());
            assertTrue(result.detail().contains("No ReloadableResourceBundleMessageSource"), result::detail);
            assertEquals(2, engine.clears);
            assertEquals("<h1>old</h1>", engine.cached);
            assertEquals("cached-old", bundle.getMessage("greeting", null, Locale.ROOT));
        }
        assertEquals("greeting=old", Files.readString(output.resolve("messages.properties")));
        assertEquals("<h1>old</h1>", Files.readString(output.resolve("templates/page.html")));
    }

    @Test
    void ancestorNamedI18nDoesNotMakeStaticPropertiesLocalization(@TempDir final Path directory) throws Exception {
        final Path resources = Files.createDirectories(directory.resolve("i18n/app/src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path properties = resources.resolve("static/site.properties");
        final Path template = resources.resolve("templates/page.html");
        Files.createDirectories(properties.getParent());
        Files.createDirectories(template.getParent());
        Files.createDirectories(output.resolve("static"));
        Files.createDirectories(output.resolve("templates"));
        Files.writeString(properties, "color=new");
        Files.writeString(template, "<h1>new</h1>");
        Files.writeString(output.resolve("static/site.properties"), "color=old");
        Files.writeString(output.resolve("templates/page.html"), "<h1>old</h1>");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final StubTemplateEngine engine = new StubTemplateEngine();
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();

            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(resources), output).evict(List.of(properties, template));

            assertTrue(result.success(), result::detail);
            assertEquals(1, engine.clears);
        }
        assertEquals("color=new", Files.readString(output.resolve("static/site.properties")));
        assertEquals("<h1>new</h1>", Files.readString(output.resolve("templates/page.html")));
    }

    @Test
    void templateCacheFailureRestoresPreviousOutput(@TempDir final Path directory) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path template = root.resolve("templates/page.html");
        Files.createDirectories(template.getParent());
        Files.createDirectories(output.resolve("templates"));
        Files.writeString(template, "new");
        Files.writeString(output.resolve("templates/page.html"), "old");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("templateEngine", new FailingTemplateEngine());
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(List.of(template));
            assertFalse(result.success());
            assertEquals("old", Files.readString(output.resolve("templates/page.html")));
        }
    }

    @Test
    void publishesStaticWebFilesWithoutOptionalCaches(@TempDir final Path directory) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path css = root.resolve("static/site.css");
        final Path js = root.resolve("public/site.js");
        Files.createDirectories(css.getParent());
        Files.createDirectories(js.getParent());
        Files.writeString(css, "body {}");
        Files.writeString(js, "alert(1)");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(List.of(css, js));
            assertTrue(result.success(), result::detail);
            assertEquals("body {}", Files.readString(output.resolve("static/site.css")));
            assertEquals("alert(1)", Files.readString(output.resolve("public/site.js")));
        }
    }

    @Test
    void publishesEveryPresentationTypeWithoutOptionalCaches(@TempDir final Path directory) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final List<String> names = List.of("page.htm", "data.gson", "logo.png", "photo.jpg", "photo.jpeg",
            "icon.gif", "icon.svg", "icon.ico", "font.woff", "font.woff2", "font.ttf", "site.map",
            "UPPER.PNG", "site.css");
        final List<Path> sources = names.stream().map(name -> root.resolve("static/" + name)).toList();
        Files.createDirectories(root.resolve("static"));
        for (final Path source : sources) {
            Files.writeString(source, source.getFileName().toString());
        }
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(sources);
            assertTrue(result.success(), result::detail);
            for (final Path source : sources) {
                assertEquals(Files.readString(source), Files.readString(output.resolve("static")
                    .resolve(source.getFileName())));
            }
        }
    }

    @Test
    void deletesStaticImageWithoutOptionalCaches(@TempDir final Path directory) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output/static"));
        final Path oldImage = Files.writeString(output.resolve("logo.png"), "old");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), directory.resolve("output")).evict(List.of(root.resolve("static/logo.png")));
            assertTrue(result.success(), result::detail);
            assertFalse(Files.exists(oldImage));
        }
    }

    @Test
    void clearsHtmTemplatesButNotStaticFiles(@TempDir final Path directory) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path css = Files.writeString(root.resolve("site.css"), "new");
        final Path png = Files.writeString(root.resolve("logo.png"), "new");
        final Path htm = Files.writeString(root.resolve("page.HTM"), "new");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final StubTemplateEngine engine = new StubTemplateEngine();
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output);
            assertTrue(handler.evict(List.of(css, png)).success());
            assertEquals(0, engine.clears);
            assertTrue(handler.evict(List.of(htm)).success());
            assertEquals(1, engine.clears);
        }
    }

    @Test
    void reconcilesTemplateThatMutatesThenThrows(@TempDir final Path directory) throws IOException {
        assertTemplateReconciliation(directory, false);
    }

    @Test
    void reportsTerminalFailureWhenTemplateReconciliationThrows(@TempDir final Path directory) throws IOException {
        assertTemplateReconciliation(directory, true);
    }

    private static void assertTemplateReconciliation(final Path directory, final boolean failAgain) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(root.resolve("page.html"), "new");
        final Path published = Files.writeString(output.resolve("page.html"), "old");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final MutatingTemplateEngine engine = new MutatingTemplateEngine(published, failAgain);
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();
            final EvictionOutcome result = new SpringResourceEvictionHandler(
                () -> context, List.of(root), output).evict(List.of(source));
            assertFalse(result.success());
            assertEquals(failAgain, result.terminal(), result::detail);
            assertEquals(2, engine.clears);
            assertEquals("old", Files.readString(published));
            assertEquals("old", engine.cached);
        }
    }

    public static final class MutatingTemplateEngine {
        private final Path published;
        private final boolean failAgain;
        int clears;
        String cached;

        MutatingTemplateEngine(final Path published, final boolean failAgain) {
            this.published = published;
            this.failAgain = failAgain;
        }

        public void clearTemplateCache() {
            clears++;
            try {
                cached = Files.readString(published);
            } catch (final IOException failure) {
                throw new IllegalStateException(failure);
            }
            if (clears == 1 || failAgain) {
                throw new IllegalStateException("cache eviction failed");
            }
        }
    }

    public static final class StubTemplateEngine {
        int clears;

        public void clearTemplateCache() {
            clears++;
        }
    }

    public static final class RepopulatingTemplateEngine {
        private final Path published;
        private String cached = "none";
        private int clears;

        private RepopulatingTemplateEngine(final Path published) {
            this.published = published;
        }

        public void clearTemplateCache() {
            clears++;
            try {
                cached = Files.readString(published);
            } catch (final IOException exception) {
                throw new IllegalStateException(exception);
            }
        }
    }

    public static final class FailingTemplateEngine {
        public void clearTemplateCache() {
            throw new IllegalStateException("cache eviction failed");
        }
    }

    @Test
    void removesRuntimeOutputForSuccessfulSourceDeletion(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        Files.writeString(output, "message=obsolete");

        try (AnnotationConfigApplicationContext context = messageSourceContext()) {
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));

            assertTrue(outcome.success(), outcome::detail);
            assertFalse(Files.exists(output));
        }
    }

    @Test
    void restoresExactOutputBytesWhenEvictionFails(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        final byte[] original = {(byte) 0, (byte) 255, (byte) 42};
        Files.write(source, "message=changed".getBytes(StandardCharsets.UTF_8));
        Files.write(output, original);

        try (AnnotationConfigApplicationContext context = failingMessageSourceContext()) {
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));
            assertFalse(outcome.success());
        }

        assertArrayEquals(original, Files.readAllBytes(output));
    }

    @Test
    void deletesNewOutputWhenEvictionFails(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("nested/messages.properties");
        final Path output = outputDirectory.resolve("nested/messages.properties");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "message=changed");

        try (AnnotationConfigApplicationContext context = failingMessageSourceContext()) {
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));
            assertFalse(outcome.success());
        }

        assertFalse(Files.exists(output));
    }

    @Test
    void restoresPriorOutputBytesWhenCacheLookupFails(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        final byte[] original = {(byte) 0, (byte) 255, (byte) 42};
        Files.writeString(source, "message=changed");
        Files.write(output, original);

        try (CacheLookupFailingApplicationContext context = new CacheLookupFailingApplicationContext()) {
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));
            assertFalse(outcome.success());
        }

        assertArrayEquals(original, Files.readAllBytes(output));
    }

    @Test
    void failsForAnUnmappedResource(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path unmapped = temporaryDirectory.resolve("unmapped.properties");
        Files.writeString(unmapped, "message=changed");

        final EvictionOutcome outcome = new SpringResourceEvictionHandler(
            AnnotationConfigApplicationContext::new, List.of(sourceRoot), outputDirectory).evict(List.of(unmapped));

        assertFalse(outcome.success());
        assertTrue(outcome.detail().contains("No runtime resource output mapping exists"), outcome::detail);
    }

    @Test
    void clearsEveryReloadableMessageSourceCacheAndReportsTheirCount(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        Files.writeString(source, "message=changed");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("first", ReloadableResourceBundleMessageSource.class);
            context.registerBean("second", ReloadableResourceBundleMessageSource.class);
            context.refresh();

            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));

            assertTrue(outcome.success(), outcome::detail);
            assertEquals(2, outcome.clearedCacheCount());
            assertTrue(outcome.detail().contains("Cleared 2"), outcome::detail);
        }
    }

    @Test
    void restoresPriorOutputWhenNoCacheIsEvicted(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        final byte[] original = {(byte) 0, (byte) 255, (byte) 42};
        Files.writeString(source, "message=changed");
        Files.write(output, original);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();

            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));

            assertFalse(outcome.success());
            assertEquals(0, outcome.clearedCacheCount());
            assertTrue(outcome.detail().contains("No ReloadableResourceBundleMessageSource"), outcome::detail);
        }
        assertArrayEquals(original, Files.readAllBytes(output));
    }

    @Test
    void deletesNewOutputWhenNoCacheIsEvicted(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        Files.writeString(source, "message=changed");

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();

            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));

            assertFalse(outcome.success());
        }

        assertFalse(Files.exists(output));
    }

    @Test
    void reconcilesEveryOwningCacheAfterPartialClearAndConcurrentRead(@TempDir final Path directory) throws Exception {
        assertPartialClearRollback(directory, false);
    }

    @Test
    void reconcilesEveryOwningCacheAfterPartialClearAndConcurrentReadOfDeletion(@TempDir final Path directory)
        throws Exception {
        assertPartialClearRollback(directory, true);
    }

    @Test
    void reportsTerminalFailureWhenCacheReconciliationFails(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        Files.writeString(source, "message=new");
        Files.writeString(outputDirectory.resolve("messages.properties"), "message=old");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("alwaysFailing", AlwaysFailingMessageSource.class);
            context.refresh();

            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));

            assertFalse(outcome.success());
            assertTrue(outcome.terminal());
            assertEquals("message=old", Files.readString(outputDirectory.resolve("messages.properties")));
        }
    }

    @Test
    void reportsTerminalFailureWhenPartialEditPublicationCannotRollBack(@TempDir final Path directory)
        throws IOException {
        assertPartialPublicationRollbackFailure(directory, false);
    }

    @Test
    void reportsTerminalFailureWhenPartialDeletePublicationCannotRollBack(@TempDir final Path directory)
        throws IOException {
        assertPartialPublicationRollbackFailure(directory, true);
    }

    @Test
    void reportsTerminalFailureWhenZeroCacheEditCannotRollBack(@TempDir final Path directory) throws IOException {
        assertZeroCacheRollbackFailure(directory, false);
    }

    @Test
    void reportsTerminalFailureWhenZeroCacheDeleteCannotRollBack(@TempDir final Path directory) throws IOException {
        assertZeroCacheRollbackFailure(directory, true);
    }

    @Test
    void reportsTerminalFailureWhenPartialEditPublicationHasUncheckedRollbackFailure(@TempDir final Path directory)
        throws IOException {
        assertPartialPublicationUncheckedRollbackFailure(directory, false);
    }

    @Test
    void reportsTerminalFailureWhenPartialDeletePublicationHasUncheckedRollbackFailure(@TempDir final Path directory)
        throws IOException {
        assertPartialPublicationUncheckedRollbackFailure(directory, true);
    }

    @Test
    void reportsTerminalFailureWhenZeroCacheEditHasUncheckedRollbackFailure(@TempDir final Path directory)
        throws IOException {
        assertZeroCacheUncheckedRollbackFailure(directory, false);
    }

    @Test
    void reportsTerminalFailureWhenZeroCacheDeleteHasUncheckedRollbackFailure(@TempDir final Path directory)
        throws IOException {
        assertZeroCacheUncheckedRollbackFailure(directory, true);
    }

    private static void assertPartialPublicationUncheckedRollbackFailure(final Path directory, final boolean deletion)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        final Path secondSource = sourceRoot.resolve("labels.properties");
        final Path secondOutput = outputDirectory.resolve("labels.properties");
        if (!deletion) {
            Files.writeString(source, "message=new");
            Files.writeString(secondSource, "label=new");
        }
        Files.writeString(output, "message=old");
        Files.writeString(secondOutput, "label=old");
        final Path unmapped = directory.resolve("unmapped.properties");
        Files.writeString(unmapped, "message=unmapped");
        final SpringResourceOutputPublisher publisher = uncheckedRollbackFailingPublisher(sourceRoot, outputDirectory);
        final List<Path> resources = List.of(source, secondSource, unmapped);

        final EvictionOutcome outcome = new SpringResourceEvictionHandler(
            AnnotationConfigApplicationContext::new, publisher).evict(resources);

        assertUncheckedRollbackTerminal(sourceRoot, outputDirectory, outcome, resources);
        assertTrue(outcome.detail().contains("No runtime resource output mapping exists"), outcome::detail);
        assertTrue(outcome.detail().contains("additional rollback failure"), outcome::detail);
    }

    private static void assertZeroCacheUncheckedRollbackFailure(final Path directory, final boolean deletion)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        final Path secondSource = sourceRoot.resolve("labels.properties");
        final Path secondOutput = outputDirectory.resolve("labels.properties");
        if (!deletion) {
            Files.writeString(source, "message=new");
            Files.writeString(secondSource, "label=new");
        }
        Files.writeString(output, "message=old");
        Files.writeString(secondOutput, "label=old");
        final SpringResourceOutputPublisher publisher = uncheckedRollbackFailingPublisher(sourceRoot, outputDirectory);
        final List<Path> resources = List.of(source, secondSource);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();

            final EvictionOutcome outcome = new SpringResourceEvictionHandler(() -> context, publisher).evict(resources);

            assertUncheckedRollbackTerminal(sourceRoot, outputDirectory, outcome, resources);
            assertTrue(outcome.detail().contains("No ReloadableResourceBundleMessageSource"), outcome::detail);
            assertTrue(outcome.detail().contains("additional rollback failure"), outcome::detail);
        }
    }

    private static void assertUncheckedRollbackTerminal(
        final Path sourceRoot,
        final Path outputDirectory,
        final EvictionOutcome outcome,
        final List<Path> resources
    ) {
        assertFalse(outcome.success());
        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("injected unchecked rollback failure"), outcome::detail);
        assertEngineBecomesUnrecoverable(sourceRoot, outputDirectory, outcome, resources);
    }

    private static void assertPartialPublicationRollbackFailure(final Path directory, final boolean deletion)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        if (!deletion) {
            Files.writeString(source, "message=new");
        }
        Files.writeString(output, "message=old");
        final Path unmapped = directory.resolve("unmapped.properties");
        Files.writeString(unmapped, "message=unmapped");
        final SpringResourceOutputPublisher publisher = rollbackFailingPublisher(sourceRoot, outputDirectory);

        final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(
            AnnotationConfigApplicationContext::new, publisher);
        final List<Path> resources = List.of(source, unmapped);
        final EvictionOutcome outcome = handler.evict(resources);

        assertFalse(outcome.success());
        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("injected rollback failure"), outcome::detail);
        assertTrue(outcome.detail().contains("No runtime resource output mapping exists"), outcome::detail);
        assertEngineBecomesUnrecoverable(sourceRoot, outputDirectory, outcome, resources);
    }

    private static void assertZeroCacheRollbackFailure(final Path directory, final boolean deletion) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        if (!deletion) {
            Files.writeString(source, "message=new");
        }
        Files.writeString(output, "message=old");
        final SpringResourceOutputPublisher publisher = rollbackFailingPublisher(sourceRoot, outputDirectory);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();

            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(() -> context, publisher);
            final List<Path> resources = List.of(source);
            final EvictionOutcome outcome = handler.evict(resources);

            assertFalse(outcome.success());
            assertTrue(outcome.terminal(), outcome::detail);
            assertTrue(outcome.detail().contains("injected rollback failure"), outcome::detail);
            assertTrue(outcome.detail().contains("No ReloadableResourceBundleMessageSource"), outcome::detail);
            assertEngineBecomesUnrecoverable(sourceRoot, outputDirectory, outcome, resources);
        }
    }

    private static void assertEngineBecomesUnrecoverable(
        final Path sourceRoot,
        final Path outputDirectory,
        final EvictionOutcome terminalOutcome,
        final List<Path> resources
    ) {
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), outputDirectory, Duration.ofMillis(10), Duration.ofMillis(10),
            SpringResourceEvictionHandlerTest.class.getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new ReloadListener() { },
            changed -> RebuildOutcome.failure(Duration.ZERO, "unexpected context rebuild"),
            changed -> terminalOutcome)) {
            final List<Path> engineResources = List.of(resources.getFirst());
            final RuntimeException first = assertThrows(RuntimeException.class, () -> engine.reloadNow(engineResources));
            assertTrue(first.getMessage().contains("rollback failure"), first::getMessage);
            final RuntimeException second = assertThrows(RuntimeException.class, () -> engine.reloadNow(engineResources));
            assertTrue(second.getMessage().contains("unrecoverable"), second::getMessage);
        }
    }

    private static SpringResourceOutputPublisher rollbackFailingPublisher(
        final Path sourceRoot,
        final Path outputDirectory
    ) {
        return new SpringResourceOutputPublisher(
            List.of(sourceRoot), outputDirectory, target -> { throw new IOException("injected rollback failure"); });
    }

    private static SpringResourceOutputPublisher uncheckedRollbackFailingPublisher(
        final Path sourceRoot,
        final Path outputDirectory
    ) {
        return new SpringResourceOutputPublisher(List.of(sourceRoot), outputDirectory, target -> {
            throw new SecurityException("injected unchecked rollback failure");
        });
    }

    private static void assertPartialClearRollback(final Path directory, final boolean deletion) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputDirectory = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputDirectory.resolve("messages.properties");
        if (!deletion) {
            Files.writeString(source, "message=new");
        }
        Files.writeString(output, "message=old");
        final CountDownLatch cleared = new CountDownLatch(1);
        final CountDownLatch read = new CountDownLatch(1);
        final AtomicReference<String> concurrentValue = new AtomicReference<>();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("first", CoordinatedMessageSource.class, () -> {
                final CoordinatedMessageSource messageSource = new CoordinatedMessageSource(cleared, read);
                messageSource.setBasename(outputDirectory.resolve("messages").toUri().toString());
                return messageSource;
            });
            context.registerBean("second", FailOnceMessageSource.class, () -> {
                final FailOnceMessageSource messageSource = new FailOnceMessageSource();
                messageSource.setBasename(outputDirectory.resolve("messages").toUri().toString());
                return messageSource;
            });
            context.refresh();
            final ReloadableResourceBundleMessageSource first = context.getBean("first", ReloadableResourceBundleMessageSource.class);
            final ReloadableResourceBundleMessageSource second = context.getBean("second", ReloadableResourceBundleMessageSource.class);
            assertEquals("old", first.getMessage("message", null, Locale.ROOT));
            assertEquals("old", second.getMessage("message", null, Locale.ROOT));
            final Thread reader = Thread.ofPlatform().start(() -> {
                try {
                    assertTrue(cleared.await(10, TimeUnit.SECONDS));
                    concurrentValue.set(first.getMessage("message", null, "missing", Locale.ROOT));
                } catch (final InterruptedException exception) {
                    Thread.currentThread().interrupt();
                } finally {
                    read.countDown();
                }
            });

            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), outputDirectory).evict(List.of(source));
            reader.join(TimeUnit.SECONDS.toMillis(10));

            assertFalse(outcome.success());
            assertFalse(outcome.terminal());
            assertEquals(deletion ? "missing" : "new", concurrentValue.get());
            assertEquals("message=old", Files.readString(output));
            assertEquals("old", first.getMessage("message", null, Locale.ROOT));
            assertEquals("old", second.getMessage("message", null, Locale.ROOT));
        }
    }

    private static AnnotationConfigApplicationContext messageSourceContext() {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(ReloadableResourceBundleMessageSource.class);
        context.refresh();
        return context;
    }

    private static AnnotationConfigApplicationContext failingMessageSourceContext() {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(FailingMessageSource.class);
        context.refresh();
        return context;
    }

    static final class FailingMessageSource extends ReloadableResourceBundleMessageSource {
        @Override
        public void clearCache() {
            throw new IllegalStateException("cache eviction failed");
        }
    }

    static final class FailOnceMessageSource extends ReloadableResourceBundleMessageSource {
        private int clears;

        @Override
        public void clearCache() {
            if (clears++ == 0) {
                throw new IllegalStateException("cache eviction failed");
            }
            super.clearCache();
        }
    }

    static final class CoordinatedMessageSource extends ReloadableResourceBundleMessageSource {
        private final CountDownLatch cleared;
        private final CountDownLatch read;

        CoordinatedMessageSource(final CountDownLatch cleared, final CountDownLatch read) {
            this.cleared = cleared;
            this.read = read;
        }

        @Override
        public void clearCache() {
            super.clearCache();
            if (cleared.getCount() > 0) {
                cleared.countDown();
                try {
                    assertTrue(read.await(10, TimeUnit.SECONDS));
                } catch (final InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }
        }
    }

    static final class AlwaysFailingMessageSource extends ReloadableResourceBundleMessageSource {
        @Override
        public void clearCache() {
            throw new IllegalStateException("reconciliation failed");
        }
    }

    static final class CacheLookupFailingApplicationContext extends AnnotationConfigApplicationContext {
        @Override
        public <T> java.util.Map<String, T> getBeansOfType(final Class<T> type) {
            throw new IllegalStateException("cache lookup failed");
        }
    }
}

