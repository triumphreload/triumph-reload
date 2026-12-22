package com.triumphinteractive.reload.grails;

import grails.boot.GrailsApp;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;

class GrailsContextRebuilderTest {
    @Test
    void retainsDefiningLoaderWhenFrameworkRefreshChangesContextResourceLoader(@TempDir final Path output) {
        try (GenericApplicationContext serving = new GenericApplicationContext()) {
            final ClassLoader original = getClass().getClassLoader();
            serving.setClassLoader(original);
            try (GrailsContextRebuilder rebuilder = new GrailsContextRebuilder(
                new AtomicReference<>(serving), "example.Application", List.of(output), original,
                Set.of("example"), new String[0])) {
                serving.setClassLoader(new ClassLoader(original) { });
                assertSame(original, rebuilder.activeClassLoader());
            }
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void replacementAndRecoveryApplicationsCarryBrowserInitializer() throws Exception {
        final var field = Class.forName("com.triumphinteractive.reload.agent.InstrumentationHolder")
            .getDeclaredField("INSTRUMENTATION");
        field.setAccessible(true);
        final AtomicReference<java.lang.instrument.Instrumentation> instrumentation =
            (AtomicReference<java.lang.instrument.Instrumentation>) field.get(null);
        final java.lang.instrument.Instrumentation previous = instrumentation.get();
        instrumentation.set((java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {java.lang.instrument.Instrumentation.class},
            (proxy, method, arguments) -> null));
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                final GrailsApp application = GrailsContextRebuilder.createApplication(getClass());
                try (CheckingServletWebServerContext context = new CheckingServletWebServerContext()) {
                    for (final org.springframework.context.ApplicationContextInitializer initializer : application.getInitializers()) {
                        initializer.initialize(context);
                    }
                    assertTrue(context.containsBeanDefinition("triumphBrowserEndpoint"),
                        "replacement/recovery GrailsApp lost browser initializer");
                }
            }
        } finally {
            instrumentation.set(previous);
        }
    }

    private static final class CheckingServletWebServerContext extends GenericApplicationContext { }

    @Test
    void preservesGrailsDefaultResourceLoader() {
        final GrailsApp application = GrailsContextRebuilder.createApplication(GrailsContextRebuilderTest.class);

        assertNull(application.getResourceLoader());
    }

