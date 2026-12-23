package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.watch.WatchBatch;
import com.triumphinteractive.reload.watch.WatchEventKind;
import com.triumphinteractive.reload.watch.WatchedFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The engine must not claim an edit is live, lose a failed edit, or announce a reload that did not happen. */
class ReloadHonestyTest {
    private static final String FIRST = """
        package example;
        public class First { public String text() { return "one"; } }
        """;
    private static final String SECOND = """
        package example;
        public class Second { static int limit = 1; public int read() { return limit; } }
        """;

    @TempDir
    private Path directory;
    private Path sources;
    private Path output;
    private Path first;
    private Path second;
    private java.net.URLClassLoader loader;
    private final RecordingListener listener = new RecordingListener();
    private final AtomicInteger redefinitions = new AtomicInteger();
    private final List<List<Path>> rebuilds = new ArrayList<>();
    private final AtomicReference<Error> handlerError = new AtomicReference<>();
    private Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner =
        replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO);
    private PostRedefinitionHandler postRedefinition;
    private ResourceEvictionHandler evictions;
    private TransactionalResourcePublisher resourcePublisher;
    private EnhancedRedefinitionPolicy policy = request -> true;
    private ContextRebuildHandler rebuildHandler;
    private ReloadEngine.FileOperations fileOperations = ReloadEngine.defaultFileOperations();

    @BeforeEach
    void compileApplication() throws Exception {
        sources = directory.resolve("src");
        output = directory.resolve("classes");
        Files.createDirectories(sources.resolve("example"));
        first = Files.writeString(sources.resolve("example/First.java"), FIRST).toAbsolutePath().normalize();
        second = Files.writeString(sources.resolve("example/Second.java"), SECOND).toAbsolutePath().normalize();
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(first, second), output).success());
        }
    }

    @Test
    void initializerEditRebuildsInsteadOfClaimingAnInPlaceReload() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(second, SECOND.replace("limit = 1", "limit = 2"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(second));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertEquals(List.of(List.of(second)), rebuilds);
            assertEquals(0, redefinitions.get());
            assertTrue(outcome.detail().contains("compiled 1 of 2 sources"), outcome::detail);

            // The new initializer is now the baseline, so an ordinary body edit is in place again.
            Files.writeString(second, SECOND.replace("limit = 1", "limit = 2").replace("return limit", "return -limit"));
            assertEquals(ReloadTier.IN_PLACE, engine.reloadNow(List.of(second)).tier());
            assertEquals(1, redefinitions.get());
        }
    }

    @Test
    void initializerEditWithoutARebuildHandlerIsNotApplied() throws Exception {
        final ReloadEngine engine = new ReloadEngine(config(), listener);
        try (engine) {
            Files.writeString(second, SECOND.replace("limit = 1", "limit = 2"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(second));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.detail().startsWith("Class initializer or constructor change detected"), outcome::detail);
        }
    }

    @Test
    void enhancedBatchIsDeniedWhenACompanionOnlyChangesItsInitializer() throws Exception {
        try (ReloadEngine engine = engine(true)) {
            Files.writeString(first, FIRST.replace("return \"one\"; }", "return \"two\"; } public int added() { return 1; }"));
            Files.writeString(second, SECOND.replace("return limit", "return -limit"));
            assertEquals(ReloadTier.IN_PLACE_ENHANCED, engine.reloadNow(List.of(first, second)).tier());

            Files.writeString(first, Files.readString(first).replace("added()", "renamed()"));
            Files.writeString(second, Files.readString(second).replace("limit = 1", "limit = 2"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(first, second));

            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(1, rebuilds.size());
        }
    }

    @Test
    void structuralEditWithAChangedInitializerIsNotRedefined() throws Exception {
        try (ReloadEngine engine = engine(true)) {
            final String added = SECOND.replace("public int read()", "public int added() { return 1; } public int read()");
            Files.writeString(second, added);
            assertEquals(ReloadTier.IN_PLACE_ENHANCED, engine.reloadNow(List.of(second)).tier());

            Files.writeString(second, added.replace("added()", "renamed()").replace("limit = 1", "limit = 2"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(second));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(1, redefinitions.get());
            assertEquals(1, rebuilds.size());
        }
    }

    @Test
    void initializerDiagnosticNeedsAnInitializerDifference() throws Exception {
        final ReloadEngine engine = new ReloadEngine(config(), listener);
        try (engine) {
            // The companion class disappears, so a rebuild is required although no initializer changed.
            Files.writeString(first, FIRST + "class Extra { }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertFalse(outcome.detail().contains("initializer"), outcome::detail);
        }
        final com.triumphinteractive.reload.core.FileChange body = new com.triumphinteractive.reload.core.FileChange(
            first, com.triumphinteractive.reload.core.ChangeKind.MODIFIED,
            compiled(FIRST), compiled(FIRST.replace("one", "two")));
        final com.triumphinteractive.reload.core.FileChange initializer = new com.triumphinteractive.reload.core.FileChange(
            first, com.triumphinteractive.reload.core.ChangeKind.MODIFIED,
            compiled(FIRST), compiled(FIRST.replace("{ public", "{ { System.nanoTime(); } public")));
        assertFalse(ReloadEngine.containsOnlyInitializerChanges(new ChangeSet(List.of(body)), ignored -> false, name -> null));
        assertTrue(ReloadEngine.containsOnlyInitializerChanges(new ChangeSet(List.of(initializer)), ignored -> false, name -> null));
        assertFalse(ReloadEngine.containsOnlyInitializerChanges(new ChangeSet(List.of(initializer)), ignored -> true, name -> null),
            "a proved compiler difference is not an initializer edit");
    }

    private byte[] compiled(final String source) throws Exception {
        final Path root = Files.createTempDirectory(directory, "compiled");
        final Path file = Files.writeString(root.resolve("First.java"), source);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
            null, null, null, "-d", root.toString(), file.toString()));
        return Files.readAllBytes(root.resolve("example/First.class"));
    }

    @Test
    void immediatelyInvokedClosureEditRebuildsWhenOnlyTheClosureClassChanges() throws Exception {
        final String source = "package example\nclass Page { static final TITLE = { 'old' }(); static later = { 'deferred' } }";
        final Path page = Files.writeString(sources.resolve("example/Page.groovy"), source).toAbsolutePath().normalize();
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(first, second, page), output).success());
        }
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(page, source.replace("'deferred'", "'changed'"));
            final ReloadOutcome stored = engine.reloadNow(List.of(page));
            assertEquals(ReloadTier.IN_PLACE, stored.tier(), stored::detail);

            Files.writeString(page, Files.readString(page).replace("'old'", "'new'"));
            final ReloadOutcome invoked = engine.reloadNow(List.of(page));
            assertEquals(ReloadTier.CONTEXT_REBUILD, invoked.tier(), invoked::detail);
            assertTrue(invoked.applied(), invoked::detail);
        }
    }

    @Test
    void deletingAnUntouchedJavaSourceWithMatchingProvenanceRebuildsWithItsClasses() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        final AtomicReference<Map<Path, RetiredClasses>> retired = new AtomicReference<>();
        rebuildHandler = retiring(retired);
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(1, rebuilds.size());
            assertTrue(rebuilds.getFirst().contains(first), rebuilds::toString);
            assertEquals(Set.of(first), retired.get().keySet());
            final RetiredClasses classes = retired.get().get(first);
            assertEquals(Set.of("example.First"), classes.names());
            assertEquals(Set.of(), classes.published(), "the engine output never held this class");
            assertTrue(classes.verified("example.First", Files.readAllBytes(gradle.java.resolve("example/First.class"))));
            assertFalse(classes.verified("example.First", Files.readAllBytes(gradle.java.resolve("example/Second.class"))));
        }
    }

    @Test
    void ambiguousOwnershipOfADeletedJavaSourceRequiresAJvmRestart() throws Exception {
        // A second source declares the same package under another directory, so one file name fits both.
        final Path other = Files.writeString(Files.createDirectories(sources.resolve("other")).resolve("First.java"),
            "package example; class Unrelated { }");
        final GradleLayout gradle = new GradleLayout();
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            assertTrue(Files.exists(other));
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
            assertEquals(List.of(), rebuilds);
        }
    }

    @Test
    void classThatNamesAnotherSourceThanItsRecordedOwnerRequiresAJvmRestart() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        rebuildHandler = retiring(new AtomicReference<>());
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            // After its first reload the engine owns example.First, and the Java output still holds a copy.
            Files.writeString(first, FIRST.replace("one", "two"));
            final ReloadOutcome edited = engine.reloadNow(List.of(first));
            assertTrue(edited.applied(), edited::detail);

            // Another build moves the class into Moved.java and compiles it.
            final Path rebuilt = Files.createDirectory(directory.resolve("rebuilt"));
            final Path moved = Files.writeString(rebuilt.resolve("Moved.java"), "package example; class First { }");
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-d", gradle.java.toString(), moved.toString()));
            final byte[] external = Files.readAllBytes(gradle.java.resolve("example/First.class"));
            final byte[] published = Files.readAllBytes(gradle.groovy.resolve("example/First.class"));
            rebuilds.clear();
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
            assertEquals(List.of(), rebuilds, "no handler may retire a class with a contradictory owner");
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                external, Files.readAllBytes(gradle.java.resolve("example/First.class")));
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                published, Files.readAllBytes(gradle.groovy.resolve("example/First.class")));
        }
    }

    @Test
    void siblingOnlyRetirementKeepsThePublishedClassOfAnotherSource() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        final AtomicReference<Map<Path, RetiredClasses>> retired = new AtomicReference<>();
        rebuildHandler = retiring(retired);
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            // Another build compiles the class from Moved into the output that the engine publishes to.
            final Path target = compileElsewhere("Moved.java", gradle.groovy);
            final byte[] owned = Files.readAllBytes(target);
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            org.junit.jupiter.api.Assertions.assertArrayEquals(
                owned, Files.readAllBytes(target), "the class still belongs to Moved");
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(1, rebuilds.size());
            final RetiredClasses classes = retired.get().get(first);
            assertEquals(Set.of(), classes.published(), "a sibling class is no evidence for the engine's own output");
            assertEquals(Set.of("example.First"), classes.siblings().keySet());
            try (java.util.stream.Stream<Path> files = Files.list(target.getParent())) {
                assertEquals(List.of(), files.filter(file -> !file.toString().endsWith(".class")).toList(),
                    "no backup may be left behind");
            }
        }
    }

    @Test
    void siblingOnlyRetirementKeepsThePublishedClassAfterAFailedRebuild() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        rebuildHandler = changed -> RebuildOutcome.failure(Duration.ZERO, "refused");
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            final Path target = compileElsewhere("Moved.java", gradle.groovy);
            final byte[] owned = Files.readAllBytes(target);
            Files.delete(first);
            assertFalse(engine.reloadNow(List.of(first)).applied());
            org.junit.jupiter.api.Assertions.assertArrayEquals(owned, Files.readAllBytes(target));
        }
    }

    @Test
    void publishedClassThatNamesTheDeletedSourceIsRetiredWithItsSiblingCopy() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        final AtomicReference<Map<Path, RetiredClasses>> retired = new AtomicReference<>();
        rebuildHandler = retiring(retired);
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            final Path target = compileElsewhere("First.java", gradle.groovy);
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(Set.of("example.First"), retired.get().get(first).published());
            assertFalse(Files.exists(target), "the class file itself proves who owns it");
        }
    }

    @Test
    void ownedClassThatAnotherBuildReplacedInTheEngineOutputRequiresAJvmRestart() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(first, FIRST.replace("one", "two"));
            assertTrue(engine.reloadNow(List.of(first)).applied());

            final Path target = compileElsewhere("Moved.java", output);
            final byte[] owned = Files.readAllBytes(target);
            rebuilds.clear();
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
            assertEquals(List.of(), rebuilds);
            org.junit.jupiter.api.Assertions.assertArrayEquals(owned, Files.readAllBytes(target));
        }
    }

    @Test
    void ownedClassThatAnotherBuildReplacedWithoutASourceFileNameRequiresAJvmRestart() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(first, FIRST.replace("one", "two"));
            assertTrue(engine.reloadNow(List.of(first)).applied());

            final Path target = compileElsewhere("Moved.java", output, "-g:none");
            final byte[] external = Files.readAllBytes(target);
            assertEquals(null, SiblingClassOutputs.sourceFile(external), "the class must not name its source file");
            rebuilds.clear();
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
            assertEquals(List.of(), rebuilds);
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                external, Files.readAllBytes(target), "the class of the other build must stay");
        }
    }

    @Test
    void unchangedClassWithoutASourceFileNameIsStillRetiredWithItsSource() throws Exception {
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
            null, null, null, "-g:none", "-d", output.toString(), first.toString(), second.toString()));
        final Path target = output.resolve("example/First.class");
        assertEquals(null, SiblingClassOutputs.sourceFile(Files.readAllBytes(target)));
        final Path snapshot = directory.resolve("snapshot");
        CompilationProvenance.capture(List.of(sources), output, snapshot);
        CompilationProvenance.publish(List.of(sources), output, snapshot);
        try (ReloadEngine engine = engine(false)) {
            Files.delete(first);
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertFalse(Files.exists(target));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "nothing", "rollback", "recovery outcome", "recovery exception", "recovery overflow",
        "rollback out of memory", "recovery out of memory"})
    void stackOverflowIsKeptUntilRollbackAndRecoverySucceed(final String failing) throws Exception {
        final StackOverflowError overflow = new StackOverflowError("simulated in the application");
        final OutOfMemoryError stronger = new OutOfMemoryError("simulated in " + failing);
        final AtomicInteger recoveries = new AtomicInteger();
        rebuildHandler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "endless recursion"), overflow);
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                recoveries.incrementAndGet();
                return switch (failing) {
                    case "recovery outcome" -> RebuildOutcome.failure(Duration.ZERO, "recovery failed");
                    case "recovery exception" -> throw new IllegalStateException("recovery failed");
                    case "recovery overflow" -> throw new StackOverflowError("recovery failed");
                    case "recovery out of memory" -> throw stronger;
                    default -> RebuildOutcome.success(Duration.ZERO, "recovered");
                };
            }
        };
        if (failing.startsWith("rollback")) {
            fileOperations = failingRestore(failing.equals("rollback")
                ? new java.io.IOException("rollback failed") : stronger);
        }
        final byte[] published = Files.readAllBytes(output.resolve("example/First.class"));
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(first, FIRST.replace("{ public", "{ int x = 3; public"));
            if (failing.equals("nothing")) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(first));

                assertFalse(outcome.applied());
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertTrue(outcome.detail().contains("endless recursion"), outcome::detail);
                assertTrue(outcome.detail().contains("previous context recovered"), outcome::detail);
                assertEquals(0, overflow.getSuppressed().length);
            } else {
                final boolean replaced = failing.endsWith("out of memory");
                final Error primary = assertThrows(Error.class, () -> engine.reloadNow(List.of(first)));
                assertSame(replaced ? stronger : overflow, primary);
                final Throwable suppressed = primary.getSuppressed()[0];
                if (replaced) {
                    assertSame(overflow, suppressed);
                } else {
                    final String detail = failing.equals("rollback")
                        ? suppressed.getCause().getMessage() : suppressed.getMessage();
                    assertEquals(failing.equals("rollback") ? "rollback failed" : "recovery failed", detail);
                }
                assertTrue(listener.events.contains("failed"), listener.events::toString);
                assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(first)), "the engine must stop");
            }
            assertEquals(failing.startsWith("rollback") ? 0 : 1, recoveries.get(),
                "no context may start from output that was not restored");
            if (!failing.startsWith("rollback")) {
                org.junit.jupiter.api.Assertions.assertArrayEquals(
                    published, Files.readAllBytes(output.resolve("example/First.class")));
            }
        }
    }

    @Test
    void oneCallRebuildAlsoKeepsTheStackOverflowOfAFailedRecovery() {
        final StackOverflowError overflow = new StackOverflowError("simulated in the application");
        final AtomicReference<RebuildOutcome> recovery = new AtomicReference<>(
            RebuildOutcome.success(Duration.ZERO, "recovered"));
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "endless recursion"), overflow);
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                return recovery.get();
            }
        };
        assertSame(recovery.get(), handler.rebuild(List.of(first)));
        recovery.set(RebuildOutcome.failure(Duration.ZERO, "recovery failed"));
        assertSame(overflow, assertThrows(StackOverflowError.class, () -> handler.rebuild(List.of(first))));
        assertEquals("recovery failed", overflow.getSuppressed()[0].getMessage());
    }

    /** Fails every attempt to move the backup of a class file back. */
    private static ReloadEngine.FileOperations failingRestore(final Throwable failure) {
        final ReloadEngine.FileOperations real = ReloadEngine.defaultFileOperations();
        return (ReloadEngine.FileOperations) java.lang.reflect.Proxy.newProxyInstance(
            ReloadHonestyTest.class.getClassLoader(), new Class<?>[] {ReloadEngine.FileOperations.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("move")
                    && ((Path) arguments[0]).getFileName().toString().startsWith(".triumph-reload-backup-")) {
                    throw failure;
                }
                try {
                    return method.invoke(real, arguments);
                } catch (final java.lang.reflect.InvocationTargetException wrapped) {
                    throw wrapped.getCause();
                }
            });
    }

    /** Compiles {@code example.First} from a source outside the application and returns its class file. */
    private Path compileElsewhere(final String sourceName, final Path target, final String... options) throws Exception {
        final Path source = Files.writeString(
            Files.createDirectories(directory.resolve("elsewhere")).resolve(sourceName), "package example; class First { }");
        final List<String> arguments = new ArrayList<>(List.of(options));
        arguments.addAll(List.of("-d", target.toString(), source.toString()));
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
            null, null, null, arguments.toArray(String[]::new)));
        return target.resolve("example/First.class");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "restored", "wrapped", "not restored", "restoration", "wrapped restoration", "not reported", "ordinary"})
    void fatalResourcePublicationFailurePropagates(final String mode) throws Exception {
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in " + mode);
        final java.io.IOException ordinary = new java.io.IOException("ordinary failure");
        final Path resource = Files.writeString(sources.resolve("application.yml"), "a: b").toAbsolutePath();
        final TransactionalResourcePublisher publisher = changed -> new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() throws java.io.IOException {
                switch (mode) {
                    case "restored" -> throw new TransactionalResourcePublisher.PublicationException(fatal, null);
                    case "wrapped" -> throw new TransactionalResourcePublisher.PublicationException(
                        new IllegalStateException(fatal), null);
                    case "not restored" -> throw new TransactionalResourcePublisher.PublicationException(fatal, ordinary);
                    case "restoration" -> throw new TransactionalResourcePublisher.PublicationException(ordinary, fatal);
                    case "wrapped restoration" -> throw new TransactionalResourcePublisher.PublicationException(
                        ordinary, new java.io.IOException(fatal));
                    case "not reported" -> throw fatal;
                    default -> throw new TransactionalResourcePublisher.PublicationException(ordinary, null);
                }
            }

            @Override
            public void commit() {
                throw new AssertionError("nothing was published");
            }

            @Override
            public void rollback() {
                throw new AssertionError("nothing was published");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(config(), listener,
            changed -> { throw new AssertionError("the application must not be replaced"); },
            changed -> EvictionOutcome.success(0, Duration.ZERO, "unused"),
            changed -> PostRedefinitionOutcome.success(Duration.ZERO, "unused"), publisher)) {
            if (mode.equals("ordinary")) {
                assertFalse(engine.reloadNow(List.of(resource)).applied());
                assertFalse(engine.reloadNow(List.of(resource)).applied(), "a restored output keeps the engine usable");
                return;
            }
            assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(List.of(resource))));
            assertTrue(listener.events.contains("failed"), listener.events::toString);
            if (mode.contains("rest") && !mode.equals("restored")) {
                assertEquals(List.of(ordinary), List.of(fatal.getSuppressed()), "the other failure must stay visible");
            }
            final Class<? extends Throwable> next = mode.equals("restored") || mode.equals("wrapped")
                ? OutOfMemoryError.class : IllegalStateException.class;
            assertThrows(next, () -> engine.reloadNow(List.of(resource)),
                "the engine must stop exactly when the output may be inconsistent");
        }
    }

    @Test
    void closingEndsARebuildThatWaitsForTheApplication() throws Exception {
        final var waiting = new java.util.concurrent.CountDownLatch(1);
        final var cancelled = new java.util.concurrent.CountDownLatch(1);
        rebuildHandler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                waiting.countDown();
                try {
                    return RebuildOutcome.failure(Duration.ZERO,
                        cancelled.await(60, java.util.concurrent.TimeUnit.SECONDS) ? "cancelled" : "never cancelled");
                } catch (final InterruptedException interrupted) {
                    throw new IllegalStateException(interrupted);
                }
            }

            @Override
            public void cancelRebuild() {
                cancelled.countDown();
            }
        };
        final ReloadEngine engine = engine(false);
        final var reload = new java.util.concurrent.FutureTask<>(() -> {
            Files.writeString(first, FIRST.replace("one", "two"));
            return engine.reloadNow(List.of(first));
        });
        Thread.ofPlatform().daemon(true).start(reload);
        assertTrue(waiting.await(60, java.util.concurrent.TimeUnit.SECONDS));

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(30), engine::close);
        final ReloadOutcome outcome = reload.get(30, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(outcome.applied());
        assertTrue(outcome.detail().contains("cancelled") && !outcome.detail().contains("never"), outcome::detail);
    }

    @Test
    void attributionRejectsOwnedClassesThatItCannotVerify() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        try (gradle) {
            final Map<Path, byte[]> contents = Map.of(first, FIRST.getBytes(StandardCharsets.UTF_8));
            final SiblingClassOutputs.Attribution verified = SiblingClassOutputs.attribute(
                gradle.groovy, first, contents, Map.of(first, Set.of("example.First")));
            assertEquals(null, verified.ambiguity());
            assertEquals(Set.of("example.First"), verified.classes().keySet());

            final SiblingClassOutputs.Attribution contradictory = SiblingClassOutputs.attribute(
                gradle.groovy, first, contents, Map.of(first, Set.of("example.First", "example.Second")));
            assertTrue(contradictory.ambiguity().contains("names Second.java but belonged to"), contradictory::ambiguity);
            assertEquals(Map.of(), contradictory.classes());

            // Without the last content no package is known, so nothing in the sibling output is verified.
            assertTrue(SiblingClassOutputs.attribute(gradle.groovy, first, Map.of(),
                Map.of(first, Set.of("example.First"))).ambiguity().contains("could not be verified"));
            // A class that only the engine's own output holds needs no sibling evidence.
            assertEquals(null, SiblingClassOutputs.attribute(gradle.groovy, first, contents,
                Map.of(first, Set.of("example.First", "example.Generated"))).ambiguity());
        }
    }

    @Test
    void linkedOutputRootIsNotContained() throws Exception {
        final Path real = output.toRealPath();
        final Path relocated = directory.toRealPath().resolve("relocated");
        link(relocated, real);
        // On Windows this link is a junction, which Files.isSymbolicLink does not report.
        final java.io.IOException failure = assertThrows(java.io.IOException.class, () ->
            SiblingClassOutputs.requireContained(relocated, relocated.resolve("example/First.class")));
        assertTrue(failure.getMessage().contains("output directory is a link"), failure::getMessage);
        SiblingClassOutputs.requireContained(real, real.resolve("example/First.class"));

        // A link above the output only relocates the project.
        final Path project = directory.toRealPath().resolve("project");
        link(project, real.getParent());
        final Path below = project.resolve(real.getFileName());
        SiblingClassOutputs.requireContained(below, below.resolve("example/First.class"));
    }

    /** Creates a junction on Windows, which needs no privilege, and a symbolic link elsewhere. */
    private static void link(final Path link, final Path target) throws Exception {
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
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void deletionBatchedWithACompileErrorCompletesOnTheNextSave() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.delete(first);
            Files.writeString(second, SECOND.replace("return limit;", "return limit"));
            final ReloadOutcome failed = engine.reloadNow(List.of(first, second));
            assertFalse(failed.applied());
            assertTrue(Files.exists(output.resolve("example/First.class")), "a failed batch must not remove classes");

            Files.writeString(second, SECOND.replace("return limit", "return -limit"));
            final ReloadOutcome fixed = engine.reloadNow(List.of(second));
            assertTrue(fixed.applied(), fixed::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, fixed.tier(), fixed::detail);
            assertFalse(fixed.detail().contains("pending-failed"), fixed::detail);
            assertFalse(Files.exists(output.resolve("example/First.class")));
            assertEquals(1, rebuilds.size());
            assertEquals(Set.of(first, second), Set.copyOf(rebuilds.getFirst()), "the handler must learn of the deletion");

            // The deletion is complete, so it must not affect later edits.
            Files.writeString(second, SECOND.replace("return limit", "return 2 * limit"));
            final ReloadOutcome later = engine.reloadNow(List.of(second));
            assertEquals(ReloadTier.IN_PLACE, later.tier(), later::detail);
            assertFalse(later.detail().contains("pending-failed"), later::detail);
        }
    }

    @Test
    void deletionBatchedWithACompileErrorRetiresSiblingClassesOnTheNextSave() throws Exception {
        final GradleLayout gradle = new GradleLayout();
        final AtomicReference<Map<Path, RetiredClasses>> retired = new AtomicReference<>();
        rebuildHandler = retiring(retired);
        try (gradle; ReloadEngine engine = engine(false, gradle.config())) {
            Files.delete(first);
            Files.writeString(second, SECOND.replace("return limit;", "return limit"));
            assertFalse(engine.reloadNow(List.of(first, second)).applied());
            assertEquals(null, retired.get());

            Files.writeString(second, SECOND.replace("return limit", "return -limit"));
            final ReloadOutcome fixed = engine.reloadNow(List.of(second));
            assertTrue(fixed.applied(), fixed::detail);
            assertEquals(Set.of("example.First"), retired.get().get(first).siblings().keySet());
        }
    }

    @Test
    void sourceRestoredAfterAFailedDeletionIsNotRetired() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.delete(first);
            Files.writeString(second, SECOND.replace("return limit;", "return limit"));
            assertFalse(engine.reloadNow(List.of(first, second)).applied());

            Files.writeString(first, FIRST);
            Files.writeString(second, SECOND.replace("return limit", "return -limit"));
            final ReloadOutcome fixed = engine.reloadNow(List.of(second));
            assertTrue(fixed.applied(), fixed::detail);
            assertEquals(ReloadTier.IN_PLACE, fixed.tier(), fixed::detail);
            assertTrue(Files.exists(output.resolve("example/First.class")));
        }
    }

    @Test
    void sourceDeletedAfterItsFailedEditIsRetired() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(first, FIRST.replace("return \"one\";", "return"));
            assertFalse(engine.reloadNow(List.of(first)).applied());

            Files.delete(first);
            Files.writeString(second, SECOND.replace("return limit", "return -limit"));
            final ReloadOutcome next = engine.reloadNow(List.of(second));
            assertTrue(next.applied(), next::detail);
            assertFalse(next.detail().contains("pending-failed"), next::detail);
            assertFalse(Files.exists(output.resolve("example/First.class")));
        }
    }

    @Test
    void fatalErrorDuringPublicationRollbackStaysPrimaryAfterTheOtherFilesAreRestored() throws Exception {
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in rollback");
        final byte[] before = Files.readAllBytes(output.resolve("example/First.class"));
        final byte[] secondBefore = Files.readAllBytes(output.resolve("example/Second.class"));
        final AtomicInteger installs = new AtomicInteger();
        final AtomicInteger restores = new AtomicInteger();
        final ReloadEngine.FileOperations real = ReloadEngine.defaultFileOperations();
        fileOperations = (ReloadEngine.FileOperations) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {ReloadEngine.FileOperations.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("move")) {
                    final String name = ((Path) arguments[0]).getFileName().toString();
                    if (name.startsWith(".triumph-reload-prepared-") && installs.incrementAndGet() == 2) {
                        throw new java.io.IOException("simulated publication failure");
                    }
                    if (name.startsWith(".triumph-reload-backup-") && restores.incrementAndGet() == 1) {
                        throw fatal;
                    }
                }
                try {
                    return method.invoke(real, arguments);
                } catch (final java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(first, FIRST.replace("one", "two"));
            Files.writeString(second, SECOND.replace("return limit", "return -limit"));
            assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(List.of(first, second))));

            assertEquals("simulated publication failure", fatal.getSuppressed()[0].getMessage());
            assertEquals(2, restores.get(), "the other file must still be restored");
            final boolean firstRestored = java.util.Arrays.equals(
                before, readIfPresent(output.resolve("example/First.class")));
            final boolean secondRestored = java.util.Arrays.equals(
                secondBefore, readIfPresent(output.resolve("example/Second.class")));
            assertTrue(firstRestored != secondRestored, "exactly the file whose restore failed is missing");
            assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(first)), "the engine must stop");
        }
    }

    private static byte[] readIfPresent(final Path file) throws java.io.IOException {
        return Files.exists(file) ? Files.readAllBytes(file) : null;
    }

    private TransactionalContextRebuildHandler retiring(final AtomicReference<Map<Path, RetiredClasses>> retired) {
        return new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                throw new AssertionError("the engine must pass verified ownership");
            }

            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources,
                final Map<Path, RetiredClasses> retiredClasses) {
                rebuilds.add(changedSources);
                retired.set(retiredClasses);
                return ContextReplacementOutcome.completed(RebuildOutcome.success(Duration.ZERO, "rebuilt"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                return RebuildOutcome.failure(Duration.ZERO, "unused");
            }
        };
    }

    /** A Grails project after a normal Gradle start: Java classes in a sibling output, provenance published. */
    private final class GradleLayout implements java.io.Closeable {
        private final Path groovy = Files.createDirectories(directory.resolve("build/classes/groovy/main"));
        private final Path java = directory.resolve("build/classes/java/main");
        private final SiblingOutputLoader siblingLoader;

        private GradleLayout() throws Exception {
            Files.createDirectories(java.getParent());
            Files.move(output, java);
            final Path snapshot = directory.resolve("snapshot");
            CompilationProvenance.capture(List.of(sources), groovy, snapshot);
            CompilationProvenance.publish(List.of(sources), groovy, snapshot);
            assertTrue(CompilationProvenance.matches(List.of(sources), groovy));
            siblingLoader = new SiblingOutputLoader(
                new java.net.URL[] {java.toUri().toURL(), groovy.toUri().toURL()}, getClass().getClassLoader());
        }

        private EngineConfig config() {
            return new EngineConfig(
                List.of(sources), groovy, Duration.ofMillis(10), Duration.ofMillis(10), siblingLoader);
        }

        @Override
        public void close() throws java.io.IOException {
            siblingLoader.close();
        }
    }

    @Test
    void terminalReplacementStopsTheEngine() throws Exception {
        rebuildHandler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.terminal(RebuildOutcome.failure(Duration.ZERO, "output conflict"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                throw new AssertionError("a terminal replacement must not be recovered");
            }
        };
        final byte[] published = Files.readAllBytes(output.resolve("example/Second.class"));
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(second, SECOND.replace("limit = 1", "limit = 2"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(second));

            assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
            assertTrue(outcome.detail().contains("output conflict"), outcome::detail);
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                published, Files.readAllBytes(output.resolve("example/Second.class")));
            assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(second)));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "framework scope", "redefinition", "refresh", "rollback redefinition", "reconciliation", "rebuild",
        "transactional rebuild", "recovery", "policy", "eviction", "listener"})
    void fatalErrorPropagatesFromEveryPhaseAfterCleanup(final String phase) throws Exception {
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in " + phase);
        final byte[] published = Files.readAllBytes(output.resolve("example/First.class"));
        final boolean rebuilds = phase.contains("rebuild") || phase.equals("recovery");
        switch (phase) {
            case "redefinition" -> redefiner = failingOn(1, fatal);
            case "rollback redefinition" -> {
                redefiner = failingOn(2, fatal);
                postRedefinition = refresh(() -> PostRedefinitionOutcome.failure(Duration.ZERO, "refused"), null);
            }
            case "refresh" -> postRedefinition = refresh(() -> { throw fatal; }, null);
            case "framework scope" -> postRedefinition = refresh(() -> PostRedefinitionOutcome.success(Duration.ZERO, "ok"), fatal);
            case "reconciliation" -> postRedefinition = new PostRedefinitionHandler() {
                @Override
                public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
                    return PostRedefinitionOutcome.failure(Duration.ZERO, "refused");
                }

                @Override
                public PostRedefinitionOutcome afterRollback(final List<Path> changedSources) {
                    throw fatal;
                }
            };
            case "rebuild" -> rebuildHandler = changed -> { throw fatal; };
            case "transactional rebuild", "recovery" -> rebuildHandler = new TransactionalContextRebuildHandler() {
                @Override
                public ContextReplacementOutcome replace(final List<Path> changedSources) {
                    if (phase.equals("recovery")) {
                        return ContextReplacementOutcome.recoveryRequired(RebuildOutcome.failure(Duration.ZERO, "failed"));
                    }
                    throw fatal;
                }

                @Override
                public RebuildOutcome recover(final List<Path> changedSources) {
                    throw fatal;
                }
            };
            case "policy" -> policy = request -> { throw fatal; };
            case "eviction" -> evictions = changed -> { throw fatal; };
            default -> {
                redefiner = replacements -> { throw new IllegalStateException("ordinary failure"); };
                listener.thrown = fatal;
            }
        }
        try (ReloadEngine engine = engine(phase.equals("policy"))) {
            Path edited = first;
            if (phase.equals("eviction")) {
                edited = Files.writeString(sources.resolve("messages.properties"), "a=b").toAbsolutePath();
            } else if (rebuilds) {
                Files.writeString(first, FIRST.replace("{ public", "{ int x = 3; public"));
            } else if (phase.equals("policy")) {
                Files.writeString(first, FIRST.replace("{ public", "{ public int added() { return 1; } public"));
            } else {
                Files.writeString(first, FIRST.replace("one", "two"));
            }
            final Path target = edited;

            assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(List.of(target))));

            org.junit.jupiter.api.Assertions.assertArrayEquals(published,
                Files.readAllBytes(output.resolve("example/First.class")), "class output must be rolled back");
            assertTrue(listener.events.contains("failed"), listener.events::toString);
            assertFalse(listener.events.contains("completed:true"), listener.events::toString);
        }
    }

    private Function<Map<Class<?>, byte[]>, RedefinitionResult> failingOn(final int call, final Error fatal) {
        return replacements -> {
            if (redefinitions.get() == call) {
                throw fatal;
            }
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        };
    }

    private static PostRedefinitionHandler refresh(
        final java.util.function.Supplier<PostRedefinitionOutcome> result, final Error scopeFailure) {
        return new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
                return result.get();
            }

            @Override
            public RedefinitionScope beforeRedefinition(final List<Path> changedSources) {
                if (scopeFailure != null) {
                    throw scopeFailure;
                }
                return () -> { };
            }

            @Override
            public PostRedefinitionOutcome afterRollback(final List<Path> changedSources) {
                return PostRedefinitionOutcome.success(Duration.ZERO, "reconciled");
            }
        };
    }

    @Test
    void failingClassLoaderSupplierReportsAndRemembersTheEdit() throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final EngineConfig fixed = config();
        final EngineConfig dynamic = EngineConfig.of(List.of(sources), output, Duration.ofMillis(10), Duration.ofMillis(10), () -> {
            if (failure.get() instanceof Error error) {
                throw error;
            }
            if (failure.get() instanceof RuntimeException exception) {
                throw exception;
            }
            return fixed.resolveTargetClassLoader();
        });
        try (ReloadEngine engine = engine(false, dynamic)) {
            Files.writeString(first, FIRST.replace("one", "two"));
            for (final Throwable thrown : List.of(new IllegalStateException("no loader"), new AssertionError("no loader"))) {
                failure.set(thrown);
                final ReloadOutcome outcome = engine.reloadNow(List.of(first));
                assertFalse(outcome.applied());
                assertTrue(outcome.detail().contains("no loader"), outcome::detail);
                assertSame(thrown, listener.failure.get());
            }
            final OutOfMemoryError fatal = new OutOfMemoryError("no loader");
            failure.set(fatal);
            assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(List.of(first))));

            failure.set(null);
            assertRememberedByNextReload(engine);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void failingFailureListenerDoesNotLoseTheEditOrTheOriginalError(final boolean fatal) throws Exception {
        try (ReloadEngine engine = engine(false)) {
            final Error original = fatal ? new OutOfMemoryError("original") : new NoClassDefFoundError("original");
            handlerError.set(original);
            listener.thrown = fatal ? new StackOverflowError("listener") : new AssertionError("listener");
            Files.writeString(first, FIRST.replace("one", "two"));
            if (fatal) {
                final Error thrown = assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(List.of(first)));
                assertSame(original, thrown);
                assertSame(listener.thrown, thrown.getSuppressed()[0]);
            } else {
                final ReloadOutcome outcome = engine.reloadNow(List.of(first));
                assertFalse(outcome.applied());
                assertTrue(outcome.detail().contains("original"), outcome::detail);
            }
            listener.thrown = null;
            assertRememberedByNextReload(engine);
        }
    }

    @Test
    void linkageErrorReportsFailureAndRemembersTheEdit() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            final NoClassDefFoundError error = new NoClassDefFoundError("example/Missing");
            handlerError.set(error);
            Files.writeString(first, FIRST.replace("one", "two"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(first));

            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("example/Missing"), outcome::detail);
            assertSame(error, listener.failure.get());

            assertRememberedByNextReload(engine);
        }
    }

    @Test
    void fatalErrorReportsFailureRemembersTheEditAndPropagates() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            final OutOfMemoryError error = new OutOfMemoryError("simulated");
            handlerError.set(error);
            Files.writeString(first, FIRST.replace("one", "two"));

            assertSame(error, assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(List.of(first))));
            assertSame(error, listener.failure.get());

            assertRememberedByNextReload(engine);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "body,true,IN_PLACE", "body,false,CONTEXT_REBUILD", "signature,true,CONTEXT_REBUILD",
        "signature,false,CONTEXT_REBUILD", "initializer,true,CONTEXT_REBUILD",
        "delete,true,CONTEXT_REBUILD", "delete,false,CONTEXT_REBUILD"})
    void firstEditOfAJavaClassInASiblingOutput(final String edit, final boolean loaded, final ReloadTier expected)
        throws Exception {
        // Grails: compileJava writes classes/java/main, while the engine reads and publishes classes/groovy/main.
        final Path sibling = directory.resolve("classes-java");
        Files.move(output, sibling);
        Files.createDirectories(output);
        try (SiblingOutputLoader siblingLoader = new SiblingOutputLoader(
            new java.net.URL[] {sibling.toUri().toURL(), output.toUri().toURL()}, getClass().getClassLoader())) {
            if (loaded) {
                Class.forName("example.First", true, siblingLoader);
            }
            try (ReloadEngine engine = engine(false, new EngineConfig(List.of(sources), output,
                Duration.ofMillis(10), Duration.ofMillis(10), siblingLoader))) {
                switch (edit) {
                    case "body" -> Files.writeString(first, FIRST.replace("one", "two"));
                    case "signature" -> Files.writeString(first, FIRST.replace("String text()", "Object text()"));
                    case "initializer" -> Files.writeString(first, FIRST.replace("{ public", "{ int x = 3; public"));
                    default -> Files.delete(first);
                }
                final ReloadOutcome outcome = engine.reloadNow(List.of(first));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(expected, outcome.tier(), outcome::detail);
                assertEquals(expected == ReloadTier.CONTEXT_REBUILD ? 1 : 0, rebuilds.size());
                assertEquals(!"delete".equals(edit), Files.exists(output.resolve("example/First.class")));
            }
        }
    }

    private static final class SiblingOutputLoader extends java.net.URLClassLoader {
        private SiblingOutputLoader(final java.net.URL[] urls, final ClassLoader parent) {
            super(urls, parent);
        }

        private Optional<Class<?>> loaded(final String name) {
            return Optional.ofNullable(findLoadedClass(name));
        }
    }

    private void assertRememberedByNextReload(final ReloadEngine engine) throws Exception {
        handlerError.set(null);
        Files.writeString(second, SECOND.replace("return limit", "return -limit"));
        final ReloadOutcome next = engine.reloadNow(List.of(second));
        assertTrue(next.applied(), next::detail);
        assertTrue(new String(Files.readAllBytes(output.resolve("example/First.class")), StandardCharsets.ISO_8859_1)
            .contains("two"), "the failed edit must be retried with the next save");
    }

    @Test
    void overflowWithoutChangesDoesNotAnnounceAReload() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            final WatchBatch overflow = new WatchBatch(
                List.of(new WatchedFile(sources, WatchEventKind.MODIFIED, Instant.now())), Instant.now());
            engine.handleWatchBatch(overflow);
            assertEquals(List.of(), listener.events);

            Files.writeString(first, FIRST.replace("one", "two"));
            engine.handleWatchBatch(overflow);
            assertTrue(listener.events.contains("completed:true"), listener.events::toString);
        }
    }

    @Test
    void deletingAnUnrelatedDirectoryDoesNotRebuildForUnchangedConfiguration() throws Exception {
        final Path empty = Files.createDirectories(sources.resolve("example/notes"));
        final Path page = resource("templates/page.html", "one");
        resource("application.properties", "greeting=one");
        try (ReloadEngine engine = engine(false)) {
            Files.delete(empty);
            engine.handleWatchBatch(batch(WatchEventKind.DELETED, empty));
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));

            assertEquals(List.of(), listener.events, "nothing changed, so the browser must not refresh");
            assertEquals(List.of(), rebuilds);
            assertTrue(Files.exists(page));
        }
    }

    @Test
    void reconciliationReloadsOnlyResourcesWhoseContentChanged() throws Exception {
        final Path page = resource("templates/page.html", "one");
        final Path removed = resource("templates/old.html", "old");
        final Path configuration = resource("application.properties", "greeting=one");
        resourcePublisher = NoPublication::new;
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(page, "two");
            Files.delete(removed);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(Set.of(page, removed)), evicted.stream().map(Set::copyOf).toList());
            assertEquals(List.of(), rebuilds);

            // The applied content is the new baseline.
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(1, evicted.size());

            Files.writeString(configuration, "greeting=two");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(List.of(configuration)), rebuilds);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(1, rebuilds.size());

            // An ordinary save moves the baseline too.
            Files.writeString(configuration, "greeting=three");
            assertTrue(engine.reloadNow(List.of(configuration)).applied());
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(2, rebuilds.size());
        }
    }

    @Test
    void failedResourceReloadIsRetriedByTheNextReconciliation() throws Exception {
        final Path configuration = resource("application.properties", "greeting=one");
        resourcePublisher = NoPublication::new;
        final AtomicInteger attempts = new AtomicInteger();
        rebuildHandler = changed -> attempts.incrementAndGet() == 1
            ? RebuildOutcome.failure(Duration.ZERO, "first attempt fails")
            : RebuildOutcome.success(Duration.ZERO, "rebuilt");
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(configuration, "greeting=two");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void deletedDirectoryReconcilesOnlyTheFilesThatWereInside() throws Exception {
        final Path inside = resource("templates/nested/page.html", "one");
        final Path outside = resource("static/site.css", "one");
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        try (ReloadEngine engine = engine(false)) {
            Files.delete(inside);
            Files.delete(inside.getParent());
            Files.writeString(outside, "two");
            engine.handleWatchBatch(batch(WatchEventKind.DELETED, inside.getParent()));
            assertEquals(List.of(List.of(inside)), evicted, "the other file has an event of its own");

            engine.handleWatchBatch(batch(WatchEventKind.DELETED, inside.getParent()));
            assertEquals(1, evicted.size());

            // A normal save in the same batch as a deleted directory is not lost.
            final Path again = Files.createDirectories(sources.resolve("gone"));
            Files.delete(again);
            engine.handleWatchBatch(new WatchBatch(List.of(
                new WatchedFile(again, WatchEventKind.DELETED, Instant.now()),
                new WatchedFile(outside, WatchEventKind.MODIFIED, Instant.now())), Instant.now()));
            assertEquals(List.of(List.of(inside), List.of(outside)), evicted);
        }
    }

    @Test
    void deletedDirectoryRetiresTheClassesOfItsSources() throws Exception {
        try (ReloadEngine engine = engine(false)) {
            Files.delete(first);
            Files.delete(second);
            Files.delete(first.getParent());
            engine.handleWatchBatch(batch(WatchEventKind.DELETED, first.getParent()));

            assertEquals(List.of(Set.of(first, second)), rebuilds.stream().map(Set::copyOf).toList());
            assertFalse(Files.exists(output.resolve("example/First.class")));
        }
    }

    @Test
    void aLostRootFailsWithoutRetiringItsFilesWhileAnotherRootStillReloads() throws Exception {
        final Path resources = Files.createDirectories(directory.resolve("resources"));
        final Path page = resources.resolve("page.html");
        final Path style = resource("static/site.css", "one");
        Files.writeString(page, "one");
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        final EngineConfig one = config();
        final EngineConfig both = new EngineConfig(List.of(sources, resources), output, one.pollInterval(),
            one.quietPeriod(), loader);
        try (ReloadEngine engine = engine(false, both)) {
            Files.delete(page);
            Files.delete(resources);
            Files.writeString(style, "two");
            engine.handleWatchBatch(new WatchBatch(List.of(
                new WatchedFile(resources, WatchEventKind.DELETED, Instant.now()),
                new WatchedFile(page, WatchEventKind.DELETED, Instant.now()),
                new WatchedFile(style, WatchEventKind.MODIFIED, Instant.now())), Instant.now()));
            assertEquals(List.of(List.of(style)), evicted);
            assertTrue(listener.events.stream().anyMatch(event -> event.startsWith("failed")),
                listener.events::toString);

            Files.createDirectories(resources);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, resources));
            assertEquals(List.of(List.of(style), List.of(page)), evicted, "the file did not come back");
        }
    }

    /** Every root is reported after an overflow, while one of them is gone. */
    private static WatchBatch overflow(final Path... roots) {
        return new WatchBatch(java.util.Arrays.stream(roots)
            .map(root -> new WatchedFile(root, WatchEventKind.MODIFIED, Instant.now())).toList(), Instant.now());
    }

    @Test
    void anOverflowWithAMissingRootStillAppliesTheResourcesOfTheOtherRoot() throws Exception {
        final Path resources = Files.createDirectories(directory.resolve("resources"));
        final Path page = Files.writeString(resources.resolve("page.html"), "one");
        final Path style = resource("static/site.css", "one");
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        final EngineConfig one = config();
        final EngineConfig both = new EngineConfig(List.of(sources, resources), output, one.pollInterval(),
            one.quietPeriod(), loader);
        try (ReloadEngine engine = engine(false, both)) {
            Files.delete(page);
            Files.delete(resources);
            Files.writeString(style, "two");
            engine.handleWatchBatch(overflow(sources, resources));
            assertEquals(List.of(List.of(style)), evicted, "nothing below the missing root counts as deleted");
            assertEquals(1, listener.events.stream().filter(event -> event.startsWith("failed")).count(),
                listener.events::toString);

            // An ordinary save works as usual, and does not report the missing root again.
            Files.writeString(style, "three");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, style));
            assertEquals(List.of(List.of(style), List.of(style)), evicted);
            assertEquals(1, listener.events.stream().filter(event -> event.startsWith("failed")).count(),
                listener.events::toString);

            Files.createDirectories(resources);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, resources));
            assertEquals(List.of(List.of(style), List.of(style), List.of(page)), evicted);
        }
    }

    @Test
    void aStructuralEditThatWaitsForAMissingRootIsAppliedWhenTheRootReturns() throws Exception {
        final Path other = Files.createDirectories(directory.resolve("other"));
        final Path third = Files.writeString(other.resolve("Third.java"), "public class Third { }");
        compile(third);
        final Path style = resource("static/site.css", "one");
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        final EngineConfig one = config();
        final EngineConfig both = new EngineConfig(List.of(sources, other), output, one.pollInterval(),
            one.quietPeriod(), loader);
        try (ReloadEngine engine = engine(false, both)) {
            final byte[] before = Files.readAllBytes(output.resolve("example/First.class"));
            final Path aside = directory.resolve("aside");
            Files.move(other, aside);
            Files.writeString(first, FIRST.replace("public String text()", "public int added; public String text()"));
            Files.writeString(style, "two");
            engine.handleWatchBatch(overflow(sources, other));
            assertEquals(List.of(List.of(style)), evicted, "a resource does not wait for the sources");
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                before, Files.readAllBytes(output.resolve("example/First.class")));
            assertEquals(List.of(), rebuilds);

            Files.move(aside, other);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, other));
            assertEquals(1, rebuilds.size(), listener.events::toString);
            assertTrue(rebuilds.getFirst().contains(first), rebuilds::toString);
            assertFalse(java.util.Arrays.equals(before, Files.readAllBytes(output.resolve("example/First.class"))));
        }
    }

    @Test
    void aScopedReconciliationNeverReadsAnUnrelatedDirectory() throws Exception {
        final Path inside = resource("templates/nested/page.html", "one");
        final Path unrelated = resource("static/site.css", "one").getParent();
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        try (ReloadEngine engine = engine(false)) {
            final Path added = resource("templates/nested/added.html", "one");
            Files.writeString(inside, "two");
            final AutoCloseable restore = denyListing(unrelated);
            try {
                engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, inside.getParent()));
            } finally {
                restore.close();
            }
            assertEquals(List.of(Set.of(inside, added)), evicted.stream().map(Set::copyOf).toList(),
                listener.events::toString);

            // The owning root still decides what is excluded, although the walk starts below it.
            final Path excluded = resource(".gradle/nested/ignored.html", "one");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, excluded.getParent()));
            assertEquals(1, evicted.size(), evicted::toString);
        }
    }

    /** Makes a directory unreadable until the result is closed. */
    private static AutoCloseable denyListing(final Path target) throws Exception {
        final var acl = Files.getFileAttributeView(target, java.nio.file.attribute.AclFileAttributeView.class);
        final AutoCloseable restore;
        if (acl == null) {
            final var before = Files.getPosixFilePermissions(target);
            Files.setPosixFilePermissions(target, Set.of());
            restore = () -> Files.setPosixFilePermissions(target, before);
        } else {
            final var before = acl.getAcl();
            final var user = target.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
            final List<java.nio.file.attribute.AclEntry> entries = new ArrayList<>(before);
            entries.addFirst(java.nio.file.attribute.AclEntry.newBuilder()
                .setType(java.nio.file.attribute.AclEntryType.DENY).setPrincipal(user)
                .setPermissions(java.nio.file.attribute.AclEntryPermission.LIST_DIRECTORY).build());
            acl.setAcl(entries);
            restore = () -> acl.setAcl(before);
        }
        boolean readable = true;
        try (var listing = Files.newDirectoryStream(target)) {
            listing.iterator().hasNext();
        } catch (final java.nio.file.AccessDeniedException expected) {
            readable = false;
        }
        if (readable) {
            restore.close();
            org.junit.jupiter.api.Assumptions.abort("This user can read every directory");
        }
        return restore;
    }

    @Test
    void aResourceBehindALinkIsNeverHashedOrReconciled() throws Exception {
        final Path outside = Files.createDirectories(directory.resolve("outside"));
        final Path secret = Files.writeString(outside.resolve("secret.html"), "one");
        final Path page = resource("templates/page.html", "one");
        final Path replaced = resource("pages/secret.html", "one");
        final Path linked = sources.resolve("linked");
        link(linked, outside);
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(secret, "two");
            Files.writeString(page, "two");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(List.of(page)), evicted, "the link leaves the source root");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, linked));
            assertEquals(1, evicted.size(), evicted::toString);

            // A directory that turned into a link no longer has the content that was published. Its files are
            // handed to the publisher, which refuses them, instead of being compared through the link.
            Files.writeString(secret, "one");
            Files.delete(replaced);
            Files.delete(replaced.getParent());
            link(replaced.getParent(), outside);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(List.of(page), List.of(replaced)), evicted);
        } finally {
            Files.deleteIfExists(linked);
            Files.deleteIfExists(replaced.getParent());
        }
    }

    @Test
    void aLinkedResourceFileIsNeverHashedOrReconciled() throws Exception {
        final Path secret = Files.writeString(directory.resolve("secret.html"), "one");
        final Path linked = sources.resolve("linked.html");
        try {
            Files.createSymbolicLink(linked, secret);
        } catch (final java.io.IOException | UnsupportedOperationException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("Symbolic links unavailable: " + unavailable.getMessage());
        }
        final List<List<Path>> evicted = new ArrayList<>();
        evictions = recordingInto(evicted);
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(secret, "two");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(), evicted);
        }
    }

    @Test
    void aResourceSavedDuringItsPublicationIsReloadedByTheNextReconciliation() throws Exception {
        final Path page = resource("templates/page.html", "one");
        final List<String> published = new ArrayList<>();
        evictions = reporting(changed -> {
            try {
                if (published.isEmpty()) {
                    // The editor saves again after the engine looked at the file and before it is published.
                    Files.writeString(page, "three");
                }
                published.add(Files.readString(page));
            } catch (final java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
            return contentOf(changed);
        });
        try (ReloadEngine engine = engine(false)) {
            Files.writeString(page, "two");
            assertTrue(engine.reloadNow(List.of(page)).applied());
            assertEquals(List.of("three"), published);

            // Taking the second save back restores the content the engine saw first, but not what was published.
            Files.writeString(page, "two");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of("three", "two"), published);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(2, published.size(), "the published content is known again");
        }
    }

    /** A resource that is created, published, and deleted again before the engine looks at it once more. */
    @ParameterizedTest
    @CsvSource({"templates/page.html, true", "templates/page.html, false",
        "application.properties, true", "application.properties, false"})
    void aResourceThatOnlyExistedDuringItsPublicationDoesNotStrandItsRuntimeCopy(
        final String name, final boolean reported
    ) throws Exception {
        final Path source = sources.resolve(name).toAbsolutePath().normalize();
        final Path runtime = directory.resolve("runtime").resolve(name);
        Files.createDirectories(source.getParent());
        Files.createDirectories(runtime.getParent());
        final AtomicInteger publications = new AtomicInteger();
        final java.util.concurrent.Callable<PublishedContent> publication = () -> {
            final boolean first = publications.incrementAndGet() == 1;
            if (first) {
                Files.writeString(source, "greeting=short-lived");
            }
            final PublishedContent.Builder content = PublishedContent.builder();
            if (Files.exists(source)) {
                final byte[] bytes = Files.readAllBytes(source);
                Files.write(runtime, bytes);
                content.written(source, bytes);
            } else {
                Files.deleteIfExists(runtime);
                content.deleted(source);
            }
            if (first) {
                Files.delete(source);
            }
            return reported ? content.build() : PublishedContent.unknown();
        };
        final Function<List<Path>, PublishedContent> publishing = changed -> {
            try {
                return publication.call();
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
        };
        evictions = reported ? reporting(publishing) : changed -> {
            publishing.apply(changed);
            return EvictionOutcome.success(1, Duration.ZERO, "evicted");
        };
        resourcePublisher = changed -> new TransactionalResourcePublisher.Publication() {
            private PublishedContent content;

            @Override
            public void publish() throws java.io.IOException {
                try {
                    content = publication.call();
                } catch (final Exception failure) {
                    throw new java.io.IOException(failure);
                }
            }

            @Override
            public void commit() {
            }

            @Override
            public void rollback() {
                throw new AssertionError("nothing fails");
            }

            @Override
            public PublishedContent published() {
                return content;
            }
        };
        try (ReloadEngine engine = engine(false)) {
            assertFalse(Files.exists(source));
            assertTrue(engine.reloadNow(List.of(source)).applied());
            assertFalse(Files.exists(source), "the engine sees the same before and after the publication");
            assertTrue(Files.exists(runtime));

            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(2, publications.get(), listener.events::toString);
            assertFalse(Files.exists(runtime), "the stale runtime resource must not survive");

            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(reported ? 2 : 3, publications.get(), "only a reported publication is trusted");
        }
    }

    /** The outside sources are no Java, so any compilation that reads them fails. */
    @Test
    void sourcesBehindALinkedDirectoryAreNeverDiscoveredOrCompiled() throws Exception {
        final Path outside = Files.createDirectories(directory.resolve("outside"));
        final Path hidden = Files.writeString(outside.resolve("Hidden.java"), "this is not Java");
        Files.writeString(outside.resolve("Hidden.groovy"), "class {");
        final Path linked = sources.resolve("linked");
        link(linked, outside);
        try (var warnings = new WarningCapture(ReloadEngine.class); ReloadEngine engine = engine(false)) {
            assertEquals(List.of(), warnings.messages(), "the startup baseline must not contain them");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            Files.writeString(hidden, "this is still not Java");
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, linked));
            assertEquals(List.of(), listener.events);

            final ReloadOutcome refused = engine.reloadNow(List.of(linked.resolve("Hidden.java")));
            assertFalse(refused.applied());
            assertTrue(refused.detail().contains("behind a symbolic link or a directory junction"), refused::detail);

            // A structural edit discovers every source, and a link in the same batch does not stop it.
            Files.writeString(first, FIRST.replace("public String text()", "public int added; public String text()"));
            final ReloadOutcome applied = engine.reloadNow(List.of(first, linked.resolve("Hidden.java")));
            assertTrue(applied.applied(), applied::detail);
            assertEquals(1, rebuilds.size());
            assertFalse(rebuilds.getFirst().stream().anyMatch(path -> path.startsWith(linked)), rebuilds::toString);
        } finally {
            Files.deleteIfExists(linked);
        }
    }

    @Test
    void aLinkedSourceFileIsNeverDiscoveredOrCompiled() throws Exception {
        final Path outside = Files.writeString(directory.resolve("Hidden.java"), "this is not Java");
        final Path linked = sources.resolve("example/Hidden.java");
        try {
            Files.createSymbolicLink(linked, outside);
        } catch (final java.io.IOException | UnsupportedOperationException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("Symbolic links unavailable: " + unavailable.getMessage());
        }
        try (ReloadEngine engine = engine(false)) {
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(), listener.events);
            assertFalse(engine.reloadNow(List.of(linked)).applied());
            Files.writeString(first, FIRST.replace("public String text()", "public int added; public String text()"));
            final ReloadOutcome applied = engine.reloadNow(List.of(first));
            assertTrue(applied.applied(), applied::detail);
        }
    }

    @Test
    void sourcesWhoseDirectoryBecameALinkAreRetiredWithoutReadingItsTarget() throws Exception {
        final Path outside = Files.createDirectories(directory.resolve("outside"));
        Files.writeString(outside.resolve("First.java"), "this is not Java");
        Files.writeString(outside.resolve("Second.java"), "this is not Java");
        try (ReloadEngine engine = engine(false)) {
            Files.delete(first);
            Files.delete(second);
            Files.delete(first.getParent());
            link(first.getParent(), outside);
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));

            assertEquals(List.of(Set.of(first, second)), rebuilds.stream().map(Set::copyOf).toList(),
                listener.events::toString);
            assertFalse(Files.exists(output.resolve("example/First.class")));
        } finally {
            Files.deleteIfExists(first.getParent());
        }
    }

    /** The outside sources are valid, so a retry that read them would compile and publish them. */
    @ParameterizedTest
    @ValueSource(strings = {"file", "package", "root"})
    void aSourceThatBecomesALinkDuringItsCompilationIsNeverReadOrCompiled(final String replaced) throws Exception {
        final Path outside = Files.createDirectories(directory.resolve("outside"));
        final Path outsidePackage = Files.createDirectories(outside.resolve("example"));
        Files.writeString(outsidePackage.resolve("First.java"), FIRST.replace("one", "outside"));
        Files.writeString(outsidePackage.resolve("Second.java"), SECOND);
        final Path linked = switch (replaced) {
            case "file" -> first;
            case "package" -> first.getParent();
            default -> sources;
        };
        final Path target = outside.resolve(sources.relativize(linked).toString());
        final Path moved = directory.resolve("moved");
        if ("file".equals(replaced)) {
            assumeSymbolicLinks();
        }
        final byte[] published = Files.readAllBytes(output.resolve("example/First.class"));
        final AtomicInteger replacements = new AtomicInteger();
        try (ReloadEngine engine = engine(false)) {
            engine.runAfterNextCompilationRead(() -> {
                try {
                    Files.move(linked, moved);
                    if ("file".equals(replaced)) {
                        Files.createSymbolicLink(linked, target);
                    } else {
                        link(linked, target);
                    }
                    replacements.incrementAndGet();
                } catch (final Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });
            Files.writeString(first, FIRST.replace("one", "two"));
            final ReloadOutcome refused = engine.reloadNow(List.of(first));

            assertEquals(1, replacements.get(), refused::detail);
            assertFalse(refused.applied(), refused::detail);
            assertTrue(refused.detail().contains("Symbolic links are not allowed"), refused::detail);
            assertEquals(0, redefinitions.get());
            assertEquals(List.of(), rebuilds);
            org.junit.jupiter.api.Assertions.assertArrayEquals(published,
                Files.readAllBytes(output.resolve("example/First.class")));

            // The edit is not lost: it applies once the source is back inside its root.
            Files.delete(linked);
            Files.move(moved, linked);
            final ReloadOutcome applied = engine.reloadNow(List.of(first));
            assertTrue(applied.applied(), applied::detail);
            final String text = Files.readString(output.resolve("example/First.class"), StandardCharsets.ISO_8859_1);
            assertTrue(text.contains("two") && !text.contains("outside"));
        } finally {
            if (Files.exists(moved)) {
                Files.deleteIfExists(linked);
            }
        }
    }

    @Test
    void gormScopeAndStructuralScansRefuseLinkedSources() throws Exception {
        final Path outside = Files.createDirectories(directory.resolve("outside-scan"));
        final Path outsideDomain = Files.writeString(outside.resolve("Book.groovy"),
            "package demo\nclass Book { String title; String subtitle }\n");
        final Path outsideJava = Files.writeString(outside.resolve("Registry.java"),
            "package demo;\nclass Registry {}\n");
        final Path domainDir = Files.createDirectories(sources.resolve("grails-app/domain"));
        final Path linkedPkg = domainDir.resolve("demo");
        link(linkedPkg, outside);
        try {
            final Path linkedDomain = linkedPkg.resolve("Book.groovy").toAbsolutePath().normalize();
            final Path linkedJava = linkedPkg.resolve("Registry.java").toAbsolutePath().normalize();
            final byte[] committedDomain = "package demo\nclass Book { String title }\n"
                .getBytes(StandardCharsets.UTF_8);
            final byte[] committedJava = Files.readAllBytes(outsideJava);
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);

            // GormCompileScope must refuse reading through a linked package directory.
            final GormCompileScope.Selection selection = GormCompileScope.select(
                new GormCompileScope.Inputs(
                    List.of(linkedDomain),
                    List.of(linkedDomain),
                    Map.of(linkedDomain, committedDomain),
                    Map.of(linkedDomain, Set.of("demo.Book")),
                    Map.of(linkedDomain, Set.of("demo.Book")),
                    Map.of(),
                    Map.of(),
                    index,
                    ReloadHonestyTest.class.getClassLoader(),
                    null,
                    List.of(sources)),
                loaderArg -> new GormTransformCertificate.Certificate(Set.of("test-gorm-cert-v1"), null),
                new GormCompileScope.SourceCache(),
                snapshot -> names -> Set.of());
            assertFalse(selection.certified(), () -> "expected blocked selection, got " + selection);

            // unchangedJavaRegistry must refuse matching a linked source against committed bytes.
            assertFalse(ReloadEngine.unchangedJavaRegistry(
                linkedJava, "demo.Target", Map.of(linkedJava, committedJava), List.of(sources)));

            // selectStructuralSources static-import scan must refuse reading through a link.
            final AtomicReference<String> reason = new AtomicReference<>();
            final List<Path> all = List.of(first, linkedJava);
            final List<Path> selected = ReloadEngine.selectStructuralSources(
                all, List.of(first), Set.of("example.First"),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                index, true, Map.of(), reason::set, List.of(sources));
            assertEquals(all, selected);
            assertEquals("static-import-evidence-unavailable", reason.get());
        } finally {
            Files.deleteIfExists(linkedPkg);
        }
    }

    private void assumeSymbolicLinks() throws Exception {
        final Path probe = directory.resolve("link-probe");
        try {
            Files.createSymbolicLink(probe, first);
            Files.delete(probe);
        } catch (final java.io.IOException | UnsupportedOperationException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("Symbolic links unavailable: " + unavailable.getMessage());
        }
    }

    @Test
    void aSourceRootThatIsReplacedByALinkCountsAsMissing() throws Exception {
        final Path moved = directory.resolve("moved");
        try (ReloadEngine engine = engine(false)) {
            Files.move(sources, moved);
            link(sources, moved);
            Files.writeString(moved.resolve("example/First.java"), FIRST.replace("one", "two"));
            engine.handleWatchBatch(batch(WatchEventKind.MODIFIED, sources));
            assertEquals(List.of(), rebuilds);
            assertFalse(listener.events.contains("completed:true"), listener.events::toString);
            assertTrue(listener.events.stream().anyMatch(event -> event.startsWith("failed")),
                listener.events::toString);
        } finally {
            Files.deleteIfExists(sources);
        }
    }

    private void compile(final Path source) {
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
            null, null, null, "-d", output.toString(), source.toString()));
    }

    private Path resource(final String name, final String content) throws Exception {
        final Path file = sources.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file.toAbsolutePath().normalize();
    }

    private static PublishedContent contentOf(final List<Path> changed) {
        final PublishedContent.Builder content = PublishedContent.builder();
        for (final Path path : changed) {
            try {
                if (Files.exists(path)) {
                    content.written(path, Files.readAllBytes(path));
                } else {
                    content.deleted(path);
                }
            } catch (final java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        return content.build();
    }

    private static final class NoPublication implements TransactionalResourcePublisher.Publication {
        private final PublishedContent content;

        private NoPublication(final List<Path> changed) {
            content = contentOf(changed);
        }

        @Override
        public PublishedContent published() {
            return content;
        }

        @Override
        public void publish() {
        }

        @Override
        public void commit() {
        }

        @Override
        public void rollback() {
        }
    }

    private static ResourceEvictionHandler recordingInto(final List<List<Path>> evicted) {
        return reporting(changed -> {
            evicted.add(List.copyOf(changed));
            return contentOf(changed);
        });
    }

    private static ResourceEvictionHandler reporting(final Function<List<Path>, PublishedContent> publication) {
        return new ResourceEvictionHandler() {
            @Override
            public EvictionOutcome evict(final List<Path> changed) {
                throw new AssertionError("the engine must ask what was published");
            }

            @Override
            public EvictionOutcome evict(
                final List<Path> changed, final java.util.function.Consumer<PublishedContent> published
            ) {
                published.accept(publication.apply(changed));
                return EvictionOutcome.success(1, Duration.ZERO, "evicted");
            }
        };
    }

    private static WatchBatch batch(final WatchEventKind kind, final Path path) {
        return new WatchBatch(List.of(new WatchedFile(path, kind, Instant.now())), Instant.now());
    }

    private EngineConfig config() throws Exception {
        loader = new java.net.URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        Class.forName("example.First", true, loader);
        Class.forName("example.Second", true, loader);
        return new EngineConfig(List.of(sources), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
    }

    private ReloadEngine engine(final boolean enhanced) throws Exception {
        return engine(enhanced, config());
    }

    private ReloadEngine engine(final boolean enhanced, final EngineConfig config) throws Exception {
        final ContextRebuildHandler handler = rebuildHandler != null ? rebuildHandler : new ContextRebuildHandler() {
            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.add(changedSources);
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }

            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                final Error error = handlerError.get();
                if (error != null) {
                    throw error;
                }
                return false;
            }
        };
        return new ReloadEngine(config.withEnhancedRedefinitionPolicy(policy), listener,
            Optional.of(handler), Optional.ofNullable(evictions), Optional.ofNullable(postRedefinition),
            Optional.ofNullable(resourcePublisher), () -> enhanced,
            replacements -> {
                redefinitions.incrementAndGet();
                return redefiner.apply(replacements);
            },
            (name, owner) -> {
                if (owner instanceof SiblingOutputLoader siblingLoader) {
                    return siblingLoader.loaded(name);
                }
                try {
                    return Optional.of(Class.forName(name, false, owner));
                } catch (final ClassNotFoundException absent) {
                    return Optional.empty();
                }
            }, fileOperations);
    }

    @org.junit.jupiter.api.AfterEach
    void closeLoader() throws Exception {
        if (loader != null) {
            loader.close();
        }
    }

    private static final class RecordingListener implements ReloadListener {
        private final List<String> events = new ArrayList<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private Error thrown;

        @Override
        public void onClassified(final ChangeSet set, final ReloadTier tier) {
            events.add("classified");
        }

        @Override
        public void onReloadStarted(final ReloadTier tier) {
            events.add("started");
        }

        @Override
        public void onReloadCompleted(final ReloadTier tier, final boolean applied, final String detail,
            final Duration duration) {
            events.add("completed:" + applied);
        }

        @Override
        public void onReloadFailed(final ReloadTier tier, final Throwable error) {
            events.add("failed");
            failure.set(error);
            if (thrown != null) {
                throw thrown;
            }
        }
    }
}
