package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.CompilationProvenance;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;
import com.triumphinteractive.reload.engine.RetiredClasses;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/** Covers a Grails project whose plain Java classes are in {@code classes/java/main}. */
class RetiredJavaClassesTest {
    private static final Set<String> GONE_CLASSES = Set.of("example.Gone", "example.Gone$Nested", "example.GoneExtra");

    @TempDir
    private Path project;
    private Path sources;
    private Path groovy;
    private Path javaOutput;
    private Path gone;
    private Path goneClass;
    private Path nestedClass;
    private Path helperClass;
    private Path extraClass;
    private Path relocated;
    private AtomicReference<ConfigurableApplicationContext> serving;
    private GrailsContextRebuilder rebuilder;

    @BeforeEach
    void compileProject() throws IOException {
        sources = Files.createDirectories(project.resolve("src/main/java")).toRealPath();
        final Path root = project.toRealPath().resolve("build/classes");
        groovy = Files.createDirectories(root.resolve("groovy/main"));
        javaOutput = Files.createDirectories(root.resolve("java/main"));
        gone = source("example/Gone.java",
            "package example; public class Gone { static class Nested { } } class GoneExtra { }");
        relocated = source("elsewhere/Relocated.java", "package example.moved; public class Relocated { }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", javaOutput.toString(), gone.toString(), relocated.toString(),
            source("example/Gone$Helper.java", "package example; public class Gone$Helper { }").toString(),
            source("example/GoneToo.java", "package example; public class GoneToo { }").toString()));
        goneClass = javaOutput.resolve("example/Gone.class");
        nestedClass = javaOutput.resolve("example/Gone$Nested.class");
        helperClass = javaOutput.resolve("example/Gone$Helper.class");
        extraClass = javaOutput.resolve("example/GoneExtra.class");
        serving = new AtomicReference<>(activeContext());
    }

    @AfterEach
    void closeApplication() {
        if (rebuilder != null) {
            rebuilder.close();
        }
        serving.get().close();
    }

    @Test
    void removesOnlyTheClassesOwnedByTheDeletedSource() throws Exception {
        Files.delete(gone);
        final GenericApplicationContext replacement = activeContext();
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES),
            (name, loader, outputs, changed) -> {
                for (final String retired : GONE_CLASSES) {
                    assertThrows(ClassNotFoundException.class, () -> loader.loadClass(retired));
                }
                assertEquals("example.Gone$Helper", loader.loadClass("example.Gone$Helper").getName());
                assertEquals("example.GoneToo", loader.loadClass("example.GoneToo").getName());
                return arguments -> replacement;
            });

        assertTrue(outcome.outcome().success(), outcome.outcome()::detail);
        assertFalse(Files.exists(goneClass));
        assertFalse(Files.exists(nestedClass));
        assertFalse(Files.exists(extraClass), "a further top-level class goes with its source");
        assertTrue(Files.exists(helperClass), "Gone$Helper.java still owns this class");
        assertEquals(List.of(), stagingDirectories());
    }

    @Test
    void refusesToGuessTheOwnerFromTheFileName() throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);

        final ContextReplacementOutcome unknown = replace(Map.of(), this::mustNotPrepare);
        assertFalse(unknown.outcome().success());
        assertFalse(unknown.recoveryRequired());
        assertTrue(unknown.outcome().detail().contains("JVM restart required"), unknown.outcome()::detail);

        final RebuildOutcome legacy = rebuilder.replace(List.of(gone));
        assertFalse(legacy.success());
        assertTrue(legacy.detail().contains("JVM restart required"), legacy::detail);
        assertArrayEquals(before, Files.readAllBytes(goneClass));
        assertTrue(serving.get().isActive());
    }

    @Test
    void failedRebuildRestoresEveryClass() throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final byte[] nested = Files.readAllBytes(nestedClass);
        final byte[] extra = Files.readAllBytes(extraClass);
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), (name, loader, outputs, changed) -> {
            assertFalse(Files.exists(goneClass));
            throw new IllegalStateException("simulated preflight failure");
        });

        assertFalse(outcome.outcome().success());
        assertFalse(outcome.terminal(), outcome.outcome()::detail);
        assertArrayEquals(before, Files.readAllBytes(goneClass));
        assertArrayEquals(nested, Files.readAllBytes(nestedClass));
        assertArrayEquals(extra, Files.readAllBytes(extraClass));
        assertEquals(List.of(), stagingDirectories());
    }

    @Test
    void classRegeneratedDuringTheRebuildIsKeptAndRequiresAJvmRestart() throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final byte[] nested = Files.readAllBytes(nestedClass);
        final byte[] regenerated = Files.readAllBytes(helperClass);
        // The conflict appears after the serving context closed, so recovery would otherwise be offered.
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES),
            (name, loader, outputs, changed) -> arguments -> {
                Files.write(goneClass, regenerated);
                throw new IllegalStateException("simulated startup failure");
            });

        assertTrue(outcome.terminal(), outcome.outcome()::detail);
        assertFalse(outcome.recoveryRequired());
        assertTrue(outcome.outcome().detail().contains("another build wrote a different class"), outcome.outcome()::detail);
        assertArrayEquals(regenerated, Files.readAllBytes(goneClass), "the other build's class must survive");
        assertArrayEquals(nested, Files.readAllBytes(nestedClass), "classes without a conflict are restored");
        final Path staged = stagingDirectories().getFirst();
        try (Stream<Path> kept = Files.list(staged)) {
            final List<Path> backups = kept.toList();
            assertEquals(1, backups.size());
            assertArrayEquals(before, Files.readAllBytes(backups.getFirst()));
        }
        assertFalse(rebuilder.recover(List.of(gone)).success(), "no context may start from the mixed output");
    }

    @Test
    void classReplacedAfterItsOwnerWasVerifiedIsNotRetired() throws Exception {
        Files.delete(gone);
        final byte[] nested = Files.readAllBytes(nestedClass);
        final byte[] external = Files.readAllBytes(helperClass);
        final Map<Path, RetiredClasses> verified = verified(Map.of(gone, GONE_CLASSES));
        Files.write(goneClass, external);
        rebuilder = rebuilder(this::mustNotPrepare);
        final ContextReplacementOutcome replaced = rebuilder.replacePhase(List.of(gone), verified, () -> { });

        assertFalse(replaced.outcome().success());
        assertFalse(replaced.terminal(), replaced.outcome()::detail);
        assertTrue(replaced.outcome().detail().contains("another build may own it now"), replaced.outcome()::detail);
        assertArrayEquals(external, Files.readAllBytes(goneClass));
        assertArrayEquals(nested, Files.readAllBytes(nestedClass), "no class moves before every class is checked");

        // Ownership of the published copy says nothing about a file in the Java output.
        final ContextReplacementOutcome publishedOnly = rebuilder.replacePhase(List.of(gone),
            Map.of(gone, new RetiredClasses(GONE_CLASSES, Map.of())), () -> { });
        assertFalse(publishedOnly.outcome().success());
        assertArrayEquals(external, Files.readAllBytes(goneClass));
        assertEquals(List.of(), stagingDirectories());
        assertTrue(serving.get().isActive());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void classRegeneratedDuringASuccessfulStartRejectsTheReplacement(final boolean identical) throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final byte[] nested = Files.readAllBytes(nestedClass);
        final byte[] regenerated = identical ? before : Files.readAllBytes(helperClass);
        final GenericApplicationContext replacement = activeContext();
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES),
            (name, loader, outputs, changed) -> arguments -> {
                Files.write(goneClass, regenerated);
                return replacement;
            });

        assertFalse(outcome.outcome().success(), outcome.outcome()::detail);
        assertTrue(outcome.outcome().detail().contains("although its source is deleted"), outcome.outcome()::detail);
        assertEquals(!identical, outcome.terminal(), "only a different class makes the output unrestorable");
        assertEquals(identical, outcome.recoveryRequired());
        assertFalse(replacement.isActive(), "the rejected application must not keep running");
        assertArrayEquals(regenerated, Files.readAllBytes(goneClass), "the other build's class must survive");
        assertArrayEquals(nested, Files.readAllBytes(nestedClass));
    }

    @Test
    void classRegeneratedDuringPostStartValidationRejectsTheReplacement() throws Exception {
        Files.delete(gone);
        final byte[] regenerated = Files.readAllBytes(helperClass);
        final GenericApplicationContext replacement = activeContext();
        rebuilder = rebuilder((name, loader, outputs, changed) -> arguments -> replacement);
        final ContextReplacementOutcome outcome = rebuilder.replacePhase(
            List.of(gone), verified(Map.of(gone, GONE_CLASSES)), () -> {
                try {
                    Files.write(goneClass, regenerated);
                } catch (final IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });

        assertTrue(outcome.terminal(), outcome.outcome()::detail);
        assertArrayEquals(regenerated, Files.readAllBytes(goneClass));
        assertFalse(replacement.isActive());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"prepare", "start", "wrapped start", "close"})
    void fatalErrorPropagatesAfterTheClassesAreRestored(final String phase) throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in " + phase);
        final GenericApplicationContext replacement = new GenericApplicationContext() {
            private boolean failed;

            @Override
            public void close() {
                super.close();
                if (!failed) {
                    failed = true;
                    throw fatal;
                }
            }
        };
        replacement.refresh();
        rebuilder = rebuilder((name, loader, outputs, changed) -> {
            if (phase.equals("prepare")) {
                throw fatal;
            }
            return arguments -> {
                switch (phase) {
                    case "start" -> throw fatal;
                    // Spring Boot wraps an error from application startup like this.
                    case "wrapped start" -> throw new IllegalStateException(fatal);
                    default -> { }
                }
                return replacement;
            };
        });

        assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> rebuilder.replacePhase(
            List.of(gone), verified(Map.of(gone, GONE_CLASSES)), () -> {
                throw new IllegalStateException("validation failed");
            })));
        assertArrayEquals(before, Files.readAllBytes(goneClass));
        assertEquals(List.of(), stagingDirectories());
        assertFalse(rebuilder.recover(List.of(gone)).success(), "a failing JVM must not start another context");
        if (phase.equals("close")) {
            assertEquals("validation failed", fatal.getSuppressed()[0].getMessage());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "false, start", "true, start", "false, validation", "true, validation"})
    void classThatWasGoneBeforeTheRebuildMustNotComeBack(final boolean identical, final String phase) throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final byte[] nested = Files.readAllBytes(nestedClass);
        final byte[] regenerated = identical ? before : Files.readAllBytes(helperClass);
        final Map<Path, RetiredClasses> verified = verified(Map.of(gone, GONE_CLASSES));
        // Another build removes the class after its owner was verified, then writes it again.
        Files.delete(goneClass);
        final GenericApplicationContext replacement = activeContext();
        rebuilder = rebuilder((name, loader, outputs, changed) -> arguments -> {
            if (phase.equals("start")) {
                Files.write(goneClass, regenerated);
            }
            return replacement;
        });
        final ContextReplacementOutcome outcome = rebuilder.replacePhase(List.of(gone), verified, () -> {
            if (phase.equals("validation")) {
                try {
                    Files.write(goneClass, regenerated);
                } catch (final IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }
        });

        assertFalse(outcome.outcome().success(), outcome.outcome()::detail);
        assertTrue(outcome.outcome().detail().contains("although its source is deleted"), outcome.outcome()::detail);
        assertEquals(!identical, outcome.terminal(), "only a different class makes the output unrestorable");
        assertEquals(identical, outcome.recoveryRequired());
        assertFalse(replacement.isActive(), "the rejected application must not keep running");
        assertArrayEquals(regenerated, Files.readAllBytes(goneClass), "the other build's class must survive");
        assertArrayEquals(nested, Files.readAllBytes(nestedClass));
        assertEquals(identical ? List.of() : 1, identical ? stagingDirectories() : stagingDirectories().size());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void outputThatDidNotExistBeforeTheRebuildMustNotGainARetiredClass(final boolean written) throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final Map<Path, RetiredClasses> verified = verified(Map.of(gone, GONE_CLASSES));
        deleteTree(javaOutput);
        final GenericApplicationContext replacement = activeContext();
        rebuilder = rebuilder((name, loader, outputs, changed) -> arguments -> {
            if (written) {
                Files.createDirectories(goneClass.getParent());
                Files.write(goneClass, before);
            }
            return replacement;
        });
        final ContextReplacementOutcome outcome = rebuilder.replacePhase(List.of(gone), verified, () -> { });

        assertEquals(!written, outcome.outcome().success(), outcome.outcome()::detail);
        assertEquals(written, outcome.recoveryRequired());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"prepare", "start", "wrapped start"})
    void endlessRecursionInANewBeanRecoversThePreviousApplication(final String phase) throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final AtomicInteger starts = new AtomicInteger();
        final GenericApplicationContext recovered = activeContext();
        final ConfigurableApplicationContext previous = serving.get();
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), (name, loader, outputs, changed) -> {
            if (phase.equals("prepare")) {
                recurse();
            }
            return arguments -> {
                if (starts.incrementAndGet() > 1) {
                    return recovered;
                }
                if (phase.equals("start")) {
                    recurse();
                }
                try {
                    recurse();
                    return recovered;
                } catch (final StackOverflowError overflow) {
                    // Spring Boot wraps an error from application startup like this.
                    throw new IllegalStateException(overflow);
                }
            };
        });

        assertFalse(outcome.outcome().success());
        assertFalse(outcome.terminal(), outcome.outcome()::detail);
        assertTrue(outcome.outcome().detail().contains("StackOverflowError"), outcome.outcome()::detail);
        assertArrayEquals(before, Files.readAllBytes(goneClass), "the classes must be restored first");
        assertEquals(List.of(), stagingDirectories());
        if (phase.equals("prepare")) {
            assertFalse(outcome.recoveryRequired());
            assertTrue(previous.isActive(), "the previous application never stopped");
        } else {
            assertTrue(outcome.recoveryRequired(), outcome.outcome()::detail);
            final RebuildOutcome recovery = rebuilder.recover(List.of(gone));
            assertTrue(recovery.success(), recovery::detail);
            assertSame(recovered, serving.get());
        }
    }

    private static int recurse() {
        return 1 + recurse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "close previous", "validation", "cleanup", "restoration", "start with out of memory"})
    void stackOverflowOutsideASimpleStartupFailureStaysFatal(final String phase) throws Exception {
        Files.delete(gone);
        final StackOverflowError overflow = new StackOverflowError("simulated in " + phase);
        final byte[] regenerated = Files.readAllBytes(helperClass);
        if (phase.equals("close previous")) {
            serving.get().close();
            serving.set(closing(overflow));
        }
        final GenericApplicationContext replacement = phase.equals("cleanup") ? closing(overflow) : activeContext();
        rebuilder = rebuilder((name, loader, outputs, changed) -> arguments -> {
            if (phase.equals("restoration")) {
                Files.write(goneClass, regenerated);
                throw overflow;
            }
            if (phase.equals("start with out of memory")) {
                overflow.addSuppressed(new OutOfMemoryError("simulated"));
                throw overflow;
            }
            return replacement;
        });

        assertSame(overflow, assertThrows(StackOverflowError.class, () -> rebuilder.replacePhase(
            List.of(gone), verified(Map.of(gone, GONE_CLASSES)), () -> {
                if (phase.equals("validation")) {
                    throw overflow;
                }
                throw new IllegalStateException("validation failed");
            })));
        assertFalse(rebuilder.recover(List.of(gone)).success(), "a failing JVM must not start another context");
        if (phase.equals("restoration")) {
            assertTrue(overflow.getSuppressed()[0].getMessage().contains("restoration is incomplete"));
        }
    }

    /** Creates an active context whose first close stops it and then fails. */
    private static GenericApplicationContext closing(final Error failure) {
        final GenericApplicationContext context = new GenericApplicationContext() {
            private boolean failed;

            @Override
            public void close() {
                super.close();
                if (!failed) {
                    failed = true;
                    throw failure;
                }
            }
        };
        context.refresh();
        return context;
    }

    @Test
    void fatalErrorDuringRecoveryPropagates() throws Exception {
        Files.delete(gone);
        final StackOverflowError fatal = new StackOverflowError("simulated in recovery");
        final AtomicInteger starts = new AtomicInteger();
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES),
            (name, loader, outputs, changed) -> arguments -> {
                if (starts.incrementAndGet() == 1) {
                    throw new IllegalStateException("simulated startup failure");
                }
                throw fatal;
            });
        assertTrue(outcome.recoveryRequired(), outcome.outcome()::detail);
        assertSame(fatal, assertThrows(StackOverflowError.class, () -> rebuilder.recover(List.of(gone))));
    }

    @Test
    void linkedOutputRootIsRejected() throws Exception {
        final Path outside = project.toRealPath().resolve("outside");
        Files.move(javaOutput, outside);
        link(javaOutput, outside);
        Files.delete(gone);
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), this::mustNotPrepare);

        assertFalse(outcome.outcome().success());
        assertTrue(outcome.outcome().detail().contains("is a link"), outcome.outcome()::detail);
        assertTrue(Files.exists(outside.resolve("example/Gone.class")), "a class behind a link must not be touched");
        assertEquals(List.of(), stagingDirectories());
    }

    @Test
    void identicalRegeneratedClassIsARestoredClass() throws Exception {
        Files.delete(gone);
        final byte[] before = Files.readAllBytes(goneClass);
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), (name, loader, outputs, changed) -> {
            Files.write(goneClass, before);
            throw new IllegalStateException("simulated preflight failure");
        });

        assertFalse(outcome.terminal(), outcome.outcome()::detail);
        assertArrayEquals(before, Files.readAllBytes(goneClass));
        assertEquals(List.of(), stagingDirectories());
    }

    @Test
    void lostStagedClassRequiresAJvmRestart() throws Exception {
        Files.delete(gone);
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), (name, loader, outputs, changed) -> {
            for (final Path staging : stagingDirectories()) {
                deleteTree(staging);
            }
            throw new IllegalStateException("simulated preflight failure");
        });

        assertTrue(outcome.terminal(), outcome.outcome()::detail);
        assertTrue(outcome.outcome().detail().contains("staged class is missing"), outcome.outcome()::detail);
    }

    @Test
    void linkedPackageDirectoryIsRejectedBeforeAnyClassMoves() throws Exception {
        final Path outside = project.resolve("outside");
        Files.move(javaOutput.resolve("example"), outside);
        link(javaOutput.resolve("example"), outside);
        Files.delete(gone);
        Files.delete(relocated);
        // The unlinked class comes first, so a check inside the move loop would already have moved it.
        rebuilder = rebuilder(this::mustNotPrepare);
        final ContextReplacementOutcome outcome = rebuilder.replacePhase(List.of(relocated, gone),
            verified(Map.of(relocated, Set.of("example.moved.Relocated"), gone, GONE_CLASSES)), () -> { });

        assertFalse(outcome.outcome().success());
        assertFalse(outcome.terminal(), outcome.outcome()::detail);
        assertTrue(Files.exists(outside.resolve("Gone.class")), "a class behind a link must not be touched");
        assertTrue(Files.exists(outside.resolve("moved/Relocated.class")));
        assertEquals(List.of(), stagingDirectories());
    }

    @Test
    void nonRegularClassFileIsRejectedBeforeAnyClassMoves() throws Exception {
        Files.delete(gone);
        Files.delete(extraClass);
        Files.createDirectory(extraClass);
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), this::mustNotPrepare);

        assertFalse(outcome.outcome().success());
        assertTrue(outcome.outcome().detail().contains("not a regular file"), outcome.outcome()::detail);
        assertTrue(Files.exists(goneClass));
        assertTrue(Files.exists(nestedClass));
        assertEquals(List.of(), stagingDirectories());
    }

    @Test
    void classNameOutsideTheOutputIsRejected() throws Exception {
        Files.delete(gone);
        final Path outside = Files.write(javaOutput.resolveSibling("Outside.class"), Files.readAllBytes(goneClass));
        final ContextReplacementOutcome outcome = replace(
            Map.of(gone, Set.of("/../../Outside")), this::mustNotPrepare);

        assertFalse(outcome.outcome().success());
        assertTrue(Files.exists(outside));
    }

    @Test
    void restorationDoesNotFollowALinkCreatedDuringTheRebuild() throws Exception {
        Files.delete(gone);
        final Path outside = Files.createDirectory(project.resolve("outside"));
        final ContextReplacementOutcome outcome = replace(Map.of(gone, GONE_CLASSES), (name, loader, outputs, changed) -> {
            Files.move(javaOutput.resolve("example"), project.resolve("moved-away"));
            link(javaOutput.resolve("example"), outside);
            throw new IllegalStateException("simulated preflight failure");
        });

        assertTrue(outcome.terminal(), outcome.outcome()::detail);
        try (Stream<Path> written = Files.list(outside)) {
            assertEquals(List.of(), written.toList());
        }
    }

    @Test
    void engineRemovesAnUntouchedJavaSourceFromTheRunningApplication() throws Exception {
        final AtomicInteger starts = new AtomicInteger();
        final GenericApplicationContext replacement = activeContext();
        try (URLClassLoader loader = applicationLoader();
             ReloadEngine engine = engine(loader, (name, fresh, outputs, changed) -> arguments -> {
                 starts.incrementAndGet();
                 return replacement;
             })) {
            Files.delete(gone);
            final ReloadOutcome outcome = engine.reloadNow(List.of(gone));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(1, starts.get());
            assertFalse(Files.exists(goneClass));
            assertFalse(Files.exists(nestedClass));
            assertFalse(Files.exists(extraClass));
            assertTrue(Files.exists(helperClass));
            final ClassLoader active = rebuilder.activeClassLoader();
            assertThrows(ClassNotFoundException.class, () -> active.loadClass("example.Gone"));
            assertThrows(ClassNotFoundException.class, () -> active.loadClass("example.GoneExtra"));
            assertEquals("example.Gone$Helper", active.loadClass("example.Gone$Helper").getName());
        }
    }

    @Test
    void engineUsesTheDeclaredPackageInsteadOfTheDirectory() throws Exception {
        final GenericApplicationContext replacement = activeContext();
        try (URLClassLoader loader = applicationLoader();
             ReloadEngine engine = engine(loader, (name, fresh, outputs, changed) -> arguments -> replacement)) {
            Files.delete(relocated);
            final ReloadOutcome outcome = engine.reloadNow(List.of(relocated));

            assertTrue(outcome.applied(), outcome::detail);
            assertFalse(Files.exists(javaOutput.resolve("example/moved/Relocated.class")));
            assertTrue(Files.exists(goneClass));
        }
    }

    @Test
    void engineStopsWhenTheOutputCannotBeRestored() throws Exception {
        final byte[] regenerated = Files.readAllBytes(helperClass);
        try (URLClassLoader loader = applicationLoader();
             ReloadEngine engine = engine(loader, (name, fresh, outputs, changed) -> {
                 Files.write(goneClass, regenerated);
                 throw new IllegalStateException("simulated preflight failure");
             })) {
            Files.delete(gone);
            final ReloadOutcome outcome = engine.reloadNow(List.of(gone));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
            assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(gone)));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"nothing", "rollback", "recovery", "fatal recovery"})
    void engineKeepsTheStackOverflowUntilRollbackAndRecoverySucceed(final String failing) throws Exception {
        final StackOverflowError overflow = new StackOverflowError("simulated in the application");
        final OutOfMemoryError stronger = new OutOfMemoryError("simulated in recovery");
        final AtomicInteger starts = new AtomicInteger();
        final GenericApplicationContext recovered = activeContext();
        final ConfigurableApplicationContext previous = serving.get();
        final Path published = groovy.resolve("example/Gone.class");
        try (URLClassLoader loader = applicationLoader();
             ReloadEngine engine = engine(loader, (name, fresh, outputs, changed) -> arguments -> {
                 if (starts.incrementAndGet() == 1) {
                     assertTrue(Files.isRegularFile(published), "the engine must have published the edit");
                     if (failing.equals("rollback")) {
                         // The engine cannot remove its class while a directory with content is in its place.
                         Files.delete(published);
                         Files.createDirectories(published.resolve("occupied"));
                     }
                     throw new IllegalStateException(overflow);
                 }
                 switch (failing) {
                     case "recovery" -> throw new IllegalStateException("simulated in recovery");
                     case "fatal recovery" -> throw stronger;
                     default -> {
                         return recovered;
                     }
                 }
             })) {
            Files.writeString(gone, "package example; public class Gone { int added = 1;"
                + " static class Nested { } } class GoneExtra { }");
            if (failing.equals("nothing")) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(gone));

                assertFalse(outcome.applied());
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertTrue(outcome.detail().contains("previous context recovered"), outcome::detail);
                assertSame(recovered, serving.get());
                assertEquals(0, overflow.getSuppressed().length);
            } else {
                final Error primary = assertThrows(Error.class, () -> engine.reloadNow(List.of(gone)));
                final Throwable suppressed = primary.getSuppressed()[0];
                if (failing.equals("fatal recovery")) {
                    assertSame(stronger, primary);
                    assertSame(overflow, suppressed);
                } else {
                    assertSame(overflow, primary);
                    assertTrue(suppressed.getMessage().contains(failing.equals("rollback")
                        ? "Class-output rollback failed" : "simulated in recovery"), suppressed::getMessage);
                }
                assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(gone)));
            }
            assertEquals(failing.equals("rollback") ? 1 : 2, starts.get());
            assertFalse(previous.isActive());
            if (!failing.equals("rollback")) {
                assertFalse(Files.exists(published), "the class output must be rolled back");
            }
        } finally {
            recovered.close();
        }
    }

    @Test
    void oneCallReplacementThrowsTheStackOverflowWhenRecoveryFails() {
        final StackOverflowError overflow = new StackOverflowError("simulated in the application");
        final AtomicInteger starts = new AtomicInteger();
        rebuilder = rebuilder((name, loader, outputs, changed) -> arguments -> {
            if (starts.incrementAndGet() == 1) {
                throw overflow;
            }
            throw new IllegalStateException("simulated in recovery");
        });

        assertSame(overflow, assertThrows(StackOverflowError.class, () -> rebuilder.replace(List.of(gone))));
        assertTrue(overflow.getSuppressed()[0].getMessage().contains("simulated in recovery"));
    }

    @Test
    void handlerReplacesTheContextForARetiredClassThatThePolicyWouldRefreshInPlace() {
        final AtomicInteger replacements = new AtomicInteger();
        final GrailsContextRebuildHandler handler = handler(changed -> {
            replacements.incrementAndGet();
            return RebuildOutcome.success(Duration.ZERO, "replaced");
        }, false);
        final Path controller = Path.of("grails-app/controllers/example/PlainController.java");

        assertTrue(handler.replace(List.of(controller), Map.of(controller, new RetiredClasses(Set.of(), Map.of()))).outcome().success());
        assertEquals(0, replacements.get(), "nothing was retired");
        assertTrue(handler.replace(List.of(controller), Map.of(controller, new RetiredClasses(Set.of("example.PlainController"), Map.of())))
            .outcome().success());
        assertEquals(1, replacements.get());
    }

    private ContextReplacementOutcome replace(
        final Map<Path, Set<String>> ownership,
        final GrailsContextRebuilder.ApplicationPreparer preparer
    ) throws IOException {
        rebuilder = rebuilder(preparer);
        return rebuilder.replacePhase(List.of(gone), verified(ownership), () -> { });
    }

    /** Records the current content of every class as the content whose owner was verified. */
    private Map<Path, RetiredClasses> verified(final Map<Path, Set<String>> ownership) throws IOException {
        final Map<Path, RetiredClasses> verified = new java.util.LinkedHashMap<>();
        for (final Map.Entry<Path, Set<String>> entry : ownership.entrySet()) {
            final Map<String, Set<String>> siblings = new java.util.LinkedHashMap<>();
            for (final String name : entry.getValue()) {
                final Path file = javaOutput.resolve(name.replace('.', '/').replaceFirst("^/+", "") + ".class");
                siblings.put(name, Files.isRegularFile(file) ? Set.of(RetiredClasses.digest(Files.readAllBytes(file)))
                    : Set.of());
            }
            verified.put(entry.getKey(), new RetiredClasses(Set.of(), siblings));
        }
        return verified;
    }

    private GrailsContextRebuilder rebuilder(final GrailsContextRebuilder.ApplicationPreparer preparer) {
        return new GrailsContextRebuilder(serving, "example.Application", List.of(groovy, javaOutput),
            getClass().getClassLoader(), Set.of("example."), new String[0], preparer);
    }

    /** Starts the engine as after a Gradle build whose provenance matches, so nothing recompiles first. */
    private ReloadEngine engine(final URLClassLoader loader, final GrailsContextRebuilder.ApplicationPreparer preparer)
        throws IOException {
        final Path snapshot = project.resolve("snapshot");
        CompilationProvenance.capture(List.of(sources), groovy, snapshot);
        CompilationProvenance.publish(List.of(sources), groovy, snapshot);
        assertTrue(CompilationProvenance.matches(List.of(sources), groovy));
        rebuilder = rebuilder(preparer);
        return new ReloadEngine(new EngineConfig(
            List.of(sources), groovy, Duration.ofMillis(10), Duration.ofMillis(10), loader),
            new ReloadListener() { }, handler(rebuilder, true));
    }

    private URLClassLoader applicationLoader() throws IOException {
        return new URLClassLoader(new URL[] {groovy.toUri().toURL(), javaOutput.toUri().toURL()}, getClass().getClassLoader());
    }

    private static GrailsContextRebuildHandler handler(final GrailsContextReplacement replacement, final boolean structural) {
        final GrailsRuntime runtime = (GrailsRuntime) Proxy.newProxyInstance(
            RetiredJavaClassesTest.class.getClassLoader(), new Class<?>[] {GrailsRuntime.class},
            (proxy, method, arguments) -> method.getReturnType() == GrailsOperationResult.class
                ? GrailsOperationResult.completed()
                : method.isDefault() ? java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, arguments) : null);
        return new GrailsContextRebuildHandler(new GrailsRefreshSequencer(), runtime,
            changed -> changed.stream().map(source -> new GrailsRefreshSequencer.ChangedArtefact(
                source, ArtefactClassifier.classify(source), null, structural, structural)).toList(), replacement);
    }

    private GrailsContextRebuilder.PreparedApplication mustNotPrepare(
        final String name, final ClassLoader loader, final List<Path> outputs, final List<Path> changed) {
        throw new AssertionError("the batch must be rejected before the application is prepared");
    }

    private Path source(final String name, final String content) throws IOException {
        final Path file = sources.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private List<Path> stagingDirectories() throws IOException {
        try (Stream<Path> siblings = Files.list(javaOutput.getParent())) {
            return siblings.filter(path -> path.getFileName().toString().startsWith(".triumph-retired-")).toList();
        }
    }

    private static void deleteTree(final Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            for (final Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    /** Creates a junction on Windows, which needs no privilege, and a symbolic link elsewhere. */
    private static void link(final Path link, final Path target) throws IOException {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            Files.createSymbolicLink(link, target);
            return;
        }
        final Process process = new ProcessBuilder(
            "cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "mklink did not finish");
            assertEquals(0, process.exitValue(), "mklink failed");
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        } finally {
            process.destroyForcibly();
        }
    }

    private static GenericApplicationContext activeContext() {
        final GenericApplicationContext context = new GenericApplicationContext();
        context.refresh();
        return context;
    }
}
