package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;

final class SpringContextRebuildHandlerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void adaptsSuccessfulFreshContextRebuild() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final SpringContextRebuildHandler handler = new SpringContextRebuildHandler(
            new ContextRebuilder(),
            changedSources -> new ContextRebuilder.RebuildRequest(
                oldContext,
                SpringContextRebuildHandlerTest::unrefreshedContext,
                List.<Path>of(),
                false,
                ignored -> { }));

        final RebuildOutcome outcome = handler.rebuild(List.of(Path.of("Changed.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertTrue(outcome.detail().contains("bean-definition snapshot cache not measured"), outcome::detail);
    }

    @Test
    void exposesRecoveryAsASeparateSecondPhase() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AnnotationConfigApplicationContext recovery = unrefreshedContext();
        final SpringContextRebuildHandler handler = new SpringContextRebuildHandler(
            new ContextRebuilder(),
            changedSources -> new ContextRebuilder.RebuildRequest(
                oldContext,
                FailingRefreshContext::new,
                () -> recovery,
                List.of(),
                false,
                ignored -> { }));

        final ContextReplacementOutcome replacement = handler.replace(List.of(Path.of("Changed.java")));

        assertTrue(replacement.recoveryRequired());
        assertFalse(recovery.isActive(), "recovery must wait for the engine to restore output");
        final RebuildOutcome recovered = handler.recover(List.of(Path.of("Changed.java")));
        assertTrue(recovered.success(), recovered::detail);
        assertTrue(recovery.isActive());
        recovery.close();
    }

    @Test
    void missingRecoveryFactoryAfterCurrentContextClosesRequiresRestartAndRejectsFutureReloads() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(source.getParent());
        writeSource(source, false);
        compile(source, output);
        final byte[] originalOutput = Files.readAllBytes(output.resolve("example/Reloadable.class"));
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final SpringContextRebuildHandler handler = new SpringContextRebuildHandler(
            new ContextRebuilder(),
            changedSources -> new ContextRebuilder.RebuildRequest(
                oldContext, FailingRefreshContext::new, List.of(output), false));
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());

        try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() { }, handler)) {
            writeSource(source, true);

            final ReloadOutcome terminal = engine.reloadNow(List.of(source));

            assertEquals(ReloadTier.JVM_RESTART, terminal.tier());
            assertFalse(terminal.applied());
            assertTrue(terminal.detail().contains("recovery unavailable"), terminal::detail);
            assertTrue(terminal.detail().contains("JVM restart required"), terminal::detail);
            assertArrayEquals(originalOutput, Files.readAllBytes(output.resolve("example/Reloadable.class")));
            final IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> engine.reloadNow(List.of(source)));
            assertTrue(rejected.getMessage().contains("unrecoverable"), rejected::getMessage);
        }
    }

    @Test
    void factoryFailureBeforeCurrentContextClosesRollsBackOutputAndLeavesEngineUsable() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("factory-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("factory-classes");
        Files.createDirectories(source.getParent());
        writeSource(source, false);
        compile(source, output);
        final byte[] originalOutput = Files.readAllBytes(output.resolve("example/Reloadable.class"));
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final SpringContextRebuildHandler handler = new SpringContextRebuildHandler(
            new ContextRebuilder(),
            changedSources -> new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> { throw new IllegalStateException("factory failed"); },
                List.of(output),
                false));
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());

        try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() { }, handler)) {
            writeSource(source, true);

            final ReloadOutcome first = engine.reloadNow(List.of(source));
            final ReloadOutcome second = engine.reloadNow(List.of(source));

            assertEquals(ReloadTier.CONTEXT_REBUILD, first.tier());
            assertFalse(first.applied());
            assertEquals(ReloadTier.CONTEXT_REBUILD, second.tier());
            assertFalse(second.applied());
            assertTrue(oldContext.isActive());
            assertArrayEquals(originalOutput, Files.readAllBytes(output.resolve("example/Reloadable.class")));
        } finally {
            oldContext.close();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"nothing", "rollback", "recovery"})
    void stackOverflowIsRecoverableOnlyWhenRollbackAndRecoverySucceed(final String failing) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("overflow-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("overflow-classes");
        Files.createDirectories(source.getParent());
        writeSource(source, false);
        compile(source, output);
        final byte[] originalOutput = Files.readAllBytes(output.resolve("example/Reloadable.class"));
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final StackOverflowError overflow = new StackOverflowError("simulated in the application");
        final AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext() {
            @Override
            public void refresh() {
                if (failing.equals("rollback")) {
                    deleteClassBackups(output.resolve("example"));
                }
                throw overflow;
            }
        };
        final AnnotationConfigApplicationContext recovery = failing.equals("recovery")
            ? new FailingRefreshContext() : unrefreshedContext();
        final SpringContextRebuildHandler handler = new SpringContextRebuildHandler(
            new ContextRebuilder(),
            changedSources -> new ContextRebuilder.RebuildRequest(
                oldContext, () -> replacement, () -> recovery, List.of(output), false, ignored -> { }));
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());

        try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() { }, handler)) {
            writeSource(source, true);
            if (failing.equals("nothing")) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertFalse(outcome.applied());
                assertTrue(outcome.detail().contains("StackOverflowError"), outcome::detail);
                assertTrue(outcome.detail().contains("previous context recovered"), outcome::detail);
                assertEquals(0, overflow.getSuppressed().length);
            } else {
                assertSame(overflow, assertThrows(StackOverflowError.class, () -> engine.reloadNow(List.of(source))));
                assertTrue(overflow.getSuppressed()[0].getMessage().contains(
                    failing.equals("rollback") ? "Class-output rollback failed" : "replacement refresh failed"),
                    overflow.getSuppressed()[0]::getMessage);
                assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(source)));
            }
            assertFalse(oldContext.isActive());
            assertEquals(failing.equals("nothing"), recovery.isActive());
            if (!failing.equals("rollback")) {
                assertArrayEquals(originalOutput, Files.readAllBytes(output.resolve("example/Reloadable.class")));
            }
        } finally {
            recovery.close();
        }
    }

    /** Removes the files that the engine needs to restore the previous class output. */
    private static void deleteClassBackups(final Path directory) {
        try (var files = Files.newDirectoryStream(directory, ".triumph-reload-backup-*")) {
            int deleted = 0;
            for (final Path backup : files) {
                Files.delete(backup);
                deleted++;
            }
            assertTrue(deleted > 0, "the engine must have kept a backup");
        } catch (final java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private static void writeSource(final Path source, final boolean structuralChange) throws Exception {
        Files.writeString(source, structuralChange
            ? "package example; public class Reloadable { public String message() { return \"two\"; }"
                + " public int added() { return 2; } }"
            : "package example; public class Reloadable { public String message() { return \"one\"; } }",
            StandardCharsets.UTF_8);
    }

    private static void compile(final Path source, final Path output) throws Exception {
        Files.createDirectories(output);
        try (var fileManager = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null)) {
            fileManager.setLocationFromPaths(javax.tools.StandardLocation.CLASS_OUTPUT, List.of(output));
            final boolean compiled = ToolProvider.getSystemJavaCompiler().getTask(
                null, fileManager, null, List.of("--release", "21"), null,
                fileManager.getJavaFileObjectsFromPaths(List.of(source))).call();
            assertTrue(compiled, "fixture compilation failed");
        }
    }

    private static AnnotationConfigApplicationContext refreshedContext() {
        final AnnotationConfigApplicationContext context = unrefreshedContext();
        context.refresh();
        return context;
    }

    private static AnnotationConfigApplicationContext unrefreshedContext() {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.register(TestConfiguration.class);
        return context;
    }

    static class TestConfiguration {
    }

    private static final class FailingRefreshContext extends AnnotationConfigApplicationContext {
        @Override
        public void refresh() {
            throw new IllegalStateException("replacement refresh failed");
        }
    }
}
