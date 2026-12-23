package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import com.triumphinteractive.reload.engine.ReloadEngine;

final class GrailsReloadAttacherTest {
    @AfterEach
    void resetAttachGate() {
        GrailsReloadAttacher.resetForTests();
        GrailsLoopbackPortHandoff.resetForTests();
        System.clearProperty("triumph.reload.attach");
        System.clearProperty("triumph.reload.source-roots");
        System.clearProperty("triumph.reload.output-directory");
        System.clearProperty("triumph.reload.resource-output-directory");
        System.clearProperty("triumph.reload.application-main-class");
        System.clearProperty("triumph.reload.poll-interval-ms");
        System.clearProperty("triumph.reload.quiet-period-ms");
        System.clearProperty(GrailsLoopbackPortHandoff.HOLDER_PROPERTY);
        System.clearProperty(GrailsLoopbackPortHandoff.SAMPLE_REWRITE_PROPERTY);
    }

    @Test
    void packagePrefixKeepsTheTrailingDot() {
        assertEquals("example.", GrailsReloadAttacher.packagePrefix("example.Application"));
        assertEquals("", GrailsReloadAttacher.packagePrefix("Application"));
    }

    @Test
    void activeAttachRequiresTheEnhancedJbrRuntime() {
        System.setProperty("triumph.reload.attach", "auto");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> GrailsReloadAttacher.attachIfConfigured(context, new String[0]));
            assertTrue(failure.getMessage().contains("requires JetBrains Runtime"));
            assertTrue(context.isActive());
        }
    }

    @Test
    void attachIsSkippedWhenAutoAttachIsDisabled() {
        System.setProperty("triumph.reload.attach", "launcher");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            assertTrue(GrailsReloadAttacher.attachIfConfigured(context, new String[0]).isEmpty());
        }
    }

    @Test
    void aBlankPlainSourceRootIsNeverTheWorkingDirectory(@TempDir final Path directory) throws Exception {
        final Path controllers = Files.createDirectories(directory.resolve("grails-app/controllers"))
            .toAbsolutePath().normalize();
        final Path resources = directory.resolve("src/main/resources").toAbsolutePath().normalize();

        // Path.of("") is the working directory. As a root, the whole checkout would be watched and compiled.
        System.setProperty("triumph.reload.source-roots", ";" + controllers + ";; ;" + resources + ";");
        assertEquals(java.util.List.of(controllers, resources), GrailsReloadAttacher.sourceRoots());

        System.setProperty("triumph.reload.source-roots", ";; ;");
        assertThrows(IllegalStateException.class, GrailsReloadAttacher::sourceRoots);
    }

    @Test
    void attachStartsTheEngineWhenAutoAttachIsEnabled(@TempDir final Path temporaryDirectory) throws Exception {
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
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final Optional<ReloadEngine> engine = GrailsReloadAttacher.attachIfConfigured(
                context, new String[0], false, () -> { });
            assertTrue(engine.isPresent());
            assertTrue(GrailsReloadAttacher.attachIfConfigured(context, new String[0], false, () -> { }).isEmpty(),
                "second attach is a no-op");
            engine.get().close();
        }
    }

    @Test
    void rewrittenBindOwnerStillAttachesAfterANonOwnerReadyAttempt(@TempDir final Path temporaryDirectory)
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
        GrailsReloadAttacher.reserveRewrittenBind();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            assertTrue(GrailsReloadAttacher.attachIfConfigured(context, new String[0], false, () -> { }).isEmpty());
            final Optional<ReloadEngine> engine = GrailsReloadAttacher.attachIfConfigured(
                context, new String[0], true, () -> { });
            assertTrue(engine.isPresent());
            engine.get().close();
        }
    }

    @Test
    void holderBindFailurePropagatesWhenAPublicPortWasRewritten(@TempDir final Path temporaryDirectory)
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
        try (ServerSocket occupied = new ServerSocket(
                 0, 1, InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST));
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("local.server.port", "1")));
            context.refresh();
            assertThrows(IllegalStateException.class, () ->
                GrailsReloadAttacher.attachIfConfigured(
                    context, new String[] {"--server.port=" + occupied.getLocalPort()}, false, () -> { }));
            assertTrue(context.isActive());
        }
    }
}
