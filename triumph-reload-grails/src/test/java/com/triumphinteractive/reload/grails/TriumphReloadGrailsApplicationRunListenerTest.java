package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import grails.boot.GrailsApp;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.bootstrap.ConfigurableBootstrapContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import com.triumphinteractive.reload.core.SourceRootsProperty;
import com.triumphinteractive.reload.engine.ReloadEngine;

final class TriumphReloadGrailsApplicationRunListenerTest {
    @AfterEach
    void resetAttachState() {
        GrailsReloadAttacher.resetForTests();
        GrailsLoopbackPortHandoff.resetForTests();
        System.clearProperty("triumph.reload.attach");
        System.clearProperty("triumph.reload.source-roots");
        System.clearProperty(SourceRootsProperty.ENCODED_NAME);
        System.clearProperty("triumph.reload.output-directory");
        System.clearProperty("triumph.reload.resource-output-directory");
        System.clearProperty("triumph.reload.application-main-class");
        System.clearProperty(GrailsLoopbackPortHandoff.HOLDER_PROPERTY);
        System.clearProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY);
    }

    @Test
    void attachesFromReadyAfterStartupRunners() throws Exception {
        assertNotNull(TriumphReloadGrailsApplicationRunListener.class.getDeclaredMethod(
            "ready", org.springframework.context.ConfigurableApplicationContext.class, Duration.class));
        assertNotNull(TriumphReloadGrailsApplicationRunListener.class.getDeclaredMethod(
            "environmentPrepared", ConfigurableBootstrapContext.class, ConfigurableEnvironment.class));
        assertNotNull(TriumphReloadGrailsApplicationRunListener.class.getDeclaredMethod(
            "contextPrepared", org.springframework.context.ConfigurableApplicationContext.class));
        assertNotNull(TriumphReloadGrailsApplicationRunListener.class.getDeclaredMethod(
            "contextLoaded", org.springframework.context.ConfigurableApplicationContext.class));
        assertThrows(NoSuchMethodException.class, () ->
            TriumphReloadGrailsApplicationRunListener.class.getDeclaredMethod(
                "started", org.springframework.context.ConfigurableApplicationContext.class, Duration.class));
    }

    @Test
    void contextLoadedPinsGrailsReloadClassLoaderAsThreadContext(@TempDir final Path directory) throws Exception {
        try (GrailsReloadClassLoader loader = new GrailsReloadClassLoader(
                List.of(directory.toUri().toURL()), getClass().getClassLoader(), Set.of("com.example.app"));
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setClassLoader(loader);
            final ClassLoader previous = Thread.currentThread().getContextClassLoader();
            try {
                new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[0])
                    .contextLoaded(context);
                assertSame(loader, Thread.currentThread().getContextClassLoader());
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void contextPreparedPinsThreadContextGrailsReloadClassLoaderOnTheContext(@TempDir final Path directory)
        throws Exception {
        try (GrailsReloadClassLoader loader = new GrailsReloadClassLoader(
                List.of(directory.toUri().toURL()), getClass().getClassLoader(), Set.of("com.example.app"));
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final ClassLoader originalContextLoader = context.getClassLoader();
            final ClassLoader previous = Thread.currentThread().getContextClassLoader();
            try {
                Thread.currentThread().setContextClassLoader(loader);
                final TriumphReloadGrailsApplicationRunListener listener =
                    new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[0]);

                listener.contextPrepared(context);
                assertSame(loader, context.getClassLoader());
                listener.contextLoaded(context);
                assertSame(loader, context.getClassLoader());
                assertSame(loader, Thread.currentThread().getContextClassLoader());
            } finally {
                context.setClassLoader(originalContextLoader);
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void skipsNonGrailsContextsWhenGrailsApplicationBeanIsAbsent() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            assertFalse(TriumphReloadGrailsApplicationRunListener.isGrailsContext(context));
        }
    }

    @Test
    void constructsWithSpringApplicationArguments() {
        assertNotNull(new TriumphReloadGrailsApplicationRunListener(new SpringApplication(), new String[] {"--server.port=8099"}));
    }

    /**
     * A launcher start is recognized by its source roots. A property that names none must not make the
     * listener take the reloading of Grails away: the engine can't start without roots, so the
     * application would have no reloading at all.
     */
    @ParameterizedTest
    @ValueSource(strings = {";;;", "   ", "", ";", " ;\t; "})
    void aSourceRootsPropertyWithoutAnyRootLeavesTheReloadingOfGrailsAlone(final String withoutRoots) {
        final boolean claimedBefore = GrailsNativeReloadOwnership.claimed();
        for (final String attach : new String[] {null, "launcher", "LAUNCHER"}) {
            if (attach == null) {
                System.clearProperty("triumph.reload.attach");
            } else {
                System.setProperty("triumph.reload.attach", attach);
            }
            System.setProperty(SourceRootsProperty.NAME, withoutRoots);
            System.clearProperty(SourceRootsProperty.ENCODED_NAME);
            assertFalse(SourceRootsProperty.isSet(), "'" + withoutRoots + "'");
            assertFalse(TriumphReloadGrailsApplicationRunListener.ownsReload(), "'" + withoutRoots + "'");
            // A blank encoded value next to it is no configuration either.
            System.setProperty(SourceRootsProperty.ENCODED_NAME, "  ");
            assertFalse(TriumphReloadGrailsApplicationRunListener.ownsReload(), "'" + withoutRoots + "'");

            // With roots, this call disables the reloading of Grails, or fails without the Triumph agent.
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[0]).starting(null);

            assertEquals(claimedBefore, GrailsNativeReloadOwnership.claimed(),
                "the development reloading of Grails must stay as it was for '" + withoutRoots + "'");
        }
    }

    @Test
    void sourceRootsOrAutoAttachMakeTheListenerOwnTheReloading() {
        // Nothing is configured: an ordinary Grails application.
        assertFalse(TriumphReloadGrailsApplicationRunListener.ownsReload());

        System.setProperty(SourceRootsProperty.NAME, ";/app/grails-app/controllers;");
        assertTrue(TriumphReloadGrailsApplicationRunListener.ownsReload());
        System.clearProperty(SourceRootsProperty.NAME);
        System.setProperty(SourceRootsProperty.ENCODED_NAME, "/app/grails-app/controllers;/app/src/main/groovy");
        assertTrue(TriumphReloadGrailsApplicationRunListener.ownsReload());
        // A damaged encoded value still counts, so that the launcher reports it instead of running without reload.
        System.setProperty(SourceRootsProperty.ENCODED_NAME, ";;;");
        assertTrue(TriumphReloadGrailsApplicationRunListener.ownsReload());

        // Roots alone are no launcher start when another attach mode is named.
        System.setProperty("triumph.reload.attach", "none");
        assertFalse(TriumphReloadGrailsApplicationRunListener.ownsReload());
        // Auto attach is recognized without roots. Its attacher reports missing ones.
        System.clearProperty(SourceRootsProperty.ENCODED_NAME);
        System.setProperty("triumph.reload.attach", "auto");
        assertTrue(TriumphReloadGrailsApplicationRunListener.ownsReload());
    }

    @Test
    void environmentPreparedLeavesLauncherWithoutSampleMarkerUnchanged() {
        System.setProperty("triumph.reload.attach", "launcher");
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertNull(environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedRewritesWhenTheSampleMarkerIsSet() {
        System.setProperty("triumph.reload.attach", "launcher");
        System.setProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY, "true");
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[0]);

        listener.environmentPrepared(null, environment);

        assertEquals("0", environment.getProperty("server.port"));
        assertEquals("127.0.0.1", environment.getProperty("server.address"));
        assertEquals("8099", environment.getProperty(GrailsLoopbackPortHandoff.PUBLIC_PORT_PROPERTY));
    }

    @Test
    void environmentPreparedRewritesOnlyTheInitialGrailsBootstrapToLoopback() {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("0", environment.getProperty("server.port"));
        assertEquals("127.0.0.1", environment.getProperty("server.address"));
        assertEquals("8099", environment.getProperty(GrailsLoopbackPortHandoff.PUBLIC_PORT_PROPERTY));
        assertTrue(GrailsReloadAttacher.rewrittenBindReserved());
    }

    @Test
    void environmentPreparedCapturesAnEnvironmentOnlyPublicPortForAutoAttach() {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[0]);

        listener.environmentPrepared(null, environment);

        assertEquals("0", environment.getProperty("server.port"));
        assertEquals("127.0.0.1", environment.getProperty("server.address"));
        assertEquals("8099", environment.getProperty(GrailsLoopbackPortHandoff.PUBLIC_PORT_PROPERTY));
    }

    @Test
    void environmentPreparedLeavesAConfiguredWildcardAddressAlone() {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment environment = environmentWith(
            Map.of("server.port", "8099", "server.address", "0.0.0.0"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(
                new GrailsApp(Object.class), new String[] {"--server.port=8099", "--server.address=0.0.0.0"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertEquals("0.0.0.0", environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedLeavesReplacementPortsAloneAfterTheInitialRewrite() {
        System.setProperty("triumph.reload.attach", "auto");
        GrailsLoopbackPortHandoff.markInitialRewriteCompleted();
        final StandardEnvironment environment = environmentWith(
            Map.of("server.port", "12345", "server.address", "127.0.0.1"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("12345", environment.getProperty("server.port"));
        assertEquals("127.0.0.1", environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedLeavesALaterEligibleReplacementAloneAfterAnIneligibleInitialBootstrap() {
        System.setProperty("triumph.reload.attach", "auto");
        final TriumphReloadGrailsApplicationRunListener initialListener =
            new TriumphReloadGrailsApplicationRunListener(
                new GrailsApp(Object.class), new String[] {"--server.port=8099", "--server.address=0.0.0.0"});
        initialListener.environmentPrepared(null, environmentWith(
            Map.of("server.port", "8099", "server.address", "0.0.0.0")));

        final StandardEnvironment replacement = environmentWith(
            Map.of("server.port", "8099", "server.address", "127.0.0.1"));
        final TriumphReloadGrailsApplicationRunListener replacementListener =
            new TriumphReloadGrailsApplicationRunListener(
                new GrailsApp(Object.class), new String[] {"--server.port=8099", "--server.address=127.0.0.1"});
        replacementListener.environmentPrepared(null, replacement);

        assertEquals("8099", replacement.getProperty("server.port"));
        assertEquals("127.0.0.1", replacement.getProperty("server.address"));
        assertNull(replacement.getProperty(GrailsLoopbackPortHandoff.PUBLIC_PORT_PROPERTY));
    }

    @Test
    void environmentPreparedRewritesAtMostOneConcurrentEligibleBootstrap() throws Exception {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment first = environmentWith(Map.of("server.port", "8099"));
        final StandardEnvironment second = environmentWith(Map.of("server.port", "8100"));
        final TriumphReloadGrailsApplicationRunListener firstListener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});
        final TriumphReloadGrailsApplicationRunListener secondListener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8100"});
        final CyclicBarrier start = new CyclicBarrier(2);
        final Thread firstThread = Thread.ofPlatform().start(() -> {
            awaitBarrier(start);
            firstListener.environmentPrepared(null, first);
        });
        final Thread secondThread = Thread.ofPlatform().start(() -> {
            awaitBarrier(start);
            secondListener.environmentPrepared(null, second);
        });
        firstThread.join(5_000);
        secondThread.join(5_000);
        assertFalse(firstThread.isAlive());
        assertFalse(secondThread.isAlive());
        final int rewritten = countRewritten(first) + countRewritten(second);
        assertEquals(1, rewritten);
    }

    @Test
    void environmentPreparedAndNonOwnerAttachDoNotBothSucceed(@TempDir final Path temporaryDirectory)
        throws Exception {
        final Path controllers = temporaryDirectory.resolve("grails-app/controllers");
        final Path resources = temporaryDirectory.resolve("src/main/resources");
        final Path classes = temporaryDirectory.resolve("build/classes/groovy/main");
        final Path resourceOutput = temporaryDirectory.resolve("build/resources/main");
        Files.createDirectories(controllers);
        Files.createDirectories(resources);
        Files.createDirectories(classes);
        Files.createDirectories(resourceOutput);
        System.setProperty("triumph.reload.attach", "auto");
        System.setProperty("triumph.reload.source-roots", controllers + ";" + resources);
        System.setProperty("triumph.reload.output-directory", classes.toString());
        System.setProperty("triumph.reload.resource-output-directory", resourceOutput.toString());
        System.setProperty("triumph.reload.application-main-class", "example.Application");
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});
        final CyclicBarrier start = new CyclicBarrier(2);
        final AtomicReference<Optional<ReloadEngine>> attached = new AtomicReference<>();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final Thread rewriteThread = Thread.ofPlatform().start(() -> {
                awaitBarrier(start);
                listener.environmentPrepared(null, environment);
            });
            final Thread attachThread = Thread.ofPlatform().start(() -> {
                awaitBarrier(start);
                attached.set(GrailsReloadAttacher.attachIfConfigured(context, new String[0], false, () -> { }));
            });
            rewriteThread.join(5_000);
            attachThread.join(5_000);
            assertFalse(rewriteThread.isAlive());
            assertFalse(attachThread.isAlive());
            final boolean rewritten = countRewritten(environment) == 1;
            final Optional<ReloadEngine> engine = attached.get() == null ? Optional.empty() : attached.get();
            assertFalse(rewritten && engine.isPresent(),
                "a non-owner attach must not keep the rewritten public bind");
            if (engine.isPresent()) {
                assertEquals("8099", environment.getProperty("server.port"));
                engine.get().close();
            } else {
                assertTrue(rewritten);
                assertTrue(GrailsReloadAttacher.rewrittenBindReserved());
                final Optional<ReloadEngine> owner = GrailsReloadAttacher.attachIfConfigured(
                    context, new String[0], true, () -> { });
                assertTrue(owner.isPresent());
                owner.get().close();
            }
        }
    }

    @Test
    void environmentPreparedLeavesReplacementAloneOnceAutoAttachHasClaimedTheJvm() {
        System.setProperty("triumph.reload.attach", "auto");
        GrailsReloadAttacher.markAttachedForTests();
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertNull(environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedLeavesAnEnvironmentOnlyWildcardAddressAlone() {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment environment = environmentWith(
            Map.of("server.port", "8099", "server.address", "0.0.0.0"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertEquals("0.0.0.0", environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedLeavesAlternateLoopbackAddressesAlone() {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment environment = environmentWith(
            Map.of("server.port", "8099", "server.address", "::1"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(
                new GrailsApp(Object.class), new String[] {"--server.port=8099", "--server.address=::1"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertEquals("::1", environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedDoesNotRewriteNonGrailsApplications() {
        System.setProperty("triumph.reload.attach", "auto");
        final StandardEnvironment environment = environmentWith(
            Map.of("server.port", "8099", "server.address", "0.0.0.0"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new SpringApplication(), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertEquals("0.0.0.0", environment.getProperty("server.address"));
    }

    @Test
    void environmentPreparedDoesNotRewriteWhenTheHolderIsDisabled() {
        System.setProperty("triumph.reload.attach", "auto");
        System.setProperty(GrailsLoopbackPortHandoff.HOLDER_PROPERTY, "false");
        final StandardEnvironment environment = environmentWith(Map.of("server.port", "8099"));
        final TriumphReloadGrailsApplicationRunListener listener =
            new TriumphReloadGrailsApplicationRunListener(new GrailsApp(Object.class), new String[] {"--server.port=8099"});

        listener.environmentPrepared(null, environment);

        assertEquals("8099", environment.getProperty("server.port"));
        assertNull(environment.getProperty("server.address"));
    }

    private static StandardEnvironment environmentWith(final Map<String, Object> values) {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", values));
        return environment;
    }

    private static void awaitBarrier(final CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (final Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static int countRewritten(final StandardEnvironment environment) {
        return "0".equals(environment.getProperty("server.port")) ? 1 : 0;
    }
}