    @Test
    void preflightAcceptsNestedAndDefaultPackagesAndChecksEverySource(@TempDir final Path output) throws Exception {
        final Path sources = Files.createDirectories(output.resolve("sources/deep/nested"));
        final Path nested = Files.writeString(sources.resolve("Widget.java"), "package deep.nested; public class Widget {}");
        final Path flat = Files.writeString(sources.resolve("Other.java"), "public class Other {}");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", output.toString(), nested.toString(), flat.toString()));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            GrailsContextRebuilder.loadChangedClasses(loader, List.of(output), List.of(nested, flat));
            Files.delete(output.resolve("Other.class"));
            assertThrows(ClassNotFoundException.class, () ->
                GrailsContextRebuilder.loadChangedClasses(loader, List.of(output), List.of(nested, flat)));
        }
    }

    @Test
    void skipsClassPreflightForConfigurationResources(@TempDir final Path outputDirectory) {
        assertDoesNotThrow(() -> GrailsContextRebuilder.loadChangedClasses(
            getClass().getClassLoader(),
            List.of(outputDirectory),
            List.of(
                Path.of("grails-app/conf/application.yml"),
                Path.of("grails-app/conf/application.groovy"),
                Path.of("grails-app/views/book/show.gsp"))));
    }

    @Test
    void acceptsDeletedGroovySourceBecauseItsClassIsAlreadyRemoved(@TempDir final Path outputDirectory) {
        assertDoesNotThrow(() -> GrailsContextRebuilder.loadChangedClasses(
            getClass().getClassLoader(),
            List.of(outputDirectory),
            List.of(outputDirectory.resolve("grails-app/services/example/DeletedService.groovy"))));
    }

    @Test
    void deletionRebuildDoesNotResurrectWarmServiceOrController(@TempDir final Path outputDirectory) {
        final ClassLoader warmLoader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                return switch (name) {
                    case "example.DeletedService" -> DeletedService.class;
                    case "example.DeletedController" -> DeletedController.class;
                    default -> super.loadClass(name, resolve);
                };
            }
        };
        final GenericApplicationContext servingContext = activeContext();
        final GenericApplicationContext replacementContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext = new AtomicReference<>(servingContext);
        final GrailsContextRebuilder rebuilder = new GrailsContextRebuilder(
            activeContext, "example.Application", List.of(outputDirectory), warmLoader,
            Set.of("example"), new String[0], (name, loader, outputs, sources) -> {
                assertThrows(ClassNotFoundException.class, () -> loader.loadClass("example.DeletedService"));
                assertThrows(ClassNotFoundException.class, () -> loader.loadClass("example.DeletedController"));
                return arguments -> replacementContext;
            });

        final RebuildOutcome outcome = rebuilder.replace(List.of(
            outputDirectory.resolve("grails-app/services/example/DeletedService.groovy"),
            outputDirectory.resolve("grails-app/controllers/example/DeletedController.groovy")));

        assertTrue(outcome.success(), outcome::detail);
        assertSame(replacementContext, activeContext.get());
        replacementContext.close();
        rebuilder.close();
    }

    @Test
    void rejectsUnrelatedClassWithTheSameFileName(@TempDir final Path temporaryDirectory) throws IOException {
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("out"));
        final Path source = temporaryDirectory.resolve("src/grails-app/services/example/Bar.groovy");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Bar {}");
        // A compiled class of the same simple name in a DIFFERENT package must not satisfy preflight.
        final Path unrelated = outputDirectory.resolve("other/Bar.class");
        Files.createDirectories(unrelated.getParent());
        Files.write(unrelated, new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});

        assertThrows(UnsupportedOperationException.class, () -> GrailsContextRebuilder.loadChangedClasses(
            getClass().getClassLoader(),
            List.of(outputDirectory),
            List.of(source)));
    }

    @Test
    void rejectsUncompiledGroovyCodeBeforeContextHandoff(@TempDir final Path outputDirectory) throws IOException {
        final Path source = outputDirectory.resolve("grails-app/services/example/BookService.groovy");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class BookService {}");

        assertThrows(UnsupportedOperationException.class, () -> GrailsContextRebuilder.loadChangedClasses(
            getClass().getClassLoader(),
            List.of(outputDirectory),
            List.of(source)));
    }

    @Test
    void leavesServingContextUsableWhenReplacementBootstrapFails(@TempDir final Path outputDirectory) {
        final GenericApplicationContext servingContext = new GenericApplicationContext();
        servingContext.registerBean(String.class, () -> "still serving");
        servingContext.refresh();
        final AtomicReference<ConfigurableApplicationContext> activeContext =
            new AtomicReference<>(servingContext);
        final GrailsContextRebuilder rebuilder = new GrailsContextRebuilder(
            activeContext,
            "example.MissingApplication",
            List.of(outputDirectory),
            getClass().getClassLoader(),
            Set.of("example."),
            new String[0]);

        final RebuildOutcome outcome = rebuilder.replacePhase(List.of(Path.of("LateService.java"))).outcome();

        assertFalse(outcome.success());
        assertSame(servingContext, activeContext.get());
        assertTrue(servingContext.isActive());
        assertSame("still serving", servingContext.getBean(String.class));
        servingContext.close();
        rebuilder.close();
    }

    @Test
    void closeReleasesPortBeforeReplacementBindsTheSamePort(@TempDir final Path outputDirectory) throws IOException {
        final ServerSocket occupying = new ServerSocket(0);
        final int port = occupying.getLocalPort();
        final List<String> lifecycle = new ArrayList<>();
        final GenericApplicationContext servingContext = activeContext();
        servingContext.addApplicationListener(event -> {
            if (event instanceof ContextClosedEvent) {
                lifecycle.add("close-serving");
                try {
                    occupying.close();
                } catch (final IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            }
        });
        final GenericApplicationContext replacementContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext =
            new AtomicReference<>(servingContext);
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> {
                lifecycle.add("preflight");
                assertTrue(occupying.isBound());
                assertThrows(IOException.class, () -> new ServerSocket(port));
                return arguments -> {
                    lifecycle.add("start-replacement");
                    try (ServerSocket rebound = new ServerSocket(port)) {
                        assertEquals(port, rebound.getLocalPort());
                        lifecycle.add("bound-same-port");
                    }
                    return replacementContext;
                };
            });

        try {
            final RebuildOutcome outcome = rebuilder.replacePhase(List.of(Path.of("LateService.java"))).outcome();
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("preflight", "close-serving", "start-replacement", "bound-same-port"), lifecycle);
            assertFalse(servingContext.isActive());
            assertSame(replacementContext, activeContext.get());
        } finally {
            occupying.close();
            replacementContext.close();
            rebuilder.close();
        }
    }

    @Test
    void preflightsBeforeClosingAndStartingReplacement(@TempDir final Path outputDirectory) {
        final List<String> lifecycle = new ArrayList<>();
        final GenericApplicationContext servingContext = activeContext();
        servingContext.addApplicationListener(event -> {
            if (event instanceof ContextClosedEvent) {
                lifecycle.add("close-serving");
            }
        });
        final GenericApplicationContext replacementContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext =
            new AtomicReference<>(servingContext);
        final AtomicReference<ClassLoader> replacementLoader = new AtomicReference<>();
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> {
                replacementLoader.set(loader);
                lifecycle.add("preflight");
                return arguments -> {
                    lifecycle.add("start-replacement");
                    return replacementContext;
                };
            });

        final RebuildOutcome outcome = rebuilder.replacePhase(List.of(Path.of("LateService.java"))).outcome();

        assertTrue(outcome.success(), outcome::detail);
        assertEquals(List.of("preflight", "close-serving", "start-replacement"), lifecycle);
        assertFalse(servingContext.isActive());
        assertSame(replacementContext, activeContext.get());
        assertSame(replacementLoader.get(), rebuilder.activeClassLoader());
        replacementContext.close();
        rebuilder.close();
    }

    @Test
    void restartsPreviousApplicationWhenReplacementFailsAfterPortRelease(@TempDir final Path outputDirectory) {
        final List<String> lifecycle = new ArrayList<>();
        final AtomicInteger preparations = new AtomicInteger();
        final GenericApplicationContext servingContext = activeContext();
        servingContext.addApplicationListener(event -> {
            if (event instanceof ContextClosedEvent) {
                lifecycle.add("close-serving");
            }
        });
        final GenericApplicationContext restoredContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext =
            new AtomicReference<>(servingContext);
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> {
                final int attempt = preparations.incrementAndGet();
                lifecycle.add(attempt == 1 ? "preflight-replacement" : "preflight-rollback");
                return arguments -> {
                    if (attempt == 1) {
                        lifecycle.add("start-replacement");
                        throw new IllegalStateException("candidate failed");
                    }
                    lifecycle.add("start-rollback");
                    return restoredContext;
                };
            });

        final ContextReplacementOutcome replacement = rebuilder.replacePhase(List.of(Path.of("LateService.java")));
        assertTrue(replacement.recoveryRequired());
        assertEquals(List.of(
            "preflight-replacement",
            "close-serving",
            "start-replacement"), lifecycle);

        final RebuildOutcome outcome = rebuilder.recover(List.of(Path.of("LateService.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertTrue(outcome.detail().contains("rollback context recovered"), outcome::detail);
        assertEquals(List.of(
            "preflight-replacement",
            "close-serving",
            "start-replacement",
            "preflight-rollback",
            "start-rollback"), lifecycle);
        assertNotSame(servingContext, activeContext.get());
        assertSame(restoredContext, activeContext.get());
        assertTrue(restoredContext.isActive());
        restoredContext.close();
        rebuilder.close();
    }

    @Test
    void failedRecoveryRequiresJvmRestart(@TempDir final Path outputDirectory) {
        final GenericApplicationContext servingContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext = new AtomicReference<>(servingContext);
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> arguments -> {
                throw new IllegalStateException(sources.isEmpty() ? "recovery failed" : "candidate failed");
            });

        final ContextReplacementOutcome replacement = rebuilder.replacePhase(List.of(Path.of("LateService.java")));
        final RebuildOutcome recovery = rebuilder.recover(List.of(Path.of("LateService.java")));

        assertTrue(replacement.recoveryRequired());
        assertFalse(recovery.success());
        assertTrue(recovery.detail().contains("JVM restart required"), recovery::detail);
        rebuilder.close();
    }

    @Test
    void twoSuccessfulRebuildsCloseSupersededContextsAndLoaders(@TempDir final Path outputDirectory) {
        final GenericApplicationContext initial = activeContext();
        final GenericApplicationContext first = activeContext();
        final GenericApplicationContext second = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext = new AtomicReference<>(initial);
        final List<GrailsReloadClassLoader> loaders = new ArrayList<>();
        final AtomicInteger starts = new AtomicInteger();
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> {
                loaders.add((GrailsReloadClassLoader) loader);
                return arguments -> starts.getAndIncrement() == 0 ? first : second;
            });

        final RebuildOutcome firstOutcome = rebuilder.replace(List.of(Path.of("First.java")));
        final RebuildOutcome secondOutcome = rebuilder.replace(List.of(Path.of("Second.java")));

        assertTrue(firstOutcome.success(), firstOutcome::detail);
        assertTrue(secondOutcome.success(), secondOutcome::detail);
        assertFalse(initial.isActive());
        assertFalse(first.isActive());
        assertTrue(second.isActive());
        assertTrue(loaders.get(0).isClosed());
        assertFalse(loaders.get(1).isClosed());
        rebuilder.close();
        assertTrue(loaders.get(1).isClosed());
        second.close();
    }

    @Test
    void scopesBootstrapTcclToReplacementLoader(@TempDir final Path outputDirectory) {
        final GenericApplicationContext servingContext = activeContext();
        final GenericApplicationContext replacementContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext = new AtomicReference<>(servingContext);
        final AtomicReference<ClassLoader> preparedLoader = new AtomicReference<>();
        final AtomicReference<ClassLoader> bootstrapLoader = new AtomicReference<>();
        final ClassLoader callerLoader = Thread.currentThread().getContextClassLoader();
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> {
                preparedLoader.set(loader);
                return arguments -> {
                    bootstrapLoader.set(Thread.currentThread().getContextClassLoader());
                    return replacementContext;
                };
            });

        final RebuildOutcome outcome = rebuilder.replace(List.of(Path.of("LateService.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertSame(preparedLoader.get(), bootstrapLoader.get());
        assertSame(callerLoader, Thread.currentThread().getContextClassLoader());
        replacementContext.close();
        rebuilder.close();
    }

    @Test
    void withServerPortRewritesEqualsAndSeparateFormsAndAppendsWhenMissing() {
        assertEquals("--server.port=8094",
            GrailsContextRebuilder.withServerPort(new String[] {"--server.port=8093"}, 8094)[0]);
        assertEquals("8094",
            GrailsContextRebuilder.withServerPort(new String[] {"--server.port", "8093"}, 8094)[1]);
        assertEquals("--server.port=8094",
            GrailsContextRebuilder.withServerPort(new String[0], 8094)[0]);
        assertEquals(8093, GrailsContextRebuilder.parseServerPort(new String[] {"--server.port=8093"}));
        assertEquals(8093, GrailsContextRebuilder.parseServerPort(new String[] {"--server.port", "8093"}));
        assertEquals("127.0.0.1",
            GrailsContextRebuilder.parseServerAddress(
                GrailsContextRebuilder.withInternalBind(new String[] {"--server.port=8093", "--server.address=0.0.0.0"}, 0)));
        assertEquals(0, GrailsContextRebuilder.parseServerPort(
            GrailsContextRebuilder.withInternalBind(new String[] {"--server.port=8093"}, 0)));
    }

    @Test
    void overlappingHandoffStartsReplacementBeforeClosingServingAndKeepsPublicPortBound(
        @TempDir final Path outputDirectory
    ) throws Exception {
        final List<String> lifecycle = new ArrayList<>();
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            assertEquals("serving|GET /before", request(publicPort, "GET /before"));
            final GenericApplicationContext servingContext = activeContext();
            servingContext.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    lifecycle.add("close-serving");
                    try {
                        servingBackend.stop();
                    } catch (final IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                }
            });
            final GenericApplicationContext replacementContext = activeContext();
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final AtomicReference<GrailsLoopbackPortHolderTest.EchoBackend> replacementBackend =
                new AtomicReference<>();
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingBackend.port()},
                holder,
                (name, loader, outputs, sources) -> {
                    lifecycle.add("preflight");
                    assertTrue(holder.isListening());
                    return arguments -> {
                        lifecycle.add("start-replacement");
                        assertTrue(servingContext.isActive());
                        assertEquals("serving|GET /during-start", request(publicPort, "GET /during-start"));
                        assertEquals(0, GrailsContextRebuilder.parseServerPort(arguments));
                        assertEquals("127.0.0.1", GrailsContextRebuilder.parseServerAddress(arguments));
                        replacementBackend.set(startReportedBackend(replacementContext, "replacement"));
                        return replacementContext;
                    };
                });
            try {
                final RebuildOutcome outcome = rebuilder.replacePhase(List.of(Path.of("LateService.java"))).outcome();
                assertTrue(outcome.success(), outcome::detail);
                assertTrue(outcome.detail().contains("public loopback port stayed bound"), outcome::detail);
                assertTrue(outcome.detail().contains("not connector transfer"), outcome::detail);
                assertTrue(outcome.detail().contains("not zero-downtime"), outcome::detail);
                assertEquals(List.of("preflight", "start-replacement", "close-serving"), lifecycle);
                assertFalse(servingContext.isActive());
                assertSame(replacementContext, activeContext.get());
                assertTrue(holder.isListening());
                assertEquals(publicPort, holder.publicPort());
                assertEquals("replacement|GET /after", request(publicPort, "GET /after"));
            } finally {
                final GrailsLoopbackPortHolderTest.EchoBackend started = replacementBackend.get();
                if (started != null) {
                    started.close();
                }
                replacementContext.close();
                rebuilder.close();
            }
        }
    }

    @Test
    void domainHandoffClosesServingGormBeforeStartingReplacementAndKeepsPublicPortBound(
        @TempDir final Path outputDirectory
    ) throws Exception {
        verifyExclusiveHandoff(outputDirectory, Path.of("grails-app/domain/example/ReloadProbe.groovy"), null);
    }

    @Test
    void configurationCannotOverlapTheServingSessionFactory(@TempDir final Path outputDirectory) throws Exception {
        verifyExclusiveHandoff(outputDirectory, Path.of("grails-app/conf/application.yml"), "sessionFactory");
    }

    @Test
    void commandInControllersCannotOverlapTheServingDatastore(@TempDir final Path outputDirectory) throws Exception {
        verifyExclusiveHandoff(outputDirectory, Path.of("grails-app/controllers/example/NameCommand.groovy"),
            "hibernateDatastore");
    }

    private void verifyExclusiveHandoff(final Path outputDirectory, final Path source, final String beanName)
        throws Exception {
        final List<String> lifecycle = new ArrayList<>();
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            assertEquals("serving|GET /before", request(publicPort, "GET /before"));
            final GenericApplicationContext servingContext = activeContext();
            if (beanName != null) {
                servingContext.getBeanFactory().registerSingleton(beanName, new Object());
            }
            servingContext.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    lifecycle.add("close-serving");
                    try {
                        servingBackend.stop();
                    } catch (final IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                }
            });
            final GenericApplicationContext replacementContext = activeContext();
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final AtomicReference<GrailsLoopbackPortHolderTest.EchoBackend> replacementBackend =
                new AtomicReference<>();
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingBackend.port()},
                holder,
                (name, loader, outputs, sources) -> {
                    lifecycle.add("preflight");
                    assertTrue(holder.isListening());
                    return arguments -> {
                        lifecycle.add("start-replacement");
                        assertFalse(servingContext.isActive());
                        assertTrue(holder.isListening());
                        assertEquals(0, GrailsContextRebuilder.parseServerPort(arguments));
                        assertEquals("127.0.0.1", GrailsContextRebuilder.parseServerAddress(arguments));
                        replacementBackend.set(startReportedBackend(replacementContext, "replacement"));
                        return replacementContext;
                    };
                });
            try {
                final RebuildOutcome outcome = rebuilder.replacePhase(List.of(source)).outcome();
                assertTrue(outcome.success(), outcome::detail);
                assertTrue(outcome.detail().contains("GormEnhancer"), outcome::detail);
                assertTrue(outcome.detail().matches("(?s).*preflight=[0-9]+ms contextClose=[0-9]+ms contextStart=[0-9]+ms"),
                    outcome::detail);
                assertTrue(outcome.detail().contains(
                    "previous Hibernate/GORM was closed before replacement GORM registered"), outcome::detail);
                assertFalse(outcome.detail().contains("failed over after the replacement started"), outcome::detail);
                assertEquals(List.of("preflight", "close-serving", "start-replacement"), lifecycle);
                assertFalse(servingContext.isActive());
                assertSame(replacementContext, activeContext.get());
                assertTrue(holder.isListening());
                assertEquals(publicPort, holder.publicPort());
                assertEquals("replacement|GET /after", request(publicPort, "GET /after"));
            } finally {
                final GrailsLoopbackPortHolderTest.EchoBackend started = replacementBackend.get();
                if (started != null) {
                    started.close();
                }
                replacementContext.close();
                rebuilder.close();
            }
        }
    }

    @Test
    void bootstrapHandoffClosesServingContextOnceBeforeReplacementInit(
        @TempDir final Path outputDirectory
    ) throws Exception {
        final List<String> lifecycle = new ArrayList<>();
        final AtomicInteger servingCloses = new AtomicInteger();
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            final GenericApplicationContext servingContext = activeContext();
            servingContext.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    servingCloses.incrementAndGet();
                    lifecycle.add("close-serving");
                    try {
                        servingBackend.stop();
                    } catch (final IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                }
            });
            final GenericApplicationContext replacementContext = activeContext();
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final AtomicReference<GrailsLoopbackPortHolderTest.EchoBackend> replacementBackend =
                new AtomicReference<>();
            final Path bootstrap = Path.of(
                "grails-app/init/com/triumphinteractive/reload/samples/grailsscale/BootStrap.groovy");
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingBackend.port()},
                holder,
                (name, loader, outputs, sources) -> {
                    lifecycle.add("preflight");
                    return arguments -> {
                        lifecycle.add("start-replacement");
                        assertFalse(servingContext.isActive(), "init would overlap a live create-drop schema");
                        assertEquals(1, servingCloses.get(), "old context destroy must run once before init");
                        replacementBackend.set(startReportedBackend(replacementContext, "replacement"));
                        return replacementContext;
                    };
                });
            try {
                final RebuildOutcome outcome = rebuilder.replacePhase(List.of(bootstrap)).outcome();
                assertTrue(outcome.success(), outcome::detail);
                assertTrue(outcome.detail().contains("BootStrap.destroy runs once"), outcome::detail);
                assertTrue(outcome.detail().contains("BootStrap.init runs once"), outcome::detail);
                assertFalse(outcome.detail().contains("failed over after the replacement started"), outcome::detail);
                assertEquals(List.of("preflight", "close-serving", "start-replacement"), lifecycle);
                assertEquals(1, servingCloses.get());
                assertSame(replacementContext, activeContext.get());
                assertEquals("replacement|GET /after", request(publicPort, "GET /after"));
            } finally {
                final GrailsLoopbackPortHolderTest.EchoBackend started = replacementBackend.get();
                if (started != null) {
                    started.close();
                }
                replacementContext.close();
                rebuilder.close();
            }
        }
    }

    @Test
    void bootstrapInitFailureRestoresServingContextAndIsNeverApplied(
        @TempDir final Path outputDirectory
    ) throws Exception {
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            final GenericApplicationContext servingContext = activeContext();
            final GenericApplicationContext restoredContext = activeContext();
            final AtomicInteger servingCloses = new AtomicInteger();
            servingContext.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    servingCloses.incrementAndGet();
                    try {
                        servingBackend.stop();
                    } catch (final IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                }
            });
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final AtomicReference<GrailsLoopbackPortHolderTest.EchoBackend> restoredBackend =
                new AtomicReference<>();
            final AtomicInteger preparations = new AtomicInteger();
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingBackend.port()},
                holder,
                (name, loader, outputs, sources) -> arguments -> {
                    if (preparations.incrementAndGet() == 1) {
                        assertFalse(servingContext.isActive(), "new init must run after old destroy");
                        throw new IllegalStateException("new BootStrap.init failed");
                    }
                    assertTrue(sources.isEmpty(), "recovery must use rolled-back output");
                    restoredBackend.set(startReportedBackend(restoredContext, "restored"));
                    return restoredContext;
                });
            try {
                final RebuildOutcome outcome = rebuilder.replace(List.of(
                    Path.of("grails-app/init/example/BootStrap.groovy")));

                assertFalse(outcome.success(), "the failed candidate must never be reported as applied");
                assertTrue(outcome.detail().contains("new BootStrap.init failed"), outcome::detail);
                assertTrue(outcome.detail().contains("previous context recovered"), outcome::detail);
                assertEquals(1, servingCloses.get(), "old destroy must run exactly once");
                assertEquals(2, preparations.get(), "replacement failure must start one recovery");
                assertSame(restoredContext, activeContext.get());
                assertTrue(restoredContext.isActive());
                assertEquals("restored|GET /still-serving", request(publicPort, "GET /still-serving"));
            } finally {
                final GrailsLoopbackPortHolderTest.EchoBackend started = restoredBackend.get();
                if (started != null) {
                    started.close();
                }
                restoredContext.close();
                rebuilder.close();
            }
        }
    }

    @Test
    void overlappingHandoffLeavesServingContextWhenReplacementFailsBeforeClose(
        @TempDir final Path outputDirectory
    ) throws Exception {
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            final GenericApplicationContext servingContext = activeContext();
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingBackend.port()},
                holder,
                (name, loader, outputs, sources) -> arguments -> {
                    throw new IllegalStateException("candidate failed before close");
                });
            try {
                final ContextReplacementOutcome replacement =
                    rebuilder.replacePhase(List.of(Path.of("LateService.java")));
                assertFalse(replacement.recoveryRequired());
                assertFalse(replacement.outcome().success());
                assertTrue(servingContext.isActive());
                assertSame(servingContext, activeContext.get());
                assertTrue(holder.isListening());
                assertEquals("serving|GET /still-serving", request(publicPort, "GET /still-serving"));
            } finally {
                servingContext.close();
                rebuilder.close();
            }
        }
    }

    @Test
    void overlappingHandoffFailsBackToCurrentBackendAfterAPriorSuccessfulHandoff(
        @TempDir final Path outputDirectory
    ) throws Exception {
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            final GenericApplicationContext servingContext = activeContext();
            servingContext.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    try {
                        servingBackend.stop();
                    } catch (final IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                }
            });
            final GenericApplicationContext firstReplacement = activeContext();
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final AtomicReference<GrailsLoopbackPortHolderTest.EchoBackend> replacementBackend =
                new AtomicReference<>();
            final AtomicInteger starts = new AtomicInteger();
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingBackend.port()},
                holder,
                (name, loader, outputs, sources) -> arguments -> {
                    if (starts.incrementAndGet() > 1) {
                        throw new IllegalStateException("second candidate failed before close");
                    }
                    assertEquals(0, GrailsContextRebuilder.parseServerPort(arguments));
                    replacementBackend.set(startReportedBackend(firstReplacement, "replacement"));
                    return firstReplacement;
                });
            try {
                final RebuildOutcome first = rebuilder.replacePhase(List.of(Path.of("LateService.java"))).outcome();
                assertTrue(first.success(), first::detail);
                assertFalse(servingContext.isActive());
                assertSame(firstReplacement, activeContext.get());
                assertEquals("replacement|GET /after-first", request(publicPort, "GET /after-first"));

                final ContextReplacementOutcome second =
                    rebuilder.replacePhase(List.of(Path.of("LateService.java")));
                assertFalse(second.recoveryRequired());
                assertFalse(second.outcome().success());
                assertTrue(firstReplacement.isActive());
                assertSame(firstReplacement, activeContext.get());
                assertTrue(holder.isListening());
                assertEquals(replacementBackend.get().port(), holder.backendPort());
                assertEquals("replacement|GET /still-replacement", request(publicPort, "GET /still-replacement"));
            } finally {
                final GrailsLoopbackPortHolderTest.EchoBackend started = replacementBackend.get();
                if (started != null) {
                    started.close();
                }
                firstReplacement.close();
                rebuilder.close();
            }
        }
    }

    @Test
    void overlappingHandoffRecoversWhenPreviousBackendPortRemainsOccupiedAndRedirectsTheHolder(
        @TempDir final Path outputDirectory
    ) throws Exception {
        try (GrailsLoopbackPortHolderTest.EchoBackend servingBackend =
                 new GrailsLoopbackPortHolderTest.EchoBackend(0, "serving");
             GrailsLoopbackPortHolder holder =
                 new GrailsLoopbackPortHolder(0, "127.0.0.1", servingBackend.port())) {
            final int publicPort = holder.publicPort();
            final int servingPort = servingBackend.port();
            final GenericApplicationContext servingContext = activeContext();
            final GenericApplicationContext replacementContext = activeContext();
            final GenericApplicationContext restoredContext = activeContext();
            servingContext.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    replacementContext.close();
                }
            });
            final AtomicReference<ConfigurableApplicationContext> activeContext =
                new AtomicReference<>(servingContext);
            final AtomicReference<GrailsLoopbackPortHolderTest.EchoBackend> recoveredBackend =
                new AtomicReference<>();
            final AtomicInteger starts = new AtomicInteger();
            final GrailsContextRebuilder rebuilder = rebuilder(
                activeContext,
                outputDirectory,
                new String[] {"--server.port=" + servingPort},
                holder,
                (name, loader, outputs, sources) -> arguments -> {
                    final Integer port = GrailsContextRebuilder.parseServerPort(arguments);
                    assertEquals("127.0.0.1", GrailsContextRebuilder.parseServerAddress(arguments));
                    if (starts.incrementAndGet() == 1) {
                        assertEquals(0, port);
                        stampLocalPort(replacementContext, 1);
                        return replacementContext;
                    }
                    final GrailsLoopbackPortHolderTest.EchoBackend backend =
                        new GrailsLoopbackPortHolderTest.EchoBackend(port, "recovered");
                    recoveredBackend.set(backend);
                    stampLocalPort(restoredContext, backend.port());
                    return restoredContext;
                });
            try {
                final ContextReplacementOutcome replacement =
                    rebuilder.replacePhase(List.of(Path.of("LateService.java")));
                assertTrue(replacement.recoveryRequired());
                assertFalse(servingContext.isActive());
                assertFalse(replacementContext.isActive());
                assertEquals("serving|GET /still-occupied", request(servingPort, "GET /still-occupied"));

                final RebuildOutcome recovered = rebuilder.recover(List.of(Path.of("LateService.java")));
                assertTrue(recovered.success(), recovered::detail);
                assertSame(restoredContext, activeContext.get());
                assertTrue(holder.isListening());
                assertEquals(recoveredBackend.get().port(), holder.backendPort());
                assertEquals("recovered|GET /after-recovery", request(publicPort, "GET /after-recovery"));
            } finally {
                final GrailsLoopbackPortHolderTest.EchoBackend started = recoveredBackend.get();
                if (started != null) {
                    started.close();
                }
                if (restoredContext.isActive()) {
                    restoredContext.close();
                }
                rebuilder.close();
            }
        }
    }

    @Test
    void interruptedBootstrapWaitsBeforeLoaderCloseOrRecovery(@TempDir final Path outputDirectory) throws Exception {
        final CountDownLatch bootstrapBlocked = new CountDownLatch(1);
        final CountDownLatch releaseBootstrap = new CountDownLatch(1);
        final CountDownLatch bootstrapIdle = new CountDownLatch(1);
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicBoolean loaderClosedWhileBlocked = new AtomicBoolean();
        final GenericApplicationContext servingContext = activeContext();
        final GenericApplicationContext candidateContext = activeContext();
        final AtomicReference<ConfigurableApplicationContext> activeContext = new AtomicReference<>(servingContext);
        final AtomicReference<ConfigurableApplicationContext> recoveryContext = new AtomicReference<>();
        final AtomicReference<GrailsReloadClassLoader> replacementLoader = new AtomicReference<>();
        final GrailsContextRebuilder rebuilder = rebuilder(
            activeContext, outputDirectory, (name, loader, outputs, sources) -> {
                replacementLoader.set((GrailsReloadClassLoader) loader);
                return arguments -> {
                    inFlight.incrementAndGet();
                    try {
                        final int attempt = starts.incrementAndGet();
                        if (attempt > 1) {
                            final GenericApplicationContext recovered = activeContext();
                            recoveryContext.set(recovered);
                            return recovered;
                        }
                        bootstrapBlocked.countDown();
                        if (!releaseBootstrap.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("candidate bootstrap was not released");
                        }
                        loaderClosedWhileBlocked.set(replacementLoader.get().isClosed());
                        return candidateContext;
                    } finally {
                        if (inFlight.decrementAndGet() == 0) {
                            bootstrapIdle.countDown();
                        }
                    }
                };
            });
        final AtomicReference<RebuildOutcome> outcome = new AtomicReference<>();
        final AtomicReference<Throwable> callerFailure = new AtomicReference<>();
        final Thread caller = Thread.ofPlatform().name("triumph-grails-interrupt-caller").unstarted(() -> {
            try {
                outcome.set(rebuilder.replace(List.of(Path.of("LateService.java"))));
            } catch (final Throwable failure) {
                callerFailure.set(failure);
            }
        });
        try {
            caller.start();
            assertTrue(bootstrapBlocked.await(10, TimeUnit.SECONDS), "candidate startup did not block");
            caller.interrupt();
            caller.join(1_000);
            assertTrue(caller.isAlive(), "caller returned while the candidate bootstrap was still running");
            assertEquals(1, starts.get(), "recovery overlapped the blocked candidate");
            assertNull(recoveryContext.get(), "recovery context was created before the candidate finished");
            assertFalse(replacementLoader.get().isClosed(), "loader closed before candidate startup finished");
            assertSame(servingContext, activeContext.get());
            assertFalse(servingContext.isActive(), "serving context should already be closed for the handoff");
            assertTrue(candidateContext.isActive(), "candidate context was closed before it was installed");

            releaseBootstrap.countDown();
            caller.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(caller.isAlive());
            assertNull(callerFailure.get());
            assertTrue(caller.isInterrupted(), "interrupt flag was not preserved");
            assertEquals(1, starts.get(), "recovery started after the candidate finished");
            assertNull(recoveryContext.get(), "recovery overlapped the candidate");
            assertFalse(loaderClosedWhileBlocked.get(), "loader was closed before candidate startup returned");
            assertFalse(replacementLoader.get().isClosed(), "replacement loader was closed after a successful handoff");
            assertNotNull(outcome.get());
            assertTrue(outcome.get().success(), outcome.get()::detail);
            assertSame(candidateContext, activeContext.get(), "candidate context was orphaned");
            assertTrue(candidateContext.isActive());
        } finally {
            releaseBootstrap.countDown();
            bootstrapIdle.await(10, TimeUnit.SECONDS);
            caller.join(TimeUnit.SECONDS.toMillis(10));
            if (!caller.isAlive()) {
                final ConfigurableApplicationContext recovered = recoveryContext.get();
                if (recovered != null && recovered.isActive()) {
                    recovered.close();
                }
                if (candidateContext.isActive()) {
                    candidateContext.close();
                }
                rebuilder.close();
            }
        }
    }

    private static String request(final int port, final String line) throws IOException {
        try (Socket socket = new Socket(InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST), port);
             BufferedWriter writer = new BufferedWriter(
                 new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader reader = new BufferedReader(
                 new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            socket.setSoTimeout(2_000);
            writer.write(line);
            writer.newLine();
            writer.flush();
            return reader.readLine();
        }
    }

    private static GenericApplicationContext activeContext() {
        final GenericApplicationContext context = new GenericApplicationContext();
        context.refresh();
        return context;
    }

    private static GrailsLoopbackPortHolderTest.EchoBackend startReportedBackend(
        final GenericApplicationContext context,
        final String backendId
    ) throws IOException {
        final GrailsLoopbackPortHolderTest.EchoBackend backend =
            new GrailsLoopbackPortHolderTest.EchoBackend(0, backendId);
        stampLocalPort(context, backend.port());
        return backend;
    }

    private static void stampLocalPort(final GenericApplicationContext context, final int port) {
        context.getEnvironment().getPropertySources().addFirst(
            new MapPropertySource("localServerPort", Map.of("local.server.port", Integer.toString(port))));
    }

    private static GrailsContextRebuilder rebuilder(
        final AtomicReference<ConfigurableApplicationContext> context,
        final Path outputDirectory,
        final GrailsContextRebuilder.ApplicationPreparer applicationPreparer
    ) {
        return rebuilder(context, outputDirectory, new String[0], null, applicationPreparer);
    }

    private static GrailsContextRebuilder rebuilder(
        final AtomicReference<ConfigurableApplicationContext> context,
        final Path outputDirectory,
        final String[] arguments,
        final GrailsLoopbackPortHolder portHolder,
        final GrailsContextRebuilder.ApplicationPreparer applicationPreparer
    ) {
        return new GrailsContextRebuilder(
            context,
            "example.Application",
            List.of(outputDirectory),
            GrailsContextRebuilderTest.class.getClassLoader(),
            Set.of("example."),
            arguments,
            applicationPreparer,
            portHolder);
    }

    private static final class DeletedService {
    }

    private static final class DeletedController {
    }
}
