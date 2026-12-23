package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.ReloadDecision;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.watch.WatchBatch;
import com.triumphinteractive.reload.watch.WatchEventKind;
import com.triumphinteractive.reload.watch.WatchedFile;

final class ReloadEngineTest {
    private static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    Path temporaryDirectory;

    @Test
    void successfulMixedGroovyWarningReachesOutcomeAndListeners() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("mixed-groovy-src"));
        final Path output = temporaryDirectory.resolve("mixed-groovy-classes");
        final Path changed = root.resolve("Indy.groovy");
        for (final String name : List.of("Classic", "Indy")) {
            final Path source = root.resolve(name + ".groovy");
            Files.writeString(source, "class " + name + " { String value(Object input) { input.toString() } }");
            final var configuration = new org.codehaus.groovy.control.CompilerConfiguration();
            configuration.setTargetDirectory(output.toFile());
            configuration.setOptimizationOptions(Map.of("indy", name.equals("Indy")));
            try (var loader = new groovy.lang.GroovyClassLoader(getClass().getClassLoader(), configuration)) {
                final var unit = new org.codehaus.groovy.control.CompilationUnit(configuration, null, loader);
                unit.addSource(source.toFile());
                unit.compile();
            }
        }
        final RecordingListener listener = new RecordingListener();
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), listener, handlerThatRebuilds())) {
            Files.writeString(changed, Files.readString(changed).replace("input.toString()", "input.toString().toUpperCase()"));
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("Mixed classic and indy"), outcome::detail);
            assertEquals(outcome.detail(), listener.completedDetail);
            assertEquals(outcome.detail(), listener.decisions.getLast().detail());
        }
    }

    @Test
    void structuralRebuildCompilesOnlyChangedSourceAndItsCaller() throws Exception {
        final Path root = temporaryDirectory.resolve("dependent-src");
        final Path output = temporaryDirectory.resolve("dependent-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
        Files.writeString(caller, "public class Caller { public int value() { return new Changed().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(changed, caller, unrelated), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> paths) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> paths) {
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), new RecordingListener(), handler)) {
            Files.writeString(changed, "public class Changed { public int value() { return 1; } "
                + "public int added() { return 2; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
        }
    }

    @Test
    void removedMethodCompilesProvenReferencers() throws Exception {
        final Path root = temporaryDirectory.resolve("removal-src");
        final Path output = temporaryDirectory.resolve("removal-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } public int gone() { return 2; } }");
        Files.writeString(caller, "public class Caller { public int value() { return new Changed().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> paths) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> paths) {
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), new RecordingListener(), handler)) {
            Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
        }
    }

    @Test
    void reducedVisibilityCompilesProvenReferencers() throws Exception {
        final Path root = temporaryDirectory.resolve("access-src");
        final Path output = temporaryDirectory.resolve("access-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
        Files.writeString(caller, "public class Caller { public int value() { return new Changed().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        final ContextRebuildHandler handler = handlerThatRebuilds();
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), new RecordingListener(), handler)) {
            Files.writeString(changed, "public class Changed { protected int value() { return 1; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
        }
    }

    @Test
    void addedMethodCompilesCallersOfSubclasses() throws Exception {
        final Path root = temporaryDirectory.resolve("subclass-src");
        final Path output = temporaryDirectory.resolve("subclass-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path child = root.resolve("Child.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
        Files.writeString(child, "public class Child extends Changed {}");
        Files.writeString(caller, "public class Caller { public int value() { return new Child().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, child, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed { public int value() { return 1; } "
                + "public int added(String text) { return text.length(); } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 3 of 4 sources"), outcome::detail);
        }
    }

    private static ContextRebuildHandler handlerThatRebuilds() {
        return new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> paths) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> paths) {
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
    }

    @Test
    void changedMethodDescriptorCompilationFailureVetoesTheRebuild() throws Exception {
        final Path root = temporaryDirectory.resolve("descriptor-src");
        final Path output = temporaryDirectory.resolve("descriptor-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
        Files.writeString(caller, "public class Caller { public int value() { return new Changed().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        final byte[] published = Files.readAllBytes(output.resolve("Changed.class"));
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> paths) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> paths) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), new RecordingListener(), handler)) {
            Files.writeString(changed, "public class Changed { public long value() { return 1L; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("Complete application compilation failed"), outcome::detail);
            assertEquals(0, rebuilds.get());
            assertArrayEquals(published, Files.readAllBytes(output.resolve("Changed.class")));
            assertTrue(outcome.detail().contains("compiled 3 of 3 sources"), outcome::detail);
        }
    }

    @Test
    void unusedHelperDescriptorChangeCompilesProvenCallerNotUnrelated() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("helper-src"));
        final Path output = temporaryDirectory.resolve("helper-classes");
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int evidence() { return 1; } "
            + "public static String unusedReloadHelper() { return \"helper\"; } }");
        Files.writeString(caller, "public class Caller { public int evidence() { return new Changed().evidence(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int evidence() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed { public int evidence() { return 1; } "
                + "public static String unusedReloadHelper(String unused) { return unused; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
            assertFalse(outcome.detail().contains("application-ancestor"), outcome::detail);
        }
    }

    @Test
    void signatureChangeOnIndexedApplicationParentUsesProvenCallerClosure() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("ancestor-ok-src"));
        final Path output = temporaryDirectory.resolve("ancestor-ok-classes");
        final Path parent = root.resolve("Parent.java");
        final Path changed = root.resolve("Child.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(parent, "public class Parent { public int other() { return 1; } }");
        Files.writeString(changed, "public class Child extends Parent { public int evidence() { return 2; } "
            + "public static String unusedReloadHelper() { return \"helper\"; } }");
        Files.writeString(caller, "public class Caller { public int evidence() { return new Child().evidence(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int evidence() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(parent, changed, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Child extends Parent { public int evidence() { return 2; } "
                + "public static String unusedReloadHelper(String unused) { return unused; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 2 of 4 sources"), outcome::detail);
            assertFalse(outcome.detail().contains("application-ancestor"), outcome::detail);
        }
    }

    @Test
    void signatureChangeFullCompilesWhenAncestorDeclaresSameName() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("ancestor-name-src"));
        final Path output = temporaryDirectory.resolve("ancestor-name-classes");
        final Path parent = root.resolve("Parent.java");
        final Path changed = root.resolve("Child.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(parent, "public class Parent { public static String unusedReloadHelper() { return \"parent\"; } }");
        Files.writeString(changed, "public class Child extends Parent { public int evidence() { return 2; } "
            + "public static String unusedReloadHelper() { return \"child\"; } }");
        Files.writeString(caller, "public class Caller { public int evidence() { return new Child().evidence(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int evidence() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(parent, changed, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Child extends Parent { public int evidence() { return 2; } "
                + "public static String unusedReloadHelper(String unused) { return unused; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
            assertTrue(engine.lastPhaseDetail().contains("signature-ancestor-name"), engine::lastPhaseDetail);
            assertFalse(engine.lastPhaseDetail().contains("application-ancestor"), engine::lastPhaseDetail);
        }
    }

    @Test
    void signatureEditPlusInheritedOverloadDoesNotKeepStaleCompileStaticDispatch() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("overload-signature-src"));
        final Path output = temporaryDirectory.resolve("overload-signature-classes");
        final Path parent = root.resolve("Parent.groovy");
        final Path changed = root.resolve("Child.groovy");
        final Path caller = root.resolve("Caller.groovy");
        final Path unrelated = root.resolve("Unrelated.groovy");
        Files.writeString(parent, "class Parent { static String pick(Object value) { 'parent' } }\n");
        Files.writeString(changed, "class Child extends Parent {\n"
            + "static String pick(int value) { 'int' }\n"
            + "static String helper() { 'helper' }\n"
            + "}\n");
        Files.writeString(caller,
            "@groovy.transform.CompileStatic class Caller { static String call() { Child.pick('x') } }\n");
        Files.writeString(unrelated, "class Unrelated { int evidence() { 7 } }\n");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(parent, changed, caller, unrelated), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Child").contains("Caller"),
            "CompileStatic caller of Child.pick must reference only Parent");
        try (URLClassLoader before = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
            getClass().getClassLoader())) {
            assertEquals("parent", before.loadClass("Caller").getMethod("call").invoke(null));
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "class Child extends Parent {\n"
                + "static String pick(int value) { 'int' }\n"
                + "static String pick(String value) { 'child' }\n"
                + "static String helper(String unused) { unused }\n"
                + "}\n");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            final Object dispatch;
            try (URLClassLoader after = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
                getClass().getClassLoader())) {
                dispatch = after.loadClass("Caller").getMethod("call").invoke(null);
            }
            assertTrue(!outcome.applied() || "child".equals(dispatch), outcome::detail);
        }
    }

    @Test
    void removedMethodCompilesSubclassThatDoesNotMentionIt() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("removal-subclass-src"));
        final Path output = temporaryDirectory.resolve("removal-subclass-classes");
        final Path changed = root.resolve("Changed.java");
        final Path child = root.resolve("Child.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } public int gone() { return 2; } }");
        Files.writeString(child, "public class Child extends Changed {}");
        Files.writeString(caller, "public class Caller { public int value() { return new Changed().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, child, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 3 of 4 sources"), outcome::detail);
        }
    }

    @Test
    void failedDescriptorSubsetDoesNotStickLaterCompatibleEdit() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("stuck-src"));
        final Path output = temporaryDirectory.resolve("stuck-classes");
        final Path typeA = root.resolve("A.java");
        final Path typeB = root.resolve("B.java");
        final Path typeC = root.resolve("C.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(typeA, "public class A { public String value() { return \"a\"; } }");
        Files.writeString(typeC, "public class C { public int accept(String value) { return value.length(); } }");
        Files.writeString(typeB, "public class B { public int call() { return new C().accept(new A().value()); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(typeA, typeB, typeC, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(typeA, "public class A { public Integer value() { return 1; } }");
            final ReloadOutcome failed = engine.reloadNow(List.of(typeA));
            assertFalse(failed.applied(), failed::detail);
            Files.writeString(typeC, "public class C { public int accept(Integer value) { return value; } }");
            final ReloadOutcome recovered = engine.reloadNow(List.of(typeC));
            assertTrue(recovered.applied(), recovered::detail);
            assertTrue(recovered.detail().contains("compiled 3 of 4 sources"), recovered::detail);
        }
    }

    @Test
    void callerOnlyReloadRecoversUnpublishedCalleeSignature() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("caller-only-src"));
        final Path output = temporaryDirectory.resolve("caller-only-classes");
        final Path typeA = root.resolve("A.java");
        final Path typeB = root.resolve("B.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(typeA, "public class A { public String value() { return \"a\"; } }");
        Files.writeString(typeB, "public class B { public String call() { return new A().value(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(typeA, typeB, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(typeA, "public class A { public Integer value() { return 1; } }");
            final ReloadOutcome failed = engine.reloadNow(List.of(typeA));
            assertFalse(failed.applied(), failed::detail);
            Files.writeString(typeB, "public class B { public Integer call() { return new A().value(); } }");
            final ReloadOutcome recovered = engine.reloadNow(List.of(typeB));
            assertTrue(recovered.applied(), recovered::detail);
            assertTrue(recovered.detail().contains("compiled 2 of 3 sources"), recovered::detail);
            try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                assertEquals(Integer.class, loader.loadClass("A").getMethod("value").getReturnType());
                assertEquals(Integer.class, loader.loadClass("B").getMethod("call").getReturnType());
            }
        }
    }

    @Test
    void recoveredSourceRemovalDeletesSecondaryClassOnUnrelatedBodyReload() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("recovered-extra-src"));
        final Path output = temporaryDirectory.resolve("recovered-extra-classes");
        final Path typeA = root.resolve("A.java");
        final Path typeB = root.resolve("B.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(typeA, "public class A { public int value() { return 1; } } class Extra { public int value() { return 2; } }");
        Files.writeString(typeB, "public class B { public int value() { return 1; } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(typeA, typeB, unrelated), output).success());
        }
        assertTrue(Files.exists(output.resolve("Extra.class")));
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(typeA, "public class A { public int value() { return broken; } } class Extra {}");
            final ReloadOutcome failed = engine.reloadNow(List.of(typeA));
            assertFalse(failed.applied(), failed::detail);
            Files.writeString(typeA, "public class A { public int value() { return 3; } }");
            Files.writeString(typeB, "public class B { public int value() { return 4; } }");
            final ReloadOutcome recovered = engine.reloadNow(List.of(typeB));
            assertTrue(recovered.applied(), recovered::detail);
            assertFalse(Files.exists(output.resolve("Extra.class")), recovered::detail);
            try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                assertEquals(3, loader.loadClass("A").getMethod("value").invoke(
                    loader.loadClass("A").getDeclaredConstructor().newInstance()));
            }
        }
    }

    @Test
    void failedOnlySourceDeletionRemovesPublishedClass() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("failed-only-delete-src"));
        final Path output = temporaryDirectory.resolve("failed-only-delete-classes");
        final Path source = root.resolve("Only.java");
        Files.writeString(source, "public class Only { public int value() { return 1; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final Path classFile = output.resolve("Only.class");
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(source, "public class Only { public int value() { return broken; } }");
            final ReloadOutcome failed = engine.reloadNow(List.of(source));
            assertFalse(failed.applied(), failed::detail);
            assertTrue(Files.exists(classFile), failed::detail);
            Files.delete(source);
            final ReloadOutcome deleted = engine.reloadNow(List.of(source));
            assertFalse(Files.exists(classFile), deleted::detail);
            final ReloadOutcome retried = engine.reloadNow(List.of(source));
            assertFalse(Files.exists(classFile), retried::detail);
        }
    }

    @Test
    void methodRemovalPlusShadowingFieldIsNotApplied() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("shadow-removal-src"));
        final Path output = temporaryDirectory.resolve("shadow-removal-classes");
        final Path changed = root.resolve("Changed.java");
        final Path route = root.resolve("Route.java");
        final Path consumer = root.resolve("Consumer.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public static class Names { "
            + "public static final String PATH = \"/v1\"; } public int gone() { return 1; } }");
        Files.writeString(route, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
            + "public @interface Route { String value(); }");
        Files.writeString(consumer, "@Route(Changed.Names.PATH) public class Consumer {}");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(changed, route, consumer, unrelated), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final Map<Path, byte[]> published = snapshotClassOutput(output);
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed { public static class Names { "
                + "public static final String PATH = \"/v1\"; } public Names Names; }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("Complete application compilation failed"), outcome::detail);
            assertClassOutputEquals(published, output);
        }
    }

    @Test
    void failedEditOfSourceAddedAfterStartupIsRecovered() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("dynamic-fail-src"));
        final Path output = temporaryDirectory.resolve("dynamic-fail-classes");
        final Path typeA = root.resolve("A.java");
        final Path typeB = root.resolve("B.java");
        final Path typeC = root.resolve("C.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(typeB, "public class B { public int call() { return new C().accept(\"a\"); } }");
        Files.writeString(typeC, "public class C { public int accept(String value) { return value.length(); } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(typeB, typeC, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(typeA, "public class A { public String value() { return \"a\"; } }");
            final ReloadOutcome added = engine.reloadNow(List.of(typeA));
            assertTrue(added.applied(), added::detail);
            Files.writeString(typeB, "public class B { public int call() { return new C().accept(new A().value()); } }");
            final ReloadOutcome caller = engine.reloadNow(List.of(typeB));
            assertTrue(caller.applied(), caller::detail);
            Files.writeString(typeA, "public class A { public Integer value() { return 1; } }");
            final ReloadOutcome failed = engine.reloadNow(List.of(typeA));
            assertFalse(failed.applied(), failed::detail);
            Files.writeString(typeC, "public class C { public int accept(Object value) { return 1; } }");
            final ReloadOutcome recovered = engine.reloadNow(List.of(typeC));
            assertTrue(recovered.applied(), recovered::detail);
            assertTrue(recovered.detail().contains("compiled 3 of 4 sources"), recovered::detail);
            try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                assertEquals(Integer.class, loader.loadClass("A").getMethod("value").getReturnType());
            }
        }
    }

    @Test
    void classRetentionAnnotationRemovalStaysOnProvenCallerClosure() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("class-ann-src"));
        final Path output = temporaryDirectory.resolve("class-ann-classes");
        final Path changed = root.resolve("Changed.java");
        final Path consumer = root.resolve("Consumer.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS) "
            + "public @interface Changed { String value() default \"\"; int extra() default 0; }");
        Files.writeString(consumer, "@Changed(\"text\") public class Consumer {}");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(changed, consumer, unrelated), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS) "
                + "public @interface Changed { String value() default \"\"; }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
        }
    }

    @Test
    void sourceRetentionAnnotationRemovalDoesNotReportApplied() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("source-ann-src"));
        final Path output = temporaryDirectory.resolve("source-ann-classes");
        final Path changed = root.resolve("Changed.java");
        final Path consumer = root.resolve("Consumer.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.SOURCE) "
            + "public @interface Changed { String value(); }");
        Files.writeString(consumer, "@Changed(\"text\") public class Consumer {}");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(changed, consumer, unrelated), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.SOURCE) "
                + "public @interface Changed { int count(); }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(engine.lastPhaseDetail().contains("source-retention-annotation"), engine::lastPhaseDetail);
        }
    }

    @Test
    void fieldAndConstructorRemovalStillCompileEverySource() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("member-removal-src"));
        final Path output = temporaryDirectory.resolve("member-removal-classes");
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public Changed(String value) {} "
            + "public int value() { return 1; } public int marker; }");
        Files.writeString(caller, "public class Caller { public Changed call() { return new Changed(\"x\"); } }");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed { public Changed(String value) {} public int value() { return 1; } }");
            final ReloadOutcome field = engine.reloadNow(List.of(changed));
            assertTrue(field.applied(), field::detail);
            assertTrue(field.detail().contains("compiled 3 of 3 sources"), field::detail);
            Files.writeString(changed, "public class Changed { public Changed() {} public int value() { return 1; } }");
            Files.writeString(caller, "public class Caller { public Changed call() { return new Changed(); } }");
            final ReloadOutcome constructor = engine.reloadNow(List.of(changed, caller));
            assertTrue(constructor.applied(), constructor::detail);
            assertTrue(constructor.detail().contains("compiled 3 of 3 sources"), constructor::detail);
        }
    }

    @Test
    void missingOrUnreadableSignatureAncestorCompilesEverySource() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("missing-ancestor-src"));
        final Path output = temporaryDirectory.resolve("missing-ancestor-classes");
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed { public int evidence() { return 1; } }");
        Files.writeString(caller, "public class Caller { public int evidence() { return new Changed().evidence(); } }");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        final List<Path> all = List.of(changed, caller, unrelated);
        final Map<Path, Set<String>> owners = Map.of(changed, Set.of("Changed"),
            caller, Set.of("Caller"), unrelated, Set.of("Unrelated"));
        final Map<String, byte[]> missingPrevious = Map.of("Changed",
            classWithMethod("Changed", "missing/MissingParent", "unusedReloadHelper", "()Ljava/lang/String;"));
        final Map<String, byte[]> missingCurrent = Map.of("Changed",
            classWithMethod("Changed", "missing/MissingParent", "unusedReloadHelper", "(Ljava/lang/String;)Ljava/lang/String;"));
        final List<String> missingReasons = new ArrayList<>();
        assertEquals(all, ReloadEngine.selectStructuralSources(
            all, List.of(changed), Set.of("Changed"), missingCurrent, missingPrevious, Map.of(),
            Map.of(), owners, index, true, Map.of(), missingReasons::add));
        assertTrue(missingReasons.get(0).startsWith("signature-ancestor-missing:"), missingReasons::toString);
        assertFalse(missingReasons.get(0).contains("application-ancestor"), missingReasons::toString);
        final Path mainClasses = Path.of(PublishedReferenceIndex.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final Path corrupt = mainClasses.resolve("siganc/UnreadableParent.class");
        Files.createDirectories(corrupt.getParent());
        Files.write(corrupt, new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 1});
        try {
            final Map<String, byte[]> unreadablePrevious = Map.of("Changed",
                classWithMethod("Changed", "siganc/UnreadableParent", "unusedReloadHelper", "()Ljava/lang/String;"));
            final Map<String, byte[]> unreadableCurrent = Map.of("Changed",
                classWithMethod("Changed", "siganc/UnreadableParent", "unusedReloadHelper", "(Ljava/lang/String;)Ljava/lang/String;"));
            final List<String> unreadableReasons = new ArrayList<>();
            assertEquals(all, ReloadEngine.selectStructuralSources(
                all, List.of(changed), Set.of("Changed"), unreadableCurrent, unreadablePrevious, Map.of(),
                Map.of(), owners, index, true, Map.of(), unreadableReasons::add));
            assertTrue(unreadableReasons.get(0).startsWith("signature-ancestor-unreadable:"), unreadableReasons::toString);
            assertFalse(unreadableReasons.get(0).contains("application-ancestor"), unreadableReasons::toString);
        } finally {
            Files.deleteIfExists(corrupt);
        }
    }

    private static byte[] classWithMethod(
        final String internalName, final String superInternalName, final String method, final String descriptor
    ) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, superInternalName, null);
        writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).visitEnd();
        writer.visitMethod(Opcodes.ACC_PUBLIC, method, descriptor, null, null).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void structuralSelectionFailsClosedForUnknownOwnersAndPropertyAndRetriesFailedSubset() throws Exception {
        final Path root = temporaryDirectory.resolve("selector-src");
        final Path output = temporaryDirectory.resolve("selector-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed {}");
        Files.writeString(caller, "public class Caller { void call() { new Changed(); } }");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, caller, unrelated), output).success());
        }
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        final List<Path> all = List.of(changed, caller, unrelated);
        final Map<String, byte[]> bytes = Map.of("Changed", Files.readAllBytes(output.resolve("Changed.class")));
        final Map<Path, Set<String>> owners = Map.of(changed, Set.of("Changed"),
            caller, Set.of("Caller"), unrelated, Set.of("Unrelated"));
        assertEquals(List.of(changed, caller), ReloadEngine.selectStructuralSources(
            all, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        assertEquals(all, ReloadEngine.selectStructuralSources(
            all, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(),
            Map.of(changed, Set.of("Changed")), index, true));
        try {
            System.setProperty("triumph.reload.fullStructuralCompile", "true");
            assertEquals(all, ReloadEngine.selectStructuralSources(
                all, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        } finally {
            System.clearProperty("triumph.reload.fullStructuralCompile");
        }
        final Path sameLine = root.resolve("SameLine.java");
        Files.writeString(sameLine, "package p; import static p.A.*; class SameLine {}");
        final List<Path> withSameLine = List.of(changed, caller, unrelated, sameLine);
        assertEquals(withSameLine, ReloadEngine.selectStructuralSources(
            withSameLine, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        final Path namedStatic = root.resolve("NamedStatic.java");
        Files.writeString(namedStatic, "import static p.Changed.Nested; class NamedStatic {}");
        final List<Path> withNamed = List.of(changed, caller, unrelated, namedStatic);
        assertEquals(withNamed, ReloadEngine.selectStructuralSources(
            withNamed, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        final Path unicode = root.resolve("Unicode.java");
        final Path slashy = root.resolve("Slashy.groovy");
        Files.writeString(slashy, """
            class Slashy {
                String hidden = $/ /* /$
            }
            import static demo.A.foo
            """);
        final List<Path> withSlashy = List.of(changed, caller, unrelated, slashy);
        assertEquals(withSlashy, ReloadEngine.selectStructuralSources(
            withSlashy, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        Files.writeString(slashy, "class Slashy { def regex = /[/*]/ }\nimport static Changed.foo\n");
        assertEquals(withSlashy, ReloadEngine.selectStructuralSources(
            withSlashy, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        Files.writeString(unicode, "class Unicode { String s = \"\\u0020\"; }");
        final List<Path> withUnicode = List.of(changed, caller, unrelated, unicode);
        assertEquals(withUnicode, ReloadEngine.selectStructuralSources(
            withUnicode, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        final Path groovyStar = root.resolve("Star.groovy");
        Files.writeString(groovyStar, "package demo\nimport static demo.A.*\nclass Star {}\n");
        final List<Path> withGroovy = List.of(changed, caller, unrelated, groovyStar);
        assertEquals(withGroovy, ReloadEngine.selectStructuralSources(
            withGroovy, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        final List<List<Path>> attempts = new ArrayList<>();
        Files.writeString(caller,
            "import static java.nio.file.Files.*; public class Caller { void call() { new Changed(); } }");
        assertEquals(List.of(changed, caller), ReloadEngine.selectStructuralSources(
            all, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
        final ReloadEngine.StructuralCompilation fallback = ReloadEngine.compileWithFallback(
            List.of(changed, caller), all, paths -> {
                attempts.add(paths);
                return new ReloadEngine.CapturedCompilation(
                    new CompilationResult(paths.equals(all), Map.of(), Map.of(),
                        paths.equals(all) ? List.of() : List.of("subset failed"), Duration.ZERO),
                    Map.of());
            });
        assertEquals(List.of(List.of(changed, caller), all), attempts);
        assertEquals(all, fallback.sources());
        assertTrue(fallback.result().success());
    }

    @ParameterizedTest
    @ValueSource(strings = {"OK", "*"})
    void unrelatedHttpStatusStaticImportDoesNotExpandStructuralCompilation(final String member) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("http-status-src"));
        final Path output = temporaryDirectory.resolve("http-status-classes");
        final Path status = Files.createDirectories(root.resolve("library")).resolve("HttpStatus.java");
        final Path changed = root.resolve("Changed.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(status, "package library; public enum HttpStatus { OK }");
        Files.writeString(changed, "public class Changed { public int value() { return 1; } }");
        Files.writeString(caller, "import static library.HttpStatus." + member + "; public class Caller { "
            + "public Object value() { new Changed().value(); return OK; } }");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(status, changed, caller, unrelated), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed { public int value() { return 1; } public void added() {} }");
            final ReloadOutcome result = engine.reloadNow(List.of(changed));
            assertTrue(result.applied(), result::detail);
            assertTrue(result.detail().contains("compiled 2 of 4 sources"), result::detail);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"field", "static", "hierarchy", "domain", "constant", "constantAncestor", "constantAncestorCollision", "domainAssociation"})
    void fieldChangesSelectSubclassClosureUnlessHierarchyDomainStaticOrConstantRisk(final String change) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("field-src"));
        final Path output = temporaryDirectory.resolve("field-classes");
        final Path changedRoot = change.startsWith("domain")
            ? Files.createDirectories(root.resolve("grails-app/domain")) : root;
        final Path changed = changedRoot.resolve("Changed.java");
        final Path child = root.resolve("Child.java");
        final Path grandchild = root.resolve("Grandchild.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        final Path other = root.resolve("Other.java");
        final String inherited = change.startsWith("constantAncestor") ? " implements java.io.ObjectStreamConstants " : "";
        Files.writeString(changed, "public class Changed " + inherited + " { public int value() { return 1; } }");
        Files.writeString(child, "public class Child extends Changed {}");
        Files.writeString(grandchild, "public class Grandchild extends Child {}");
        Files.writeString(caller, "public class Caller { public int call() { return new Grandchild().value(); } }");
        Files.writeString(unrelated, "public class Unrelated {}");
        Files.writeString(other, "public class Other {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, child, grandchild, caller, unrelated, other), output).success());
        }
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "public class Changed " + inherited + (change.equals("hierarchy") ? "extends Other " : "")
                + "{ public int value() { return 1; } "
                + (change.equals("constant") ? "public static final int ADDED = 2;"
                    : change.equals("static") ? "public static int added;"
                    : change.equals("constantAncestorCollision") ? "public int STREAM_MAGIC;"
                    : change.equals("domainAssociation") ? "public Other added;" : "public int added;") + " }");
            final ReloadOutcome result = engine.reloadNow(List.of(changed));
            assertTrue(result.applied(), result::detail);
            final int count = change.equals("field") || change.equals("constantAncestor") ? 4 : 6;
            assertTrue(result.detail().contains("compiled " + count + " of 6 sources"), result::detail);
        }
    }

    @Test
    void nonconstantFieldShadowingVetoesRebuildWhenAnnotationConsumerBreaks() throws Exception {
        assertInheritedConstantReload(false);
    }

    @Test
    void superclassChangeRecompilesAnnotationConsumer() throws Exception {
        assertInheritedConstantReload(true);
    }

    private void assertInheritedConstantReload(final boolean changeSuperclass) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("inherited-src"));
        final Path output = temporaryDirectory.resolve("inherited-classes");
        final Path parent = Files.writeString(root.resolve("Parent.java"),
            "public class Parent { public static final String PATH = \"/v1\"; }");
        final Path other = Files.writeString(root.resolve("Other.java"),
            "public class Other { public static final String PATH = \"/v2\"; }");
        final Path changed = Files.writeString(root.resolve("Changed.java"), "public class Changed extends Parent {}");
        final Path route = Files.writeString(root.resolve("Route.java"),
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                + "public @interface Route { String value(); }");
        final Path consumer = Files.writeString(root.resolve("Consumer.java"),
            "@Route(Changed.PATH) public class Consumer {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(parent, other, changed, route, consumer), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Consumer"));
        final Map<Path, byte[]> original = snapshotClassOutput(output);
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> sources) { return true; }

            @Override
            public RebuildOutcome rebuild(final List<Path> sources) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(), handler)) {
            Files.writeString(changed, changeSuperclass ? "public class Changed extends Other {}"
                : "public class Changed extends Parent { public static String PATH = \"/v2\"; }");
            final ReloadOutcome result = engine.reloadNow(List.of(changed));
            if (changeSuperclass) {
                assertTrue(result.applied(), result::detail);
                assertEquals(1, rebuilds.get());
                try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                    final Class<?> annotation = loader.loadClass("Route");
                    final java.lang.annotation.Annotation value = loader.loadClass("Consumer").getAnnotations()[0];
                    assertEquals("/v2", annotation.getMethod("value").invoke(value));
                }
            } else {
                assertFalse(result.applied(), result::detail);
                assertTrue(result.detail().contains("Complete application compilation failed"), result::detail);
                assertEquals(0, rebuilds.get());
                assertClassOutputEquals(original, output);
            }
        }
    }

    @Test
    void unresolvedGeneratedCallerFailsClosedToTheWholeApplication() throws Exception {
        final Path root = temporaryDirectory.resolve("orphan-caller-src");
        final Path output = temporaryDirectory.resolve("orphan-caller-classes");
        Files.createDirectories(root);
        final Path changed = root.resolve("Changed.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "public class Changed {}");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(changed, unrelated), output).success());
        }
        final ClassWriter orphan = new ClassWriter(0);
        orphan.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "Orphan$1", null, "java/lang/Object", null);
        orphan.visitField(Opcodes.ACC_PUBLIC, "ref", "LChanged;", null, null).visitEnd();
        orphan.visitEnd();
        Files.write(output.resolve("Orphan$1.class"), orphan.toByteArray());
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        final List<Path> all = List.of(changed, unrelated);
        final Map<String, byte[]> bytes = Map.of("Changed", Files.readAllBytes(output.resolve("Changed.class")));
        final Map<Path, Set<String>> owners = Map.of(
            changed, Set.of("Changed"), unrelated, Set.of("Unrelated"));
        assertEquals(all, ReloadEngine.selectStructuralSources(
            all, List.of(changed), Set.of("Changed"), bytes, bytes, Map.of(), owners, index, true));
    }

    @Test
    void stringNamedCallerIsRecompiledWhenTheTargetChangesShape() throws Exception {
        final Path root = temporaryDirectory.resolve("string-caller-src");
        final Path output = temporaryDirectory.resolve("string-caller-classes");
        final Path changed = root.resolve("example/Changed.java");
        final Path caller = root.resolve("example/Caller.java");
        final Path unrelated = root.resolve("example/Unrelated.java");
        Files.createDirectories(changed.getParent());
        Files.writeString(changed, "package example; public class Changed { public int value() { return 1; } }");
        Files.writeString(caller, "package example; public class Caller { public String label() { return \"example.Changed\"; } }");
        Files.writeString(unrelated, "package example; public class Unrelated { public int value() { return 7; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(changed, caller, unrelated), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()), new RecordingListener(), handlerThatRebuilds())) {
            Files.writeString(changed, "package example; public class Changed { public int value() { return 1; } "
                + "public int added() { return 2; } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
        }
    }

    @Test
    void addedStaticOverloadRecompilesStarImportCaller() throws Exception {
        final Path root = temporaryDirectory.resolve("static-star-src");
        final Path output = temporaryDirectory.resolve("static-star-classes");
        final Path typeA = root.resolve("demo/A.java");
        final Path typeB = root.resolve("demo/B.java");
        final Path caller = root.resolve("demo/Caller.java");
        Files.createDirectories(typeA.getParent());
        Files.writeString(typeA, """
            package demo;
            public class A {
                public static String marker() { return "a"; }
            }
            """);
        Files.writeString(typeB, """
            package demo;
            public class B {
                public static Object foo(Object value) { return "b-object"; }
            }
            """);
        Files.writeString(caller, """
            package demo;
            import static demo.A.*;
            import static demo.B.*;
            public class Caller {
                public static Object call() { return foo("x"); }
            }
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(typeA, typeB, caller), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        try (ReloadEngine engine = testEngine(
            engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(),
            new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> paths) {
                    return true;
                }

                @Override
                public RebuildOutcome rebuild(final List<Path> paths) {
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            },
            ReloadEngine.defaultFileOperations())) {
            Files.writeString(typeA, """
                package demo;
                public class A {
                    public static String marker() { return "a"; }
                    public static String foo(String value) { return "a-string"; }
                }
                """);
            final ReloadOutcome outcome = engine.reloadNow(List.of(typeA));
            assertTrue(outcome.applied(), outcome::detail);
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> callerClass = Class.forName("demo.Caller", true, loader);
            assertEquals("a-string", callerClass.getMethod("call").invoke(null));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "import static demo.A.foo;\nimport static demo.B.foo;\n",
        "import static demo.Child.foo;\nimport static demo.B.foo;\n",
        "import/*gap*/static demo.A.foo;\nimport/*gap*/static demo.B.foo;\n",
        "// header\rimport static demo.A.foo;\rimport static demo.B.foo;\r"
    })
    void addedStaticOverloadRecompilesNamedImportCaller(final String imports) throws Exception {
        final String token = Integer.toHexString(imports.hashCode());
        final Path root = temporaryDirectory.resolve("static-named-" + token);
        final Path output = temporaryDirectory.resolve("static-named-classes-" + token);
        final Path typeA = root.resolve("demo/A.java");
        final Path typeB = root.resolve("demo/B.java");
        final Path caller = root.resolve("demo/Caller.java");
        final Path unrelated = root.resolve("demo/Unrelated.java");
        Files.createDirectories(typeA.getParent());
        Files.writeString(unrelated, "package demo; public class Unrelated {}");
        final List<Path> initialSources = new ArrayList<>(List.of(typeA, typeB, caller, unrelated));
        if (imports.contains("demo.Child")) {
            initialSources.add(Files.writeString(root.resolve("demo/Child.java"),
                "package demo; public class Child extends A {}"));
        }
        Files.writeString(typeA, """
            package demo;
            public class A {
                public static Object foo(Object value) { return "a-object"; }
            }
            """);
        Files.writeString(typeB, """
            package demo;
            public class B {
                public static Object foo(CharSequence value) { return "b-charsequence"; }
            }
            """);
        Files.writeString(caller, "package demo;\n" + imports + """
            public class Caller {
                public static Object call() { return foo("x"); }
            }
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(initialSources, output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        try (URLClassLoader before = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            assertEquals("b-charsequence",
                Class.forName("demo.Caller", true, before).getMethod("call").invoke(null));
        }
        try (ReloadEngine engine = testEngine(
            engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(),
            new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> paths) {
                    return true;
                }

                @Override
                public RebuildOutcome rebuild(final List<Path> paths) {
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            },
            ReloadEngine.defaultFileOperations())) {
            Files.writeString(typeA, """
                package demo;
                public class A {
                    public static Object foo(Object value) { return "a-object"; }
                    public static String foo(String value) { return "a-string"; }
                }
                """);
            final ReloadOutcome outcome = engine.reloadNow(List.of(typeA));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains(imports.contains("demo.Child")
                ? "compiled 5 of 5 sources" : "compiled 2 of 4 sources"), outcome::detail);
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            assertEquals("a-string",
                Class.forName("demo.Caller", true, loader).getMethod("call").invoke(null));
        }
    }

    @Test
    void compilerSemanticsAcceptJava21PublicationFromJava25CompilerButRejectBytecodeChanges() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("compiler-semantics-src");
        final Path source = sourceRoot.resolve("example/Versioned.java");
        final Path output = temporaryDirectory.resolve("compiler-semantics-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source,
            "package example; public class Versioned { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        final byte[] unchanged;
        final byte[] changed;
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(List.of(source), output);
            assertTrue(first.success(), () -> first.diagnostics().toString());
            unchanged = first.classBytes().get("example.Versioned");
            Files.writeString(source,
                "package example; public class Versioned { public int value() { return 2; } }",
                StandardCharsets.UTF_8);
            final CompilationResult second = compiler.compile(List.of(source), output);
            assertTrue(second.success(), () -> second.diagnostics().toString());
            changed = second.classBytes().get("example.Versioned");
        }

        assertTrue(sameCompilerSemantics(
            withClassVersion(unchanged, Opcodes.V25), withClassVersion(unchanged, Opcodes.V21)));
        assertFalse(sameCompilerSemantics(
            withClassVersion(unchanged, Opcodes.V25), withClassVersion(changed, Opcodes.V21)));
        assertFalse(sameCompilerSemantics(
            withPreviewClassVersion(unchanged, Opcodes.V25), withClassVersion(unchanged, Opcodes.V21)));
    }

    @Test
    void java21PublishedCompanionDoesNotForceContextRebuildWhenReloadCompilerUsesJava25() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("published-java21-src");
        final Path service = sourceRoot.resolve("example/Service.java");
        final Path companion = sourceRoot.resolve("example/Companion.java");
        final Path output = temporaryDirectory.resolve("published-java21-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service,
            "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(companion,
            "package example; public class Companion { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        compileForJava21(List.of(service, companion), output);

        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicReference<Map<Class<?>, byte[]>> redefined = new AtomicReference<>();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final Class<?> loadedCompanion = Class.forName("example.Companion", true, loader);
            try (ReloadEngine engine = new ReloadEngine(
                engineConfig(sourceRoot, output, loader).withEnhancedRedefinitionPolicy(request -> true),
                new RecordingListener(), Optional.of(changedSources -> {
                    rebuilds.incrementAndGet();
                    return RebuildOutcome.success(Duration.ZERO, "unexpected rebuild");
                }), Optional.empty(), Optional.empty(), () -> true, replacements -> {
                    redefined.set(Map.copyOf(replacements));
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, (name, targetLoader) -> switch (name) {
                    case "example.Service" -> Optional.of(loadedService);
                    case "example.Companion" -> Optional.of(loadedCompanion);
                    default -> Optional.empty();
                })) {
                Files.writeString(service,
                    "package example; public class Service { public int value() { return 1; } "
                        + "public int added() { return 2; } }",
                    StandardCharsets.UTF_8);

                final ReloadOutcome outcome = engine.reloadNow(List.of(service));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
                assertEquals(0, rebuilds.get());
                assertEquals(java.util.Set.of(loadedService), redefined.get().keySet());
                assertArrayEquals(Files.readAllBytes(output.resolve("example/Companion.class")),
                    com.triumphinteractive.reload.agent.DefinedClassBytes.get(loadedCompanion).orElseThrow());
            }
        }
    }

    @Test
    void snapshotsDynamicTargetLoaderOnceForCompilationAndLoadedClassLookup() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("dynamic-loader-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("dynamic-loader-classes");
        final Path dependencySource = temporaryDirectory.resolve("dynamic-loader-dependency-src/helper/Value.java");
        final Path dependencyOutput = temporaryDirectory.resolve("dynamic-loader-dependency-classes");
        Files.createDirectories(source.getParent());
        Files.createDirectories(dependencySource.getParent());
        Files.writeString(dependencySource,
            "package helper; public final class Value { public static String message() { return \"two\"; } }",
            StandardCharsets.UTF_8);
        writeSource(source, "return \"one\";");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(dependencySource), dependencyOutput).success());
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (URLClassLoader loaderA = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null);
             URLClassLoader loaderB = new URLClassLoader(
                 new java.net.URL[] {output.toUri().toURL(), dependencyOutput.toUri().toURL()}, null)) {
            Class.forName("example.Reloadable", true, loaderA);
            final Class<?> activeClass = Class.forName("example.Reloadable", true, loaderB);
            final AtomicReference<ClassLoader> activeLoader = new AtomicReference<>(loaderA);
            final AtomicInteger supplierCalls = new AtomicInteger();
            final List<ClassLoader> lookupLoaders = new CopyOnWriteArrayList<>();
            final Supplier<ClassLoader> switchingSupplier = () -> {
                final ClassLoader snapshot = activeLoader.get();
                if (supplierCalls.incrementAndGet() == 1) {
                    activeLoader.set(loaderA);
                }
                return snapshot;
            };
            final EngineConfig config = EngineConfig.of(
                List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), switchingSupplier);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> false,
                replacements -> {
                    assertEquals(java.util.Set.of(activeClass), replacements.keySet());
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                (name, loader) -> {
                    lookupLoaders.add(loader);
                    return loader == loaderB ? Optional.of(activeClass) : Optional.empty();
                })) {
                supplierCalls.set(0);
                activeLoader.set(loaderB);
                writeSource(source, "return helper.Value.message();");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(1, supplierCalls.get());
                assertFalse(lookupLoaders.isEmpty());
                assertTrue(lookupLoaders.stream().allMatch(loader -> loader == loaderB));
            }
        }
    }

    @Test
    void publishesBodyOnlyChangeWhenNoAffectedClassIsReportedLoaded() throws Exception {
        final Fixture fixture = createFixture("return \"one\";");
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            assertTrue(new com.triumphinteractive.reload.agent.RedefinitionService()
                .findLoadedClass("example.Reloadable", loader).isEmpty());
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(List.of(ReloadTier.IN_PLACE), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.IN_PLACE, outcome.tier());
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("no affected classes are currently loaded"), outcome::detail);
        }
    }

    @Test
    void classifiesBodyOnlyGroovyChangeThroughTheSameInPlacePath() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("groovy-src");
        final Path source = sourceRoot.resolve("example/GroovyReloadable.groovy");
        final Path output = temporaryDirectory.resolve("groovy-classes");
        Files.createDirectories(source.getParent());
        writeGroovySource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(source), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final RecordingListener listener = new RecordingListener();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("example.GroovyReloadable", true, loader);
            final EngineConfig config = new EngineConfig(
                List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
            try (ReloadEngine engine = new ReloadEngine(
                config,
                listener,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                () -> false,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                ReloadEngineTest::findLoadedClass)) {
                writeGroovySource(source, "two");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertEquals(List.of(ReloadTier.IN_PLACE), listener.classifiedTiers);
                assertEquals(ReloadTier.IN_PLACE, outcome.tier());
                assertTrue(outcome.applied(), outcome::detail);
            }
        }
    }

    @Test
    void publishedProvenanceAllowsGroovyReloadWhenStartupCompileCannotOwnEverySource() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("groovy-provenance-src");
        final Path source = sourceRoot.resolve("example/GroovyReloadable.groovy");
        final Path broken = sourceRoot.resolve("example/Broken.groovy");
        final Path output = temporaryDirectory.resolve("groovy-provenance-classes");
        final Path snapshot = temporaryDirectory.resolve("groovy-provenance.snapshot");
        Files.createDirectories(source.getParent());
        writeGroovySource(source, "one");
        Files.writeString(broken, "package example\nclass Broken { MissingType value }\n", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(source), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot);
        CompilationProvenance.publish(List.of(sourceRoot), output, snapshot);
        final RecordingListener listener = new RecordingListener();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("example.GroovyReloadable", true, loader);
            final EngineConfig config = new EngineConfig(
                List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
            try (ReloadEngine engine = new ReloadEngine(
                config,
                listener,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                () -> false,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                ReloadEngineTest::findLoadedClass)) {
                writeGroovySource(source, "two");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertEquals(List.of(ReloadTier.IN_PLACE), listener.classifiedTiers, outcome::detail);
                assertEquals(ReloadTier.IN_PLACE, outcome.tier());
                assertTrue(outcome.applied(), outcome::detail);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cache", "signature-order", "generic-change"})
    void isolatedGroovyBodyReloadRetainsLiveCompilerCacheFieldsWithoutCompilingUnrelatedSources(final String variant) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("cache-src/example"));
        final Path source = root.resolve("GroovyReloadable.groovy");
        final Path unrelated = root.resolve("Unrelated.groovy");
        final Path output = temporaryDirectory.resolve("cache-classes");
        final String original = "package example\nclass GroovyReloadable implements java.util.function.Supplier<String> { "
            + "String get() { 'one' } }\n";
        Files.writeString(source, original);
        Files.writeString(unrelated, "package example\nclass Unrelated {}\n");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source, unrelated), output, getClass().getClassLoader()).success());
        }
        final Path published = output.resolve("example/GroovyReloadable.class");
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(Files.readAllBytes(published)).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(final int version, final int access, final String name, final String signature,
                final String superName, final String[] interfaces) {
                final String reordered = "Ljava/lang/Object;Lgroovy/lang/GroovyObject;"
                    + "Ljava/util/function/Supplier<Ljava/lang/" + (variant.equals("generic-change") ? "Object" : "String") + ";>;";
                super.visit(version, access, name, variant.equals("cache") ? signature : reordered, superName, interfaces);
            }
        }, 0);
        if (variant.equals("cache")) {
            writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                "$staticClassInfo$", "Lorg/codehaus/groovy/reflection/ClassInfo;", null, null).visitEnd();
        }
        Files.write(published, writer.toByteArray());
        class Loader extends URLClassLoader {
            Loader() throws Exception { super(new java.net.URL[] {output.toUri().toURL()}, ReloadEngineTest.class.getClassLoader()); }
            Class<?> unknown() throws Exception {
                final byte[] bytes = Files.readAllBytes(output.resolve("example/Unrelated.class"));
                return defineClass("example.Unrelated", bytes, 0, bytes.length);
            }
        }
        try (Loader loader = new Loader()) {
            final Class<?> loaded = Class.forName("example.GroovyReloadable", true, loader);
            assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(loader.unknown()).isEmpty());
            try (ReloadEngine engine = new ReloadEngine(engineConfig(root.getParent(), output, loader),
                new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(), () -> false,
                replacements -> {
                    assertFalse(ShapeComparator.compare(ClassShapeReader.read(
                        com.triumphinteractive.reload.agent.DefinedClassBytes.get(loaded).orElseThrow()),
                        ClassShapeReader.read(replacements.get(loaded))).structural());
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, ReloadEngineTest::findLoadedClass)) {
                Files.writeString(source, original.replace("'one'", "'two'"));
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                if (variant.equals("generic-change")) {
                    assertFalse(outcome.applied(), outcome::detail);
                    assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                    return;
                }
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE, outcome.tier(), outcome::detail);
                assertTrue(outcome.detail().contains("compiled 1 of 2 sources"), outcome::detail);
            }
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"method,false", "field,false", "reorder,false", "superclass,false",
        "method,true", "field,true", "reorder,true", "superclass,true"})
    void structuralScopeUsesPreviousTextHierarchyInsteadOfPublishedInterfaceOrder(
        final String edit, final boolean enhanced
    ) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("hierarchy-drift-src"));
        final Path source = root.resolve("OrderedController.groovy");
        final Path caller = root.resolve("Caller.groovy");
        final Path unrelated = root.resolve("Unrelated.groovy");
        final Path output = temporaryDirectory.resolve("hierarchy-drift-classes");
        final String original = "class OrderedController implements java.io.Serializable, Cloneable { "
            + "String value() { 'before' } }";
        Files.writeString(source, original);
        Files.writeString(caller,
            "@groovy.transform.CompileStatic class Caller { static String call() { new OrderedController().value() } }");
        Files.writeString(unrelated, "class Unrelated {}");
        final List<Path> all = List.of(source, caller, unrelated);
        final byte[] enginePrevious;
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(all, output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
            enginePrevious = initial.classBytes().get("OrderedController");
        }
        final Path published = output.resolve("OrderedController.class");
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(enginePrevious).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(final int version, final int access, final String name, final String signature,
                final String superName, final String[] interfaces) {
                final String[] reordered = interfaces.clone();
                reordered[0] = interfaces[1];
                reordered[1] = interfaces[0];
                super.visit(version, access, name, signature, superName, reordered);
            }
        }, 0);
        Files.write(published, writer.toByteArray());
        assertTrue(PublishedReferenceIndex.changedHierarchy(enginePrevious, writer.toByteArray()));
        // With no same-compiler previous output, an ordering mismatch must still select everything.
        assertEquals(all, ReloadEngine.selectStructuralSources(all, List.of(source), Set.of("OrderedController"),
            Map.of("OrderedController", enginePrevious), Map.of("OrderedController", writer.toByteArray()),
            Map.of(source, Set.of("OrderedController")), Map.of(caller, Set.of("Caller"), unrelated, Set.of("Unrelated")),
            PublishedReferenceIndex.scan(output), true));
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = paths -> {
            rebuilds.incrementAndGet();
            try (URLClassLoader replacement = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
                final Class<?> type = replacement.loadClass("OrderedController");
                assertEquals("after", replacement.loadClass("Caller").getMethod("call").invoke(null));
                final Object instance = type.getConstructor().newInstance();
                if (edit.equals("method")) {
                    assertEquals("added", type.getMethod("added").invoke(instance));
                } else if (edit.equals("field")) {
                    assertEquals("added", type.getField("marker").get(instance));
                }
                assertEquals(edit.equals("reorder") ? Cloneable.class : java.io.Serializable.class,
                    type.getInterfaces()[0]);
                assertEquals(edit.equals("superclass") ? java.util.ArrayList.class : Object.class, type.getSuperclass());
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
            return RebuildOutcome.success(Duration.ZERO, "rebuilt");
        };
        try (URLClassLoader loader = new URLClassLoader(
            new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> loaded = Class.forName("OrderedController", true, loader);
            assertEquals(Cloneable.class, loaded.getInterfaces()[0]);
            try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, loader), new RecordingListener(),
                Optional.of(handler), Optional.empty(), Optional.empty(), () -> enhanced,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO), ReloadEngineTest::findLoadedClass)) {
                String changed = original.replace("'before'", "'after'");
                changed = switch (edit) {
                    case "method" -> changed.replace("String value()", "String added() { 'added' }; String value()");
                    case "field" -> changed.replace("String value()", "public String marker = 'added'; String value()");
                    case "reorder" -> changed.replace("java.io.Serializable, Cloneable", "Cloneable, java.io.Serializable");
                    case "superclass" -> changed.replace("implements", "extends java.util.ArrayList implements");
                    default -> throw new IllegalArgumentException(edit);
                };
                Files.writeString(source, changed);
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertEquals(1, rebuilds.get());
                final boolean full = edit.equals("reorder") || edit.equals("superclass");
                assertTrue(outcome.detail().contains(full ? "compiled 3 of 3 sources" : "compiled 2 of 3 sources"),
                    outcome::detail);
            }
        }
    }

    @Test
    void intentionalGenericInterfaceReorderReachesTheReplacementLoader() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("reorder-src"));
        final Path source = root.resolve("Reordered.groovy");
        final Path output = temporaryDirectory.resolve("reorder-classes");
        final String first = "java.util.function.Supplier<String>, Comparable<String>";
        final String second = "Comparable<String>, java.util.function.Supplier<String>";
        final String original = "class Reordered implements " + first
            + " { String get() { 'body' }; int compareTo(String other) { 0 } }";
        Files.writeString(source, original);
        final Path unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source, unrelated), output, getClass().getClassLoader()).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("Reordered", true, loader);
            final ContextRebuildHandler handler = paths -> {
                rebuilds.incrementAndGet();
                try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
                    final var interfaces = Class.forName("Reordered", true, replacement).getGenericInterfaces();
                    assertEquals("java.lang.Comparable<java.lang.String>", interfaces[0].getTypeName());
                    assertEquals("java.util.function.Supplier<java.lang.String>", interfaces[1].getTypeName());
                } catch (final Exception failure) {
                    throw new IllegalStateException(failure);
                }
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            };
            try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, loader), new RecordingListener(),
                Optional.of(handler), Optional.empty(), Optional.empty(), () -> false,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO), ReloadEngineTest::findLoadedClass)) {
                Files.writeString(source, original.replace(first, second));
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertEquals(1, rebuilds.get());
                assertTrue(outcome.detail().contains("compiled 2 of 2 sources"), outcome::detail);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "rollback", "external-write"})
    void retainedCompanionIsRecheckedAndNeverRewritten(final String scenario) throws Exception {
        final Path root = temporaryDirectory.resolve("src");
        final Path source = root.resolve("example/Body.groovy");
        final Path output = temporaryDirectory.resolve("classes");
        final Path marker = temporaryDirectory.resolve("provenance");
        final String original = "package example\nclass Body { String message() { 'one' }; "
            + "static class Helper { String value() { 'unchanged' } } }\n";
        Files.createDirectories(source.getParent());
        Files.writeString(source, original);
        try (var compiler = new IncrementalCompiler()) {
            final var initial = compiler.compile(List.of(source), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final Path helper = output.resolve("example/Body$Helper.class");
        final Path primary = output.resolve("example/Body.class");
        final byte[] prior = Files.readAllBytes(primary);
        final byte[] oldHelper = Files.readAllBytes(helper);
        final var changes = new AtomicInteger();
        final var files = new RecordingFileOperations();
        try (var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> owner = Class.forName("example.Body", true, loader);
            Class.forName("example.Body$Helper", false, loader);
            CompilationProvenance.capture(List.of(root), output, marker);
            CompilationProvenance.publish(List.of(root), output, marker);
            final var config = new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
            final PostRedefinitionHandler refresh = paths -> "rollback".equals(scenario)
                ? PostRedefinitionOutcome.failure(Duration.ZERO, "reject")
                : PostRedefinitionOutcome.success(Duration.ZERO, "ok");
            try (var engine = new ReloadEngine(config, new RecordingListener(), Optional.empty(), Optional.empty(),
                    Optional.of(refresh), () -> false, replacements -> {
                        assertEquals(Set.of(owner), replacements.keySet());
                        changes.incrementAndGet();
                        return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                    }, ReloadEngineTest::findLoadedClass, files)) {
                Files.writeString(source, original.replace("'one'", "'two'"));
                files.reads.clear();
                if ("external-write".equals(scenario)) {
                    files.changeOnSecondRead = helper;
                }
                final var outcome = engine.reloadNow(List.of(source));
                assertEquals("success".equals(scenario), outcome.applied(), outcome::detail);
                assertEquals("success".equals(scenario) ? 1 : "rollback".equals(scenario) ? 2 : 0, changes.get(),
                    outcome::detail);
                assertFalse(files.moves.contains(helper));
                assertArrayEquals("external-write".equals(scenario) ? new byte[] { 42 } : oldHelper,
                    Files.readAllBytes(helper));
                assertEquals(!outcome.applied(), Arrays.equals(prior, Files.readAllBytes(primary)));
            }
        }
    }

    @Test
    void groovyBodyReloadStaysInPlaceWhenPublishedClassShapeDiffersFromReloadCompiler() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("groovy-shape-src");
        final Path source = sourceRoot.resolve("example/GroovyReloadable.groovy");
        final Path broken = sourceRoot.resolve("example/Broken.groovy");
        final Path output = temporaryDirectory.resolve("groovy-shape-classes");
        final Path snapshot = temporaryDirectory.resolve("groovy-shape.snapshot");
        Files.createDirectories(source.getParent());
        writeGroovySource(source, "one");
        Files.writeString(broken, "package example\nclass Broken { MissingType value }\n", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(source), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final Path published = output.resolve("example/GroovyReloadable.class");
        final RecordingListener listener = new RecordingListener();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("example.GroovyReloadable", true, loader);
            Files.write(published, withSyntheticField(Files.readAllBytes(published), "compilerMarker"));
            CompilationProvenance.capture(List.of(sourceRoot), output, snapshot);
            CompilationProvenance.publish(List.of(sourceRoot), output, snapshot);
            final EngineConfig config = new EngineConfig(
                List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
            try (ReloadEngine engine = new ReloadEngine(
                config,
                listener,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                () -> false,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                ReloadEngineTest::findLoadedClass)) {
                writeGroovySource(source, "two");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertEquals(List.of(ReloadTier.IN_PLACE), listener.classifiedTiers, outcome::detail);
                assertEquals(ReloadTier.IN_PLACE, outcome.tier());
                assertTrue(outcome.applied(), outcome::detail);
            }
        }
    }

    @Test
    void escalatesBodyOnlyChangeWhenTheContextHandlerRequiresRebuild() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "framework required a rebuild");
            }

            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return true;
            }
        };
        final Fixture fixture = createFixture("return \"one\";", handler);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(1, rebuilds.get());
        }
    }

    @Test
    void requiredRebuildBypassesEnhancedRedefinitionEvenWhenPolicyAllows() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "framework required a rebuild");
            }

            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return true;
            }
        };
        final Fixture fixture = createFixture(
            "return \"one\";",
            handler,
            null,
            true,
            replacements -> {
                attempts.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ofMillis(2));
            });
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(1, rebuilds.get());
            assertEquals(0, attempts.get());
        }
    }

    @Test
    void structuralRebuildRecompilesUnchangedCallerWhenHandlerRequiresRebuild() throws Exception {
        final Path root = temporaryDirectory.resolve("rebuild-caller-src");
        final Path service = root.resolve("example/Service.java");
        final Path caller = root.resolve("example/Caller.java");
        final Path output = temporaryDirectory.resolve("rebuild-caller-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service,
            "package example; public class Service { public int value(int x) { return x; } }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example; public class Caller { public int call() { return new Service().value(1); } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, caller), output).success());
        }
        final Path callerClass = output.resolve("example/Caller.class");
        final byte[] callerBefore = Files.readAllBytes(callerClass);
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "rebuilt after signature change");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null);
             ReloadEngine engine = new ReloadEngine(
                 engineConfig(root, output, loader),
                 new RecordingListener(),
                 Optional.of(handler),
                 Optional.empty(),
                 Optional.empty(),
                 () -> false,
                 replacements -> {
                     throw new AssertionError("signature change must not redefine in place");
                 },
                 ReloadEngineTest::findLoadedClass)) {
            Files.writeString(service,
                "package example; public class Service { public int value(long x) { return (int) x; } }",
                StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(service));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertEquals(1, rebuilds.get());
            assertFalse(java.util.Arrays.equals(callerBefore, Files.readAllBytes(callerClass)));
        }
    }

    @Test
    void structuralSubsetRebuildIgnoresUnrelatedBrokenSource() throws Exception {
        final Path root = temporaryDirectory.resolve("rebuild-fallback-src");
        final Path service = root.resolve("example/Service.java");
        final Path broken = root.resolve("example/Broken.java");
        final Path output = temporaryDirectory.resolve("rebuild-fallback-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service,
            "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(broken,
            "package example; public class Broken { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, broken), output).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "rebuilt from incremental bytes");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null);
             ReloadEngine engine = new ReloadEngine(
                 engineConfig(root, output, loader),
                 new RecordingListener(),
                 Optional.of(handler),
                 Optional.empty(),
                 Optional.empty(),
                 () -> false,
                 replacements -> {
                     throw new AssertionError("handler rebuild must not redefine in place");
                 },
                 ReloadEngineTest::findLoadedClass)) {
            Files.writeString(broken, "package example; class Broken { MissingType value }\n", StandardCharsets.UTF_8);
            Files.writeString(service,
                "package example; public class Service { public int value() { return 1; } "
                    + "public int added() { return 2; } }",
                StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(service));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertEquals(1, rebuilds.get());
            assertTrue(Files.isRegularFile(output.resolve("example/Service.class")));
        }
    }

    @Test
    void discoveredDomainCompanionForcesContextRebuildAndReachesFrameworkCallbacks() throws Exception {
        final Path root = temporaryDirectory.resolve("domain-companion-src");
        final Path service = root.resolve("src/main/java/example/Service.java");
        final Path domain = root.resolve("grails-app/domain/example/PendingDomain.java");
        final Path output = temporaryDirectory.resolve("domain-companion-classes");
        Files.createDirectories(service.getParent());
        Files.createDirectories(domain.getParent());
        Files.writeString(service, "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(domain,
            "package example; public class PendingDomain { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, domain), output).success());
        }
        final AtomicReference<List<Path>> requiredSources = new AtomicReference<>();
        final AtomicReference<List<Path>> rebuiltSources = new AtomicReference<>();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                requiredSources.set(List.copyOf(changedSources));
                return changedSources.contains(domain.toAbsolutePath().normalize());
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuiltSources.set(List.copyOf(changedSources));
                return RebuildOutcome.success(Duration.ZERO, "rebuilt domain companion");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.of(handler), Optional.empty(), Optional.empty(),
                () -> true, replacements -> {
                    throw new AssertionError("domain companion must bypass enhanced redefinition");
                },
                (name, targetLoader) -> name.equals("example.Service")
                    ? Optional.of(loadedService)
                    : Optional.empty())) {
                Files.writeString(service,
                    "package example; public class Service { public int value() { return 1; } "
                        + "public int added() { return 2; } }",
                    StandardCharsets.UTF_8);
                Files.writeString(domain,
                    "package example; public class PendingDomain { public int value() { return 2; } }",
                    StandardCharsets.UTF_8);

                final ReloadOutcome outcome = engine.reloadNow(List.of(service));

                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(java.util.Set.of(service.toAbsolutePath().normalize(), domain.toAbsolutePath().normalize()),
                    java.util.Set.copyOf(requiredSources.get()));
                assertEquals(java.util.Set.copyOf(requiredSources.get()), java.util.Set.copyOf(rebuiltSources.get()));
            }
        }
    }

    @Test
    void unchangedDomainIsNotPresentedAsAContextRebuild() throws Exception {
        final Path root = temporaryDirectory.resolve("unchanged-domain-src");
        final Path service = root.resolve("src/main/java/example/Service.java");
        final Path domain = root.resolve("grails-app/domain/example/PendingDomain.java");
        final Path output = temporaryDirectory.resolve("unchanged-domain-classes");
        Files.createDirectories(service.getParent());
        Files.createDirectories(domain.getParent());
        Files.writeString(service, "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(domain,
            "package example; public class PendingDomain { public int value() { return new Service().value(); } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, domain), output).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return changedSources.stream().anyMatch(path ->
                    path.toString().replace('\\', '/').contains("/grails-app/domain/"));
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "domain forced a rebuild");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.of(handler), Optional.empty(), Optional.empty(),
                () -> true, replacements -> {
                    assertTrue(replacements.containsKey(loadedService));
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                (name, targetLoader) -> "example.Service".equals(name)
                    ? Optional.of(loadedService) : Optional.empty())) {
                Files.writeString(service,
                    "package example; public class Service { public int value() { return 1; } "
                        + "public int added() { return 2; } }",
                    StandardCharsets.UTF_8);
                final ReloadOutcome outcome = engine.reloadNow(List.of(service));
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier(), outcome::detail);
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(0, rebuilds.get());
            }
        }
    }

    @Test
    void unchangedDomainWhoseCallRebindsForcesContextRebuildBeforeRedefinition() throws Exception {
        final Path root = temporaryDirectory.resolve("rebind-domain-src");
        final Path service = root.resolve("src/main/java/example/Service.java");
        final Path domain = root.resolve("grails-app/domain/example/PendingDomain.java");
        final Path output = temporaryDirectory.resolve("rebind-domain-classes");
        Files.createDirectories(service.getParent());
        Files.createDirectories(domain.getParent());
        Files.writeString(service,
            "package example; public class Service { public int value(int input) { return input; } }",
            StandardCharsets.UTF_8);
        Files.writeString(domain,
            "package example; public class PendingDomain { public int value() { return new Service().value(1); } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, domain), output).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changedSources) {
                return changedSources.stream().anyMatch(path ->
                    path.toString().replace('\\', '/').contains("/grails-app/domain/"));
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> changedSources) {
                rebuilds.incrementAndGet();
                assertTrue(changedSources.stream().anyMatch(path ->
                    path.toString().replace('\\', '/').contains("/grails-app/domain/")));
                return RebuildOutcome.success(Duration.ZERO, "rebound domain rebuilt");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final Class<?> loadedDomain = Class.forName("example.PendingDomain", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.of(handler), Optional.empty(), Optional.empty(),
                () -> true, replacements -> {
                    throw new AssertionError("rebound domain must rebuild before redefinition");
                },
                (name, targetLoader) -> switch (name) {
                    case "example.Service" -> Optional.of(loadedService);
                    case "example.PendingDomain" -> Optional.of(loadedDomain);
                    default -> Optional.empty();
                })) {
                Files.writeString(service,
                    "package example; public class Service { public int value(long input) { return (int) input; } }",
                    StandardCharsets.UTF_8);
                final ReloadOutcome outcome = engine.reloadNow(List.of(service));
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(1, rebuilds.get());
            }
        }
    }

    @Test
    void unavailableGroovyCompilerNeverInvokesContextRebuildOrClaimsSuccess() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("unavailable-groovy-src");
        final Path source = sourceRoot.resolve("example/Greeting.groovy");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package example\nclass Greeting {}\n", StandardCharsets.UTF_8);
        final AtomicInteger rebuilds = new AtomicInteger();
        final ClassLoader withoutGroovy = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("org.codehaus.groovy.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot),
            temporaryDirectory.resolve("unavailable-classes"),
            Duration.ofMillis(10),
            Duration.ofMillis(10),
            withoutGroovy);
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new RecordingListener(),
            changedSources -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected");
            })) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.detail().contains("Groovy incremental compilation is unavailable"), outcome::detail);
            assertEquals(0, rebuilds.get());
        }
    }

    @Test
    void structuralChangeIsNotAppliedInPlaceAndReportsEscalation() throws Exception {
        final Fixture fixture = createFixture("return \"one\";");
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().matches(
                "Structural class change detected; rebuild the application context\\..* compiled 1 of 1 sources in \\d+ms"),
                outcome::detail);
        }
    }

    @Test
    void explicitPolicyApprovalRoutesStructuralMethodAdditionToEnhancedRedefinition() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            true,
            replacements -> {
                attempts.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ofMillis(2));
            });
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(1, attempts.get());
            assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
            assertTrue(outcome.applied());
            assertEquals(Boolean.TRUE, fixture.listener().completedApplied);
            assertEquals(outcome.detail(), fixture.listener().completedDetail);
        }
    }

    @Test
    void javaBodyScopeReceivesTheLiveBaselineAndOnlyTheChangedOwner() throws Exception {
        final List<Class<?>> observed = new java.util.ArrayList<>();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override public RedefinitionScope beforeBodyRedefinition(final List<Path> sources,
                final Class<?> owner, final byte[] previous, final byte[] candidate) {
                observed.add(owner);
                assertArrayEquals(com.triumphinteractive.reload.agent.DefinedClassBytes.get(owner).orElseThrow(), previous);
                assertFalse(java.util.Arrays.equals(previous, candidate));
                return () -> { };
            }
            @Override public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                return PostRedefinitionOutcome.success(Duration.ZERO, "refreshed");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", null, null, refresh, false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> owner = Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");
            final ReloadOutcome result = engine.reloadNow(List.of(fixture.source()));
            assertTrue(result.applied(), result::detail);
            assertEquals(List.of(owner), observed);
        }
    }

    @Test
    void frameworkFenceSpansMutationRefreshAndTerminalFailure() throws Exception {
        final List<String> events = new java.util.ArrayList<>();
        final var failRefresh = new java.util.concurrent.atomic.AtomicBoolean();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override public RedefinitionScope beforeRedefinition(final List<Path> sources) {
                events.add("fence");
                return () -> events.add("release");
            }
            @Override public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                events.add("refresh");
                return failRefresh.get() ? PostRedefinitionOutcome.failure(Duration.ZERO, "failed MVC refresh")
                    : PostRedefinitionOutcome.success(Duration.ZERO, "refreshed");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", null, null, refresh, true, replacements -> {
            events.add("redefine");
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            assertTrue(engine.reloadNow(List.of(fixture.source())).applied());
            assertEquals(List.of("fence", "redefine", "refresh", "release"), events);
            events.clear();
            failRefresh.set(true);
            fixture.writeMethod("return \"three\"; } public int another() { return 3;");
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
            assertEquals(List.of("fence", "redefine", "refresh", "release"), events);
        }
    }

    @Test
    void staleInstanceContextRebuildRunsHandlerInsteadOfInPlaceRollback() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicInteger redefines = new AtomicInteger();
        final PostRedefinitionHandler refresh = sources -> PostRedefinitionOutcome.contextRebuild(
            Duration.ZERO, "existing instance keeps the old helper");
        final Fixture fixture = createFixture("return \"old-helper\";", sources -> {
            rebuilds.incrementAndGet();
            return RebuildOutcome.success(Duration.ZERO, "context replaced");
        }, null, refresh, false, replacements -> {
            redefines.incrementAndGet();
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> type = Class.forName("example.Reloadable", true, loader);
            final Object existing = type.getDeclaredConstructor().newInstance();
            assertEquals("old-helper", type.getMethod("message").invoke(existing));
            fixture.writeMethod("return \"new-helper\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(1, rebuilds.get(), outcome::detail);
            assertEquals(1, redefines.get(), () -> "redefinition was rolled back: " + outcome.detail());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertFalse(ReloadTier.IN_PLACE == outcome.tier() && outcome.applied()
                && "old-helper".equals(type.getMethod("message").invoke(existing)),
                () -> "old helper left as a successful in-place result: " + outcome.detail());
        }
    }

    @Test
    void rejectedRebuildAfterRedefinitionMustNotLeaveNewDefinedBytes() throws Exception {
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final AtomicReference<Class<?>> loaded = new AtomicReference<>();
        final AtomicReference<byte[]> liveDuringRejection = new AtomicReference<>();
        final PostRedefinitionHandler refresh = sources -> PostRedefinitionOutcome.contextRebuild(
            Duration.ZERO, "existing instance keeps the old helper");
        final Fixture fixture = createFixture("return \"old-helper\";", sources -> {
            final Class<?> type = loaded.get();
            liveDuringRejection.set(type == null
                ? null
                : com.triumphinteractive.reload.agent.DefinedClassBytes.get(type).orElse(null));
            return RebuildOutcome.failure(Duration.ZERO, "replacement rejected");
        }, null, refresh, false, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final byte[] oldFile = Files.readAllBytes(classFile);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> type = Class.forName("example.Reloadable", true, loader);
            loaded.set(type);
            final byte[] oldLive = com.triumphinteractive.reload.agent.DefinedClassBytes.get(type).orElse(null);
            fixture.writeMethod("return \"new-helper\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            final byte[] fileNow = Files.readAllBytes(classFile);
            final byte[] liveAfter = com.triumphinteractive.reload.agent.DefinedClassBytes.get(type).orElse(null);
            final byte[] liveDuring = liveDuringRejection.get();
            assertTrue(liveDuring != null, () -> "redefinition did not publish live bytes before rejection: "
                + outcome.detail());
            assertTrue(oldLive == null || !Arrays.equals(oldLive, liveDuring),
                "rejection did not observe the new generation");
            assertFalse(!outcome.applied()
                && Arrays.equals(oldFile, fileNow)
                && liveAfter != null
                && Arrays.equals(liveAfter, liveDuring),
                () -> "applied=false with old output and new DefinedClassBytes: " + outcome.detail());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"rejected", "throws", "missing", "reconciled"})
    void rejectedContextReplacementReconcilesFrameworkAfterRestoringBytes(final String phase) throws Exception {
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final AtomicReference<String> frameworkState = new AtomicReference<>("old");
        final AtomicInteger rollbacks = new AtomicInteger();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                frameworkState.set("mutated");
                return PostRedefinitionOutcome.contextRebuild(Duration.ZERO, "existing instance keeps the old helper");
            }

            @Override
            public PostRedefinitionOutcome afterRollback(final List<Path> sources) {
                rollbacks.incrementAndGet();
                if (phase.equals("reconciled")) {
                    frameworkState.set("restored");
                    return PostRedefinitionOutcome.success(Duration.ZERO, "framework matches restored bytes");
                }
                return PostRedefinitionOutcome.failure(Duration.ZERO, "framework still on the rejected generation");
            }
        };
        final ContextRebuildHandler context = phase.equals("missing") ? null : sources -> {
            if (phase.equals("throws")) {
                throw new IllegalStateException("replacement exploded");
            }
            return RebuildOutcome.failure(Duration.ZERO, "replacement rejected");
        };
        final Fixture fixture = createFixture("return \"old-helper\";", context, null, refresh, false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final byte[] previous = Files.readAllBytes(classFile);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"new-helper\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(1, rollbacks.get(), outcome::detail);
            assertArrayEquals(previous, Files.readAllBytes(classFile));
            assertFalse(outcome.applied(), outcome::detail);
            if (phase.equals("reconciled")) {
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertEquals("restored", frameworkState.get());
                final ReloadOutcome again = engine.reloadNow(List.of(fixture.source()));
                assertEquals(ReloadTier.CONTEXT_REBUILD, again.tier(), again::detail);
                assertFalse(again.detail().contains("unrecoverable"), again::detail);
            } else {
                assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
                assertTrue(outcome.detail().contains("could not be reconciled"), outcome::detail);
                assertEquals("mutated", frameworkState.get());
                assertFalse(engine.isRunning(), outcome::detail);
            }
        }
    }

    @Test
    void thrownResourcePreparationRestoresPreviousMethodBehavior() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("prepare-failure-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("prepare-failure-classes");
        final Path resource = sourceRoot.resolve("messages.properties");
        final Path classFile = output.resolve("example/Reloadable.class");
        Files.createDirectories(source.getParent());
        writeSource(source, "return \"old\";");
        Files.writeString(resource, "greeting=old", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        final List<Map<Class<?>, byte[]>> attempts = new ArrayList<>();
        final TransactionalResourcePublisher publisher = changedResources -> {
            throw new IOException("resource preparation failed");
        };
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
             ReloadEngine engine = new ReloadEngine(
                engineConfig(sourceRoot, output, loader),
                new RecordingListener(),
                Optional.of(changedSources -> {
                    throw new AssertionError("replacement must not run when resource preparation throws");
                }),
                Optional.of(changedResources -> EvictionOutcome.success(0, Duration.ZERO, "unused")),
                Optional.of(changedSources -> PostRedefinitionOutcome.contextRebuild(
                    Duration.ZERO, "existing instance keeps the old helper")),
                Optional.of(publisher),
                () -> false,
                replacements -> {
                    attempts.add(new LinkedHashMap<>(replacements));
                    try {
                        com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                            .redefineClasses(replacements.entrySet().stream()
                                .map(entry -> new java.lang.instrument.ClassDefinition(
                                    entry.getKey(), entry.getValue()))
                                .toArray(java.lang.instrument.ClassDefinition[]::new));
                    } catch (final Exception failure) {
                        throw new IllegalStateException(failure);
                    }
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                ReloadEngineTest::findLoadedClass,
                ReloadEngine.defaultFileOperations())) {
            final Class<?> type = Class.forName("example.Reloadable", true, loader);
            final Object existing = type.getDeclaredConstructor().newInstance();
            assertEquals("old", type.getMethod("message").invoke(existing));
            final byte[] oldFile = Files.readAllBytes(classFile);
            writeSource(source, "return \"new\";");
            Files.writeString(resource, "greeting=new", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(source, resource));

            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("resource preparation failed"), outcome::detail);
            assertTrue(attempts.size() >= 2,
                () -> "restore did not run after preparation failed, attempts=" + attempts.size()
                    + " " + outcome.detail());
            assertEquals("old", type.getMethod("message").invoke(existing));
            assertArrayEquals(oldFile, Files.readAllBytes(classFile));
        }
    }

    @Test
    void redefinedBodyIsVisibleBeforeFrameworkRefreshReturns() throws Exception {
        final CountDownLatch refreshEntered = new CountDownLatch(1);
        final CountDownLatch bodySeen = new CountDownLatch(1);
        final AtomicReference<String> seenDuringRefresh = new AtomicReference<>();
        final AtomicReference<Object> instance = new AtomicReference<>();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                refreshEntered.countDown();
                try {
                    assertTrue(bodySeen.await(30, java.util.concurrent.TimeUnit.SECONDS),
                        "caller did not observe the redefined body before refresh returned");
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return PostRedefinitionOutcome.success(Duration.ZERO, "refresh after the new body was visible");
            }
        };
        final Fixture fixture = createFixture("return \"controller-v1\";", null, null, refresh, false, replacements -> {
            try {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow().redefineClasses(
                    replacements.entrySet().stream()
                        .map(entry -> new java.lang.instrument.ClassDefinition(entry.getKey(), entry.getValue()))
                        .toArray(java.lang.instrument.ClassDefinition[]::new));
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        final Thread observer = new Thread(() -> {
            try {
                if (!refreshEntered.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    seenDuringRefresh.set("refresh-did-not-start");
                    return;
                }
                final Object live = instance.get();
                seenDuringRefresh.set((String) live.getClass().getMethod("message").invoke(live));
            } catch (final Exception failure) {
                seenDuringRefresh.set(failure.toString());
            } finally {
                bodySeen.countDown();
            }
        }, "body-visible-during-refresh");
        observer.setDaemon(true);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> type = Class.forName("example.Reloadable", true, loader);
            instance.set(type.getDeclaredConstructor().newInstance());
            assertEquals("controller-v1", type.getMethod("message").invoke(instance.get()));
            observer.start();
            fixture.writeMethod("return \"controller-v2\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.IN_PLACE, outcome.tier(), outcome::detail);
            assertEquals("controller-v2", seenDuringRefresh.get());
            assertEquals("controller-v2", type.getMethod("message").invoke(instance.get()));
        } finally {
            bodySeen.countDown();
            observer.interrupt();
            observer.join(5_000);
        }
    }

    @Test
    void frameworkFenceFailureBeforeMutationRestoresOutputWithoutRedefinition() throws Exception {
        final AtomicInteger mutations = new AtomicInteger();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override public RedefinitionScope beforeRedefinition(final List<Path> sources) {
                throw new IllegalStateException("cannot acquire framework fence");
            }
            @Override public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                throw new AssertionError("must not refresh");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", null, null, refresh, true, replacements -> {
            mutations.incrementAndGet();
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            final Path output = temporaryDirectory.resolve("classes/example/Reloadable.class");
            final byte[] before = Files.readAllBytes(output);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            assertFalse(engine.reloadNow(List.of(fixture.source())).applied());
            assertEquals(0, mutations.get());
            assertArrayEquals(before, Files.readAllBytes(output));
        }
    }

    @Test
    void defaultPolicyDeniesEnhancedRedefinitionDespiteCapability() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            true,
            replacements -> {
                attempts.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(0, attempts.get());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
        }
    }

    @Test
    void deniedOrThrowingPolicyUsesContextHandlerWithoutRedefinition() throws Exception {
        final List<EnhancedRedefinitionPolicy> policies = List.of(
            request -> false,
            request -> { throw new IllegalStateException("policy failure"); });
        final List<String> expectedDenyReasons = List.of(
            com.triumphinteractive.reload.core.ReloadDecision.DENY_POLICY,
            com.triumphinteractive.reload.core.ReloadDecision.DENY_POLICY_FAILED);
        for (int index = 0; index < policies.size(); index++) {
            final EnhancedRedefinitionPolicy policy = policies.get(index);
            final AtomicInteger attempts = new AtomicInteger();
            final AtomicInteger rebuilds = new AtomicInteger();
            final Fixture fixture = createFixture(
                "return \"one\";",
                changed -> {
                    rebuilds.incrementAndGet();
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                },
                null,
                true,
                replacements -> {
                    attempts.incrementAndGet();
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                });
            try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(policy)) {
                Class.forName("example.Reloadable", true, loader);
                fixture.writeMethod("return \"two\"; } public int added() { return 2;");

                final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

                assertEquals(0, attempts.get());
                assertEquals(1, rebuilds.get());
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(1, fixture.listener().decisions.size());
                final com.triumphinteractive.reload.core.ReloadDecision decision = fixture.listener().decisions.getFirst();
                assertEquals(ReloadTier.CONTEXT_REBUILD, decision.classifiedTier());
                assertEquals(ReloadTier.CONTEXT_REBUILD, decision.selectedTier());
                assertTrue(decision.enhancedCandidate());
                assertTrue(decision.enhancedSupported());
                assertFalse(decision.policyAllowed());
                assertFalse(decision.mutationAttempted());
                assertEquals(expectedDenyReasons.get(index), decision.denyReason());
            }
        }
    }

    @Test
    void compileFailureThenOverflowAfterEnhancedDenyDoesNotRepublishPreviousGate() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            changed -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            },
            null,
            true,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> false)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome denied = engine.reloadNow(List.of(fixture.source()));

            assertTrue(denied.applied(), denied::detail);
            assertEquals(1, rebuilds.get());
            assertEquals(1, fixture.listener().decisions.size());
            assertEquals(ReloadDecision.DENY_POLICY, fixture.listener().decisions.getFirst().denyReason());
            assertTrue(fixture.listener().decisions.getFirst().enhancedCandidate());

            Files.writeString(
                fixture.source(),
                "package example; class Reloadable { missing",
                StandardCharsets.UTF_8);
            final ReloadOutcome compileFailure = engine.reloadNow(List.of(fixture.source()));

            assertFalse(compileFailure.applied());
            assertTrue(compileFailure.detail().contains("Compilation failed"), compileFailure::detail);
            assertEquals(2, fixture.listener().decisions.size());
            assertFreshNonEnhancedDecision(fixture.listener().decisions.get(1), false);

            final Path sourceRoot = fixture.source().getParent().getParent();
            engine.handleWatchBatch(new WatchBatch(
                List.of(new WatchedFile(sourceRoot, WatchEventKind.MODIFIED, java.time.Instant.now())),
                java.time.Instant.now()));

            // Overflow reconciliation compiles the still-malformed source, so no rebuild may be reported.
            assertEquals(1, rebuilds.get());
            assertEquals(3, fixture.listener().decisions.size());
            assertFreshNonEnhancedDecision(fixture.listener().decisions.get(2), false);
        }
    }

    @Test
    void capabilityFalseDoesNotInvokeEnhancedPolicy() throws Exception {
        final AtomicInteger policyCalls = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";", false, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> {
                 policyCalls.incrementAndGet();
                 return true;
             })) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            engine.reloadNow(List.of(fixture.source()));

            assertEquals(0, policyCalls.get());
        }
    }

    @Test
    void explicitlyRequestedSourceEditedBeforeEngineConstructionReachesPolicyUnnormalized() throws Exception {
        final AtomicReference<EnhancedRedefinitionRequest> observed = new AtomicReference<>();
        final Fixture fixture = createFixture(
            "return \"one\";", true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final byte[] previousBytes = Files.readAllBytes(classFile);
        try (URLClassLoader loader = fixture.loader()) {
            final Class<?> loaded = Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            try (ReloadEngine engine = fixture.engineWithPolicy(request -> {
                observed.set(request);
                assertArrayEquals(previousBytes, readBytes(classFile));
                return true;
            })) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));
                assertTrue(outcome.applied(), outcome::detail);
            }

            final EnhancedRedefinitionRequest request = observed.get();
            assertEquals(ReloadTier.CONTEXT_REBUILD, request.classifiedTier());
            assertEquals(List.of(fixture.source().toAbsolutePath().normalize()), request.changedSourcePaths());
            assertThrows(UnsupportedOperationException.class,
                () -> request.changedSourcePaths().add(Path.of("other")));
            assertEquals(1, request.classChanges().size());
            final EnhancedRedefinitionRequest.ClassChange change = request.classChanges().getFirst();
            assertEquals("example.Reloadable", change.binaryName());
            assertEquals(fixture.source().toAbsolutePath().normalize(), change.owningSource());
            assertTrue(change.topLevel());
            assertEquals(Optional.of(loaded), change.loadedClass());
            assertEquals(ClassShapeReader.read(previousBytes), change.previousShape());
            assertEquals(ShapeComparator.compare(change.previousShape(), change.currentShape()), change.delta());
            assertTrue(change.delta().structural());
            assertThrows(UnsupportedOperationException.class, () -> request.classChanges().clear());
        }
    }

    @Test
    void preconstructionServiceAndCallerEditsWithOldPublishedClassesFailClosedBeforeMutation() throws Exception {
        final Path root = temporaryDirectory.resolve("stale-startup-src");
        final Path service = root.resolve("example/Service.java");
        final Path caller = root.resolve("example/Caller.java");
        final Path output = temporaryDirectory.resolve("stale-startup-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service, "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example; public class Caller { public int call(Service service) { return service.value(); } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, caller), output).success());
        }
        final Map<Path, byte[]> published = snapshotClassOutput(output);
        Files.writeString(service,
            "package example; public class Service { public String value() { return \"new\"; } }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example; public class Caller { public String call(Service service) { return service.value(); } }",
            StandardCharsets.UTF_8);
        final AtomicInteger mutations = new AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final Class<?> loadedCaller = Class.forName("example.Caller", true, loader);
            try (ReloadEngine engine = new ReloadEngine(
                engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> true),
                new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true, replacements -> {
                    mutations.incrementAndGet();
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, (name, targetLoader) -> switch (name) {
                    case "example.Service" -> Optional.of(loadedService);
                    case "example.Caller" -> Optional.of(loadedCaller);
                    default -> Optional.empty();
                })) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(service));

                assertFalse(outcome.applied());
                assertEquals(0, mutations.get());
                assertClassOutputEquals(published, output);
            }
        }
    }

    @Test
    void preservedGroovySourceTimestampCannotMakeStalePublishedBaselineTrusted() throws Exception {
        final Path root = temporaryDirectory.resolve("stale-groovy-startup-src");
        final Path service = root.resolve("example/Service.java");
        final Path caller = root.resolve("example/Caller.groovy");
        final Path output = temporaryDirectory.resolve("stale-groovy-startup-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service, "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example\nclass Caller { Object call(Service service) { service.value() } }\n",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, caller), output, getClass().getClassLoader()).success());
        }
        final java.nio.file.attribute.FileTime timestamp = Files.getLastModifiedTime(caller);
        Files.writeString(service,
            "package example; public class Service { public String value() { return \"new\"; } }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example\nclass Caller { Object call(Service service) { service.value() } }\n",
            StandardCharsets.UTF_8);
        Files.setLastModifiedTime(caller, timestamp);
        final AtomicInteger mutations = new AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
            getClass().getClassLoader())) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final Class<?> loadedCaller = Class.forName("example.Caller", true, loader);
            try (ReloadEngine engine = new ReloadEngine(
                engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> true),
                new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true, replacements -> {
                    mutations.incrementAndGet();
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, (name, targetLoader) -> switch (name) {
                    case "example.Service" -> Optional.of(loadedService);
                    case "example.Caller" -> Optional.of(loadedCaller);
                    default -> Optional.empty();
                })) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(service));
                assertFalse(outcome.applied());
                assertEquals(0, mutations.get());
            }
        }
    }

    @Test
    void postRedefinitionSourceDeletionCannotTurnAppliedMutationIntoFailedOutcome() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";", true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final Path output = temporaryDirectory.resolve("classes");
        try (URLClassLoader loader = fixture.loader()) {
            final Class<?> loaded = Class.forName("example.Reloadable", true, loader);
            final EngineConfig config = engineConfig(
                fixture.source().getParent().getParent(), output, loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, fixture.listener(), Optional.empty(), Optional.empty(), Optional.of(changedSources -> {
                    try {
                        Files.delete(fixture.source());
                    } catch (final IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                    return PostRedefinitionOutcome.success(Duration.ZERO, "deleted source after mutation");
                }),
                () -> true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> name.equals("example.Reloadable")
                    ? Optional.of(loaded)
                    : Optional.empty())) {
                fixture.writeMethod("return \"two\"; } public int added() { return 2;");

                final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
                assertFalse(Files.exists(fixture.source()));
            }
        }
    }

    @Test
    void sourceSnapshotReadFailureAbortsBeforePublicationOrRuntimeMutation() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";", true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final Path output = temporaryDirectory.resolve("classes");
        final Path unreadableSource = fixture.source().getParent().resolve("Unreadable.java");
        Files.createDirectory(unreadableSource);
        final Map<Path, byte[]> published = snapshotClassOutput(output);
        final AtomicInteger mutations = new AtomicInteger();
        try (ReloadEngine engine = new ReloadEngine(
            engineConfig(fixture.source().getParent().getParent(), output, getClass().getClassLoader())
                .withEnhancedRedefinitionPolicy(request -> true),
            fixture.listener(), Optional.empty(), Optional.empty(), Optional.empty(),
            () -> true, replacements -> {
                mutations.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            }, ReloadEngineTest::findLoadedClass)) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(unreadableSource));

            assertFalse(outcome.applied());
            assertEquals(0, mutations.get());
            assertClassOutputEquals(published, output);
        }
    }

    @Test
    void policyReceivesEveryOutputOwnedByChangedSource() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("request-ownership-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("request-ownership-classes");
        Files.createDirectories(source.getParent());
        writeEnhancedBatchSource(source, false);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicReference<EnhancedRedefinitionRequest> observed = new AtomicReference<>();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loaded = Class.forName("example.Reloadable", true, loader);
            final EngineConfig config = engineConfig(sourceRoot, output, loader)
                .withEnhancedRedefinitionPolicy(request -> {
                    observed.set(request);
                    return false;
                });
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> name.equals("example.Reloadable")
                    ? Optional.of(loaded)
                    : Optional.empty())) {
                writeEnhancedBatchSource(source, true);

                engine.reloadNow(List.of(source));
            }

            final EnhancedRedefinitionRequest request = observed.get();
            assertEquals(List.of("example.Reloadable", "example.Reloadable$Nested", "example.Secondary"),
                request.classChanges().stream().map(EnhancedRedefinitionRequest.ClassChange::binaryName).sorted().toList());
            assertTrue(request.classChanges().stream().allMatch(
                change -> change.owningSource().equals(source.toAbsolutePath().normalize())));
            assertEquals(1, request.classChanges().stream().filter(EnhancedRedefinitionRequest.ClassChange::topLevel).count());
            assertEquals(1, request.classChanges().stream().filter(change -> change.delta().structural()).count());
            assertTrue(request.classChanges().stream()
                .filter(change -> change.delta().structural())
                .allMatch(change -> change.loadedClass().isPresent()));
            assertTrue(request.classChanges().stream()
                .filter(change -> !change.delta().structural())
                .allMatch(change -> change.loadedClass().isEmpty()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void controllerClosureAdditionCompilesSubsetWithoutWeakeningEnhancedEvidence(final boolean unownedOutput)
        throws Exception {
        final Path root = temporaryDirectory.resolve("generated-addition-src");
        final Path source = root.resolve("example/GeneratedController.groovy");
        final Path caller = root.resolve("example/Caller.groovy");
        final Path unrelated = root.resolve("example/Unrelated.groovy");
        final Path output = temporaryDirectory.resolve("generated-addition-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package example\nclass GeneratedController { String value() { 'one' } }\n");
        Files.writeString(caller, "package example\nclass Caller { String call(GeneratedController service) { service.value() } }\n");
        Files.writeString(unrelated, "package example\nclass Unrelated { String value() { 'unchanged' } }\n");
        final Path snapshot = temporaryDirectory.resolve("generated-addition-snapshot");
        CompilationProvenance.capture(List.of(root), output, snapshot);
        try (var compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source, caller, unrelated), output).success());
            if (unownedOutput) {
                final Path orphan = temporaryDirectory.resolve("Orphan.java");
                Files.writeString(orphan, "package example; public class Orphan { }");
                assertTrue(compiler.compile(List.of(orphan), output).success());
            }
        }
        CompilationProvenance.publish(List.of(root), output, snapshot);
        final Map<Path, byte[]> published = snapshotClassOutput(output);
        final AtomicReference<EnhancedRedefinitionRequest> observed = new AtomicReference<>();
        final AtomicInteger mutations = new AtomicInteger();
        try (var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> loaded = Class.forName("example.GeneratedController", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> {
                observed.set(request);
                return true;
            });
            try (var engine = new ReloadEngine(config, new RecordingListener(), Optional.empty(), Optional.empty(),
                Optional.empty(), () -> true,
                replacements -> {
                    mutations.incrementAndGet();
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                (name, targetLoader) -> name.equals(loaded.getName()) ? Optional.of(loaded) : Optional.empty())) {
                Files.writeString(source, "package example\nclass GeneratedController { String value() { 'one' }\n"
                    + "String added() { def query = { 'two' }; query() } }\n");
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                if (unownedOutput) {
                    assertFalse(outcome.applied(), outcome::detail);
                    assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                    assertEquals(null, observed.get(), "unowned published output must keep the policy gate closed");
                    assertEquals(0, mutations.get());
                    assertClassOutputEquals(published, output);
                    return;
                }
                assertTrue(outcome.detail().contains("compiled 2 of 3 sources"), outcome::detail);
                assertFalse(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                assertEquals(null, observed.get(), "subset compilation must not invent a complete enhanced family");
                assertEquals(0, mutations.get());
                assertClassOutputEquals(published, output);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void gormDataServiceFinderFamilyStillCompilesCompleteSourceUniverse(final boolean implementationClosure) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("finder-family-src"));
        final Path source = root.resolve("example/CustomerService.groovy");
        Files.createDirectories(source.getParent());
        final Path annotation = root.resolve("grails/gorm/services/Service.java");
        Files.createDirectories(annotation.getParent());
        Files.writeString(annotation, """
            package grails.gorm.services;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            public @interface Service { }
            """);
        final String original = """
            package example
            @grails.gorm.services.Service abstract class CustomerService { abstract String get() }
            @grails.gorm.services.Service class $CustomerServiceImplementation extends CustomerService {
                String get() { 'one' }
            }
            """;
        Files.writeString(source, original);
        final Path caller = Files.writeString(root.resolve("example/Caller.groovy"),
            "package example\nclass Caller { String call(CustomerService service) { service.get() } }");
        final Path unrelated = Files.writeString(root.resolve("example/Unrelated.groovy"),
            "package example\nclass Unrelated {}");
        final Path output = temporaryDirectory.resolve("finder-family-classes");
        final Path snapshot = temporaryDirectory.resolve("finder-family-snapshot");
        CompilationProvenance.capture(List.of(root), output, snapshot);
        try (var compiler = new IncrementalCompiler()) {
            final var initial = compiler.compile(List.of(source, annotation, caller, unrelated), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        CompilationProvenance.publish(List.of(root), output, snapshot);
        try (var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("example.CustomerService", true, loader);
            Class.forName("example.$CustomerServiceImplementation", true, loader);
            try (var engine = new ReloadEngine(engineConfig(root, output, loader), new RecordingListener(),
                Optional.empty(), Optional.empty(), Optional.empty(), () -> true,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO), ReloadEngineTest::findLoadedClass)) {
                Files.writeString(source, implementationClosure
                    ? original.replace("String get() { 'one' }", "String get() { def query = { 'one' }; query() }")
                    : original.replace("abstract String get()",
                    "abstract String findByName(String name); abstract String get()")
                    .replace("String get() {", "String findByName(String name) { name }; String get() {"));
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
                assertTrue(outcome.detail().contains("scope=subset-disallowed"), outcome::detail);
            }
        }
    }

    @Test
    void enhancedRefreshReceivesExactApprovalRequestAndActuallyRedefinedClasses() throws Exception {
        final var approved = new AtomicReference<EnhancedRedefinitionRequest>();
        final var notified = new AtomicReference<EnhancedRedefinitionRequest>();
        final var mutated = new AtomicReference<List<Class<?>>>();
        final var refreshed = new AtomicReference<List<Class<?>>>();
        final PostRedefinitionHandler handler = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                throw new AssertionError("Engine must supply transaction identity");
            }

            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources,
                final Optional<EnhancedRedefinitionRequest> request, final List<Class<?>> types) {
                notified.set(request.orElseThrow());
                refreshed.set(types);
                return PostRedefinitionOutcome.success(Duration.ZERO, "refreshed");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", null, null, handler, true, replacements -> {
            mutated.set(List.copyOf(replacements.keySet()));
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(request -> {
            approved.set(request);
            return true;
        })) {
            final Class<?> loaded = Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
            assertSame(approved.get(), notified.get());
            assertEquals(List.of(loaded), refreshed.get());
            assertEquals(mutated.get(), refreshed.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"rollback", "throwing-rollback", "recovery", "throwing-recovery"})
    void frameworkFenceCoversRollbackButNotForeignInvalidationRecovery(final String phase) throws Exception {
        final List<String> events = new java.util.ArrayList<>();
        final var open = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicReference<Class<?>> loaded = new AtomicReference<>();
        final AtomicInteger mutations = new AtomicInteger();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override public RedefinitionScope beforeRedefinition(final List<Path> sources) {
                assertTrue(open.compareAndSet(false, true));
                events.add("open");
                return () -> {
                    assertTrue(open.compareAndSet(true, false), "scope closes exactly once");
                    events.add("close");
                };
            }

            @Override public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                assertTrue(open.get());
                events.add("refresh");
                if (phase.contains("recovery")) {
                    com.triumphinteractive.reload.agent.DefinedClassBytes.invalidated(loaded.get());
                }
                return PostRedefinitionOutcome.failure(Duration.ZERO, "refresh rejected");
            }

            @Override public PostRedefinitionOutcome afterRollback(final List<Path> sources) {
                events.add("rollback-open=" + open.get());
                return PostRedefinitionOutcome.success(Duration.ZERO, "restored");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", sources -> {
            events.add("rebuild-open=" + open.get());
            return RebuildOutcome.success(Duration.ZERO, "recovered");
        }, null, refresh, false, replacements -> {
            events.add("redefine-open=" + open.get());
            if (mutations.incrementAndGet() == 1 && phase.startsWith("throwing")) {
                if (phase.contains("recovery")) {
                    com.triumphinteractive.reload.agent.DefinedClassBytes.invalidated(loaded.get());
                }
                throw new IllegalStateException("mutation threw");
            }
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            loaded.set(Class.forName("example.Reloadable", true, loader));
            fixture.writeMethod("return \"two\";");
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));
            assertFalse(open.get());
            assertEquals(phase.contains("recovery"), outcome.applied(), outcome::detail);
            assertEquals(phase.equals("throwing-recovery")
                ? List.of("open", "redefine-open=true", "close", "rebuild-open=false")
                : phase.equals("throwing-rollback")
                ? List.of("open", "redefine-open=true", "redefine-open=true", "close")
                : phase.contains("recovery")
                ? List.of("open", "redefine-open=true", "refresh", "close", "rebuild-open=false")
                : List.of("open", "redefine-open=true", "refresh", "redefine-open=true", "rollback-open=true", "close"),
                events);
        }
    }

    @Test
    void postMutationVetoReleasesFrameworkFenceBeforeContextReplacement() throws Exception {
        final List<String> events = new java.util.ArrayList<>();
        final var open = new java.util.concurrent.atomic.AtomicBoolean();
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override public RedefinitionScope beforeRedefinition(final List<Path> sources) {
                assertTrue(open.compareAndSet(false, true));
                events.add("open");
                return () -> {
                    assertTrue(open.compareAndSet(true, false), "scope closes exactly once");
                    events.add("close");
                };
            }

            @Override public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                assertTrue(open.get());
                events.add("refresh");
                return PostRedefinitionOutcome.success(Duration.ZERO, "refreshed");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", sources -> {
            events.add("rebuild-open=" + open.get());
            return RebuildOutcome.success(Duration.ZERO, "recovered");
        }, null, refresh, true, replacements -> {
            events.add("redefine-open=" + open.get());
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        final EnhancedRedefinitionPolicy policy = new EnhancedRedefinitionPolicy() {
            @Override public boolean allows(final EnhancedRedefinitionRequest request) {
                return true;
            }

            @Override public boolean allowsAfterRedefinition(final EnhancedRedefinitionRequest request) {
                return false;
            }
        };
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(policy)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));
            assertFalse(open.get());
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertEquals(List.of("open", "redefine-open=true", "refresh", "close", "rebuild-open=false"), events);
        }
    }

    @Test
    void generatedClosureRemovalsReachWholeBatchPolicyWithoutInventedCurrentBytes() throws Exception {
        final Path root = temporaryDirectory.resolve("generated-removal-src");
        final Path source = root.resolve("example/Generated.groovy");
        final Path output = temporaryDirectory.resolve("generated-removal-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package example\nclass Generated { String value() { "
            + "def query = { 'one' }; query() } }\n");
        try (var compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicReference<EnhancedRedefinitionRequest> observed = new AtomicReference<>();
        try (var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> loaded = Class.forName("example.Generated", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> {
                observed.set(request);
                return true;
            });
            try (var engine = new ReloadEngine(config, new RecordingListener(), Optional.empty(), Optional.empty(),
                Optional.empty(), () -> true,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> name.equals(loaded.getName()) ? Optional.of(loaded) : Optional.empty())) {
                Files.writeString(source, "package example\nclass Generated { String value() { 'one' }\n"
                    + "String added() { 'two' } }\n");
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
                assertEquals(1, observed.get().generatedOutputChanges().size());
                final var closure = observed.get().generatedOutputChanges().getFirst();
                assertEquals("groovy/lang/Closure", closure.previousShape().orElseThrow().superName());
                assertTrue(closure.currentShape().isEmpty());
            }
        }
    }

    @Test
    void deletedNonClosureOutputKeepsEnhancedPolicyClosed() throws Exception {
        final Path root = temporaryDirectory.resolve("non-closure-removal-src");
        final Path source = root.resolve("example/Generated.groovy");
        final Path output = temporaryDirectory.resolve("non-closure-removal-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package example\nclass Generated { String value() { 'one' } }\n"
            + "class Retired { }\n");
        try (var compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicInteger policyCalls = new AtomicInteger();
        try (var loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> loaded = Class.forName("example.Generated", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> {
                policyCalls.incrementAndGet();
                return true;
            });
            try (var engine = new ReloadEngine(config, new RecordingListener(), Optional.empty(), Optional.empty(),
                Optional.empty(), () -> true,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> name.equals(loaded.getName()) ? Optional.of(loaded) : Optional.empty())) {
                Files.writeString(source, "package example\nclass Generated { String value() { 'one' }\n"
                    + "String added() { 'two' } }\n");
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertFalse(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                assertEquals(0, policyCalls.get());
            }
        }
    }

    @Test
    void structuralSignatureChangeRequiresStaleCallerToCompileAndRedefinesUpdatedCallerAtomically() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("caller-safety-src");
        final Path service = sourceRoot.resolve("example/Service.java");
        final Path caller = sourceRoot.resolve("example/Caller.java");
        final Path output = temporaryDirectory.resolve("caller-safety-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service, "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example; public class Caller { public int call(Service value) { return value.value(); } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, caller), output).success());
        }
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        final AtomicInteger redefineAttempts = new AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final Class<?> loadedCaller = Class.forName("example.Caller", true, loader);
            final EngineConfig config = engineConfig(sourceRoot, output, loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true, replacements -> {
                    redefineAttempts.incrementAndGet();
                    assertEquals(java.util.Set.of(loadedService, loadedCaller), replacements.keySet());
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                (name, targetLoader) -> switch (name) {
                    case "example.Service" -> Optional.of(loadedService);
                    case "example.Caller" -> Optional.of(loadedCaller);
                    default -> Optional.empty();
                })) {
                Files.writeString(service,
                    "package example; public class Service { public String value() { return \"one\"; } }",
                    StandardCharsets.UTF_8);

                final ReloadOutcome staleCaller = engine.reloadNow(List.of(service));

                assertFalse(staleCaller.applied());
                assertTrue(staleCaller.detail().contains("Complete application compilation failed"), staleCaller::detail);
                assertEquals(0, redefineAttempts.get());
                assertClassOutputEquals(originalOutput, output);

                Files.writeString(caller,
                    "package example; public class Caller { public String call(Service value) { return value.value(); } }",
                    StandardCharsets.UTF_8);

                final ReloadOutcome updatedCaller = engine.reloadNow(List.of(service));

                assertTrue(updatedCaller.applied(), updatedCaller::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, updatedCaller.tier());
                assertEquals(1, redefineAttempts.get());
            }
        }
    }

    @Test
    void unchangedCallerWhoseConstantUseRecompilesDifferentlyJoinsAtomicRedefinition() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("constant-caller-src");
        final Path service = sourceRoot.resolve("example/Service.java");
        final Path caller = sourceRoot.resolve("example/Caller.java");
        final Path output = temporaryDirectory.resolve("constant-caller-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service,
            "package example; public class Service { public static final int VALUE = 1; }",
            StandardCharsets.UTF_8);
        Files.writeString(caller,
            "package example; public class Caller { public int call() { return Service.VALUE; } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, caller), output).success());
        }
        final AtomicReference<Map<Class<?>, byte[]>> redefined = new AtomicReference<>();
        final AtomicReference<List<Path>> refreshedSources = new AtomicReference<>();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final Class<?> loadedCaller = Class.forName("example.Caller", true, loader);
            final EngineConfig config = engineConfig(sourceRoot, output, loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(), Optional.empty(), Optional.empty(), Optional.of(changedSources -> {
                    refreshedSources.set(List.copyOf(changedSources));
                    return PostRedefinitionOutcome.success(Duration.ZERO, "refreshed callers");
                }),
                () -> true, replacements -> {
                    redefined.set(Map.copyOf(replacements));
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                (name, targetLoader) -> switch (name) {
                    case "example.Service" -> Optional.of(loadedService);
                    case "example.Caller" -> Optional.of(loadedCaller);
                    default -> Optional.empty();
                })) {
                Files.writeString(service,
                    "package example; public class Service { public static final int VALUE = 2; "
                        + "public int added() { return VALUE; } }",
                    StandardCharsets.UTF_8);

                final ReloadOutcome outcome = engine.reloadNow(List.of(service));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
                assertEquals(java.util.Set.of(loadedService, loadedCaller), redefined.get().keySet());
                assertEquals(java.util.Set.of(service.toAbsolutePath().normalize(), caller.toAbsolutePath().normalize()),
                    java.util.Set.copyOf(refreshedSources.get()));
            }
        }
    }

    @Test
    void serviceOnlyTriggerDeletesNestedClassRemovedFromDiscoveredCompanion() throws Exception {
        final Path root = temporaryDirectory.resolve("nested-companion-src");
        final Path service = root.resolve("example/Service.java");
        final Path companion = root.resolve("example/Companion.java");
        final Path output = temporaryDirectory.resolve("nested-companion-classes");
        Files.createDirectories(service.getParent());
        Files.writeString(service, "package example; public class Service { public int value() { return 1; } }",
            StandardCharsets.UTF_8);
        Files.writeString(companion, "package example; public class Companion { }", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(service, companion), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedService = Class.forName("example.Service", true, loader);
            final EngineConfig config = engineConfig(root, output, loader).withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, new RecordingListener(),
                Optional.of(changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt companions")),
                Optional.empty(), Optional.empty(),
                () -> true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> name.equals("example.Service")
                    ? Optional.of(loadedService)
                    : Optional.empty())) {
                Files.writeString(service,
                    "package example; public class Service { public int value() { return 1; } "
                        + "public int added() { return 2; } }",
                    StandardCharsets.UTF_8);
                Files.writeString(companion,
                    "package example; public class Companion { static class Nested { } }",
                    StandardCharsets.UTF_8);

                final ReloadOutcome added = engine.reloadNow(List.of(service));

                assertTrue(added.applied(), added::detail);
                assertTrue(Files.isRegularFile(output.resolve("example/Companion$Nested.class")));

                Files.writeString(companion, "package example; public class Companion { }", StandardCharsets.UTF_8);
                Files.writeString(service,
                    "package example; public class Service { public int value() { return 1; } "
                        + "public int added() { return 2; } public int addedAgain() { return 3; } }",
                    StandardCharsets.UTF_8);
                final ReloadOutcome removed = engine.reloadNow(List.of(service));

                assertTrue(removed.applied(), removed::detail);
                assertFalse(Files.exists(output.resolve("example/Companion$Nested.class")));
            }
        }
    }

    private static byte[] readBytes(final Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (final IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static boolean sameCompilerSemantics(final byte[] left, final byte[] right) throws Exception {
        final java.lang.reflect.Method method = ReloadEngine.class.getDeclaredMethod(
            "sameCompilerSemantics", byte[].class, byte[].class);
        method.setAccessible(true);
        return (boolean) method.invoke(null, left, right);
    }

    private static void compileForJava21(final List<Path> sources, final Path output) throws IOException {
        Files.createDirectories(output);
        final List<String> arguments = new ArrayList<>(List.of("--release", "21", "-d", output.toString()));
        arguments.addAll(sources.stream().map(Path::toString).toList());
        final int exitCode = javax.tools.ToolProvider.getSystemJavaCompiler()
            .run(null, null, null, arguments.toArray(String[]::new));
        assertEquals(0, exitCode);
    }

    private static byte[] withClassVersion(final byte[] bytes, final int version) {
        final byte[] versioned = bytes.clone();
        versioned[6] = (byte) (version >>> 8);
        versioned[7] = (byte) version;
        return versioned;
    }

    private static byte[] withPreviewClassVersion(final byte[] bytes, final int version) {
        final byte[] versioned = withClassVersion(bytes, version);
        versioned[4] = (byte) 0xff;
        versioned[5] = (byte) 0xff;
        return versioned;
    }

    private static byte[] withSyntheticField(final byte[] bytes, final String fieldName) {
        final ClassReader reader = new ClassReader(bytes);
        final ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitEnd() {
                visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, fieldName, "I", null, null);
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    @Test
    void structuralMethodAdditionEscalatesWhenEnhancedCapabilityIsUnavailable() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            false,
            replacements -> {
                attempts.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(0, attempts.get());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
        }
    }

    @Test
    void newlyCreatedClassAlwaysEscalatesWhenEnhancedCapabilityIsAvailable() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger policyCalls = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            true,
            replacements -> {
                attempts.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            });
        final Path newSource = fixture.source().resolveSibling("Created.java");
        Files.writeString(newSource, "package example; public class Created {}", StandardCharsets.UTF_8);
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> {
                 policyCalls.incrementAndGet();
                 return true;
             })) {
            Class.forName("example.Reloadable", true, loader);

            final ReloadOutcome outcome = engine.reloadNow(List.of(newSource));

            assertEquals(0, attempts.get());
            assertEquals(0, policyCalls.get());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
        }
    }

    @Test
    void hierarchyChangeAlwaysEscalatesWhenEnhancedCapabilityIsAvailable() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger policyCalls = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            true,
            replacements -> {
                attempts.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            });
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> {
                 policyCalls.incrementAndGet();
                 return true;
             })) {
            Class.forName("example.Reloadable", true, loader);
            Files.writeString(fixture.source(), """
                package example;
                public class Reloadable implements java.io.Serializable {
                    public String message() { return "two"; }
                }
                """, StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(0, attempts.get());
            assertEquals(0, policyCalls.get());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
        }
    }

    @Test
    void resourceOnlyAndMixedStructuralBatchesDoNotAskEnhancedPolicy() throws Exception {
        final AtomicInteger policyCalls = new AtomicInteger();
        final Path resource = temporaryDirectory.resolve("messages.properties");
        Files.writeString(resource, "message=two", StandardCharsets.UTF_8);
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changed -> EvictionOutcome.success(1, Duration.ZERO, "evicted"),
            true,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> {
                 policyCalls.incrementAndGet();
                 return true;
             })) {
            assertSame(loader, fixture.loader());
            engine.reloadNow(List.of(resource));
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            engine.reloadNow(List.of(fixture.source(), resource));

            assertEquals(0, policyCalls.get());
        }
    }

    @Test
    void failedEnhancedRedefinitionEscalatesWithoutReportingSuccess() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            true,
            replacements -> RedefinitionResult.failure("enhanced VM rejected replacement"));
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("enhanced VM rejected replacement"), outcome::detail);
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(1, fixture.listener().failedReloads.get());
        }
    }

    @Test
    void unloadedSiblingIsNotEagerlyDefinedAndLoadedClassStillReloads() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("unloaded-sibling-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("unloaded-sibling-classes");
        Files.createDirectories(source.getParent());
        writeTwoClassSource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        final byte[] previousSiblingBytes = Files.readAllBytes(output.resolve("example/Sibling.class"));
        final RecordingListener listener = new RecordingListener();
        final AtomicInteger redefinitions = new AtomicInteger();
        final AtomicReference<Map<Class<?>, byte[]>> replacements = new AtomicReference<>();
        try (TrackingClassLoader loader = new TrackingClassLoader(output, "example.Sibling")) {
            final Class<?> loadedReloadable = Class.forName("example.Reloadable", true, loader);
            final EngineConfig config = engineConfig(sourceRoot, output, loader);
            try (ReloadEngine engine = new ReloadEngine(
                config,
                listener,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                () -> false,
                changed -> {
                    redefinitions.incrementAndGet();
                    replacements.set(new LinkedHashMap<>(changed));
                    return RedefinitionResult.success(changed.size(), Duration.ZERO);
                },
                (name, targetLoader) -> name.equals("example.Reloadable")
                    ? Optional.of(loadedReloadable)
                    : Optional.empty(),
                ReloadEngine.defaultFileOperations())) {
                writeTwoClassSource(source, "two");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(1, redefinitions.get());
                assertEquals(java.util.Set.of(loadedReloadable), replacements.get().keySet());
                assertEquals(0, loader.trackedDefinitions());
                final byte[] publishedSiblingBytes = Files.readAllBytes(output.resolve("example/Sibling.class"));
                assertFalse(java.util.Arrays.equals(previousSiblingBytes, publishedSiblingBytes));
                Class.forName("example.Sibling", false, loader);
                assertEquals(1, loader.trackedDefinitions());
                assertArrayEquals(publishedSiblingBytes, loader.trackedBytes());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void foreignRedefinitionDuringPublicationRejectsPreparedPlan(final boolean unchangedCompanion) throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("foreign-src"));
        final Path source = root.resolve("Outer.java");
        final Path output = temporaryDirectory.resolve("foreign-classes");
        final String initial = "public class Outer { public static int value() { return 1; } "
            + "public static class Inner {} }";
        Files.writeString(source, initial);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> type = Class.forName("Outer", true, loader);
            final Class<?> inner = Class.forName("Outer$Inner", true, loader);
            final byte[] original = Files.readAllBytes(output.resolve("Outer.class"));
            final Class<?> foreignType = unchangedCompanion ? inner : type;
            final byte[] foreignBytes = Files.readAllBytes(output.resolve(unchangedCompanion ? "Outer$Inner.class" : "Outer.class"));
            final AtomicInteger mutations = new AtomicInteger();
            final FaultingFileOperations operations = new FaultingFileOperations();
            operations.afterPreparedMoves = 2;
            operations.afterPublication = () -> {
                try {
                    com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                        .redefineClasses(new java.lang.instrument.ClassDefinition(foreignType, foreignBytes));
                } catch (final Exception failure) { throw new IllegalStateException(failure); }
            };
            try (ReloadEngine engine = new ReloadEngine(engineConfig(root, output, loader), new RecordingListener(),
                Optional.empty(), Optional.empty(), Optional.empty(), () -> false,
                changed -> { mutations.incrementAndGet(); return RedefinitionResult.success(changed.size(), Duration.ZERO); },
                (name, target) -> Optional.ofNullable(switch (name) {
                    case "Outer" -> type;
                    case "Outer$Inner" -> inner;
                    default -> null;
                }), operations)) {
                Files.writeString(source, initial.replace("return 1", "return 2"));
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertFalse(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                assertEquals(0, mutations.get());
                assertArrayEquals(original, Files.readAllBytes(output.resolve("Outer.class")));
            }
        }
    }

    @Test
    void classLoadedDuringPublicationIsIncludedByPostPublicationRecheck() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("publication-recheck-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("publication-recheck-classes");
        Files.createDirectories(source.getParent());
        writeTwoClassSource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        try (TrackingClassLoader loader = new TrackingClassLoader(output, "example.Sibling")) {
            final Class<?> loadedReloadable = Class.forName("example.Reloadable", true, loader);
            final AtomicReference<Class<?>> loadedSibling = new AtomicReference<>();
            final AtomicReference<Map<Class<?>, byte[]>> replacements = new AtomicReference<>();
            final FaultingFileOperations fileOperations = new FaultingFileOperations();
            fileOperations.afterPreparedMoves = 2;
            fileOperations.afterPublication = () -> {
                try {
                    loadedSibling.set(Class.forName("example.Sibling", false, loader));
                } catch (final ClassNotFoundException exception) {
                    throw new IllegalStateException(exception);
                }
            };
            final EngineConfig config = engineConfig(sourceRoot, output, loader);
            try (ReloadEngine engine = new ReloadEngine(
                config,
                new RecordingListener(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                () -> false,
                changed -> {
                    replacements.set(new LinkedHashMap<>(changed));
                    return RedefinitionResult.success(changed.size(), Duration.ZERO);
                },
                (name, targetLoader) -> switch (name) {
                    case "example.Reloadable" -> Optional.of(loadedReloadable);
                    case "example.Sibling" -> Optional.ofNullable(loadedSibling.get());
                    default -> Optional.empty();
                },
                fileOperations)) {
                writeTwoClassSource(source, "two");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(java.util.Set.of(loadedReloadable, loadedSibling.get()), replacements.get().keySet());
                assertEquals(1, loader.trackedDefinitions());
            }
        }
    }

    @Test
    void unloadedStructuralSiblingCannotEnterEnhancedRedefinitionDuringPublication() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("enhanced-publication-recheck-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("enhanced-publication-recheck-classes");
        Files.createDirectories(source.getParent());
        writeStructuralSiblingSource(source, false);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        try (TrackingClassLoader loader = new TrackingClassLoader(output, "example.Sibling")) {
            final Class<?> loadedReloadable = Class.forName("example.Reloadable", true, loader);
            final AtomicReference<Class<?>> loadedSibling = new AtomicReference<>();
            final AtomicInteger policyCalls = new AtomicInteger();
            final AtomicInteger redefinitions = new AtomicInteger();
            final AtomicInteger rebuilds = new AtomicInteger();
            final FaultingFileOperations fileOperations = new FaultingFileOperations();
            fileOperations.afterPreparedMoves = 2;
            fileOperations.afterPublication = () -> {
                try {
                    loadedSibling.set(Class.forName("example.Sibling", false, loader));
                } catch (final ClassNotFoundException exception) {
                    throw new IllegalStateException(exception);
                }
            };
            final EngineConfig config = engineConfig(sourceRoot, output, loader)
                .withEnhancedRedefinitionPolicy(request -> {
                    policyCalls.incrementAndGet();
                    return true;
                });
            try (ReloadEngine engine = new ReloadEngine(
                config,
                new RecordingListener(),
                Optional.of(changedSources -> {
                    rebuilds.incrementAndGet();
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt with published output");
                }),
                Optional.empty(),
                Optional.empty(),
                () -> true,
                changed -> {
                    redefinitions.incrementAndGet();
                    return RedefinitionResult.success(changed.size(), Duration.ZERO);
                },
                (name, targetLoader) -> switch (name) {
                    case "example.Reloadable" -> Optional.of(loadedReloadable);
                    case "example.Sibling" -> Optional.ofNullable(loadedSibling.get());
                    default -> Optional.empty();
                },
                fileOperations)) {
                writeStructuralSiblingSource(source, true);

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertEquals(0, policyCalls.get());
                assertEquals(0, redefinitions.get());
                assertEquals(1, rebuilds.get());
                assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
                assertTrue(outcome.applied(), outcome::detail);
                assertTrue(loadedSibling.get() != null, "context rebuild must observe published output");
                assertEquals(1, loader.trackedDefinitions());
            }
        }
    }

    @Test
    void throwingPostPublicationLoadedClassLookupRestoresExactOutput() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("throwing-recheck-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("throwing-recheck-classes");
        Files.createDirectories(source.getParent());
        writeTwoClassSource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        final RecordingListener listener = new RecordingListener();
        final AtomicInteger siblingLookups = new AtomicInteger();
        try (TrackingClassLoader loader = new TrackingClassLoader(output, "example.Sibling")) {
            final Class<?> loadedReloadable = Class.forName("example.Reloadable", true, loader);
            final EngineConfig config = engineConfig(sourceRoot, output, loader);
            try (ReloadEngine engine = new ReloadEngine(
                config,
                listener,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                () -> false,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> {
                    if (name.equals("example.Reloadable")) {
                        return Optional.of(loadedReloadable);
                    }
                    if (name.equals("example.Sibling") && siblingLookups.incrementAndGet() > 1) {
                        throw new IllegalStateException("injected loaded-class lookup exception");
                    }
                    return Optional.empty();
                },
                ReloadEngine.defaultFileOperations())) {
                writeTwoClassSource(source, "two");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertFalse(outcome.applied());
                assertClassOutputEquals(originalOutput, output);
                assertEquals(0, listener.completedReloads.get());
                assertEquals(1, listener.failedReloads.get());
                assertEquals(0, loader.trackedDefinitions());
            }
        }
    }

    @Test
    void failedRedefinitionLeavesLiveClassOutputUnchanged() throws Exception {
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final AtomicInteger publicationObservations = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            false,
            replacements -> {
                try {
                    assertArrayEquals(
                        replacements.values().iterator().next(),
                        Files.readAllBytes(classFile),
                        "staged bytes must be published before redefinition");
                    publicationObservations.incrementAndGet();
                    return RedefinitionResult.failure("replacement rejected");
                } catch (final IOException exception) {
                    throw new java.io.UncheckedIOException(exception);
                }
            });
        final byte[] originalBytes = Files.readAllBytes(classFile);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertFalse(outcome.applied());
            assertArrayEquals(originalBytes, Files.readAllBytes(classFile));
            assertEquals(1, publicationObservations.get());
        }
    }

    @Test
    void internalErrorFromRedefineClassesIsAFailedReloadThatRestoresClassOutput() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean reject = new java.util.concurrent.atomic.AtomicBoolean(true);
        final java.lang.instrument.Instrumentation instrumentation = (java.lang.instrument.Instrumentation)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {java.lang.instrument.Instrumentation.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("isModifiableClass")) {
                        return true;
                    }
                    if (method.getName().equals("redefineClasses")) {
                        attempts.incrementAndGet();
                        if (reject.get()) {
                            throw new InternalError("class redefinition failed: JVMTI error 113");
                        }
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        final Fixture fixture = createFixture(
            "return \"one\";",
            false,
            new com.triumphinteractive.reload.agent.RedefinitionService(() -> Optional.of(instrumentation))::redefine);
        final Path output = temporaryDirectory.resolve("classes");
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertFalse(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.detail().contains("internal JVMTI error"), outcome::detail);
            assertTrue(outcome.detail().contains("JVMTI error 113"), outcome::detail);
            assertEquals(1, attempts.get(), "a rejected request installed nothing, so there is nothing to restore");
            assertClassOutputEquals(originalOutput, output);
            // The listener is told, so the edit is not silently lost.
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(1, fixture.listener().failedReloads.get());
            final com.triumphinteractive.reload.core.ReloadDecision decision = fixture.listener().decisions.getLast();
            assertFalse(decision.applied());
            assertTrue(decision.detail().contains("JVMTI error 113"), decision::detail);

            // The engine keeps working: the same edit applies once the JVM accepts it.
            reject.set(false);
            final ReloadOutcome retried = engine.reloadNow(List.of(fixture.source()));
            assertTrue(retried.applied(), retried::detail);
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void thrownRedefinerRestoresOutputAndMarksUnrecoverableWhenCompensationAlsoThrows() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            false,
            replacements -> {
                throw new IllegalStateException("injected redefiner exception");
            });
        final Path output = temporaryDirectory.resolve("classes");
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));

            assertTrue(failure.getMessage().contains("Runtime class restoration failed"), failure::getMessage);
            assertClassOutputEquals(originalOutput, output);
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(1, fixture.listener().failedReloads.get());
        }
    }

    @Test
    void failedContextRebuildRestoresLiveClassOutput() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("rollback-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("rollback-classes");
        Files.createDirectories(source.getParent());
        writeRollbackSource(source, "one", "Removed");
        final AtomicInteger rebuilds = new AtomicInteger();
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new RecordingListener(),
            changedSources -> rebuilds.getAndIncrement() == 0
                ? RebuildOutcome.success(Duration.ZERO, "seeded")
                : RebuildOutcome.failure(Duration.ZERO, "replacement failed"))) {
            assertTrue(engine.reloadNow(List.of(source)).applied());
            final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
            writeRollbackSource(source, "two", "Created");

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied());
            assertClassOutputEquals(originalOutput, output);
        }
    }

    @Test
    void unsuccessfulLegacyContextHandlerRestoresExactPublishedOutput() throws Exception {
        final LegacyContextFixture fixture = legacyContextFixture(changedSources ->
            RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertFalse(outcome.applied());
            assertClassOutputEquals(fixture.originalOutput(), fixture.output());
        }
    }

    @Test
    void throwingLegacyContextHandlerRestoresExactPublishedOutput() throws Exception {
        final LegacyContextFixture fixture = legacyContextFixture(changedSources -> {
            throw new IllegalStateException("replacement exploded");
        });
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("replacement exploded"), outcome::detail);
            assertClassOutputEquals(fixture.originalOutput(), fixture.output());
        }
    }

    @Test
    void successfulLegacyContextHandlerCommitsPublishedOutput() throws Exception {
        final LegacyContextFixture fixture = legacyContextFixture(changedSources ->
            RebuildOutcome.success(Duration.ZERO, "replacement active"));
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertFalse(java.util.Arrays.equals(
                fixture.originalOutput().get(Path.of("example/Reloadable.class")),
                Files.readAllBytes(fixture.output().resolve("example/Reloadable.class"))));
            assertTrue(Files.exists(fixture.output().resolve("example/Reloadable$Created.class")));
            assertFalse(Files.exists(fixture.output().resolve("example/Reloadable$Removed.class")));
        }
    }

    @Test
    void consecutiveSuccessfulContextRebuildsCommitExactOwnershipWithoutDuplicatePublication() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("consecutive-context-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("consecutive-context-classes");
        Files.createDirectories(source.getParent());
        writeRollbackSource(source, "one", "Old");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        final ContextRebuildHandler handler = changedSources -> {
            final int rebuild = rebuilds.incrementAndGet();
            assertFalse(Files.exists(output.resolve("example/Reloadable$Old.class")));
            if (rebuild == 1) {
                assertTrue(Files.exists(output.resolve("example/Reloadable$New.class")));
            } else {
                assertFalse(Files.exists(output.resolve("example/Reloadable$New.class")));
            }
            return RebuildOutcome.success(Duration.ZERO, "replacement active");
        };
        try (ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()),
            new RecordingListener(), handler, fileOperations)) {
            writeRollbackSource(source, "two", "New");

            final ReloadOutcome first = engine.reloadNow(List.of(source));

            assertTrue(first.applied(), first::detail);
            assertFalse(Files.exists(output.resolve("example/Reloadable$Old.class")));
            assertTrue(Files.exists(output.resolve("example/Reloadable$New.class")));

            Files.writeString(source, """
                package example;
                public class Reloadable {
                    public String message() { return "three"; }
                }
                """, StandardCharsets.UTF_8);

            final ReloadOutcome second = engine.reloadNow(List.of(source));

            assertTrue(second.applied(), second::detail);
            assertFalse(Files.exists(output.resolve("example/Reloadable$Old.class")));
            assertFalse(Files.exists(output.resolve("example/Reloadable$New.class")));
            assertEquals(2, rebuilds.get());
            assertEquals(3, fileOperations.preparedMoves,
                "each current class output must be published exactly once per rebuild");
        }
    }

    @Test
    void legacyContextRollbackFailureTerminalizesEngineAndRejectsFutureReloads() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("legacy-rollback-failure-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("legacy-rollback-failure-classes");
        Files.createDirectories(source.getParent());
        writeRollbackSource(source, "one", "Removed");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failPublishedBackupRestore = true;
        writeRollbackSource(source, "two", "Created");
        try (ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()),
            new RecordingListener(),
            changedSources -> RebuildOutcome.failure(Duration.ZERO, "replacement failed"),
            fileOperations)) {
            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(source)));

            assertTrue(failure.getMessage().contains("live output may be inconsistent"), failure::getMessage);
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, () -> engine.reloadNow(List.of(source)));
        }
    }

    @Test
    void rejectedReplacementRestoresLiveBytesBeforeRecovery() throws Exception {
        final AtomicReference<Object> existing = new AtomicReference<>();
        final AtomicReference<String> duringReplacement = new AtomicReference<>();
        final AtomicReference<String> duringRecovery = new AtomicReference<>();
        final AtomicReference<String> duringRollback = new AtomicReference<>();
        final AtomicInteger rollbacks = new AtomicInteger();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                duringReplacement.set(message(existing.get()));
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "candidate failed after closing serving context"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                duringRecovery.set(message(existing.get()));
                return RebuildOutcome.success(Duration.ZERO, "old context recovered");
            }
        };
        final PostRedefinitionHandler refresh = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                return PostRedefinitionOutcome.contextRebuild(Duration.ZERO, "stale instance");
            }

            @Override
            public PostRedefinitionOutcome afterRollback(final List<Path> sources) {
                rollbacks.incrementAndGet();
                duringRollback.set(message(existing.get()));
                return PostRedefinitionOutcome.success(Duration.ZERO, "framework matches restored bytes");
            }
        };
        final Fixture fixture = createFixture("return \"old\";", handler, null, refresh, false, replacements -> {
            try {
                com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                    .redefineClasses(replacements.entrySet().stream()
                        .map(entry -> new java.lang.instrument.ClassDefinition(entry.getKey(), entry.getValue()))
                        .toArray(java.lang.instrument.ClassDefinition[]::new));
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
            return RedefinitionResult.success(replacements.size(), Duration.ZERO);
        });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> type = Class.forName("example.Reloadable", true, loader);
            final Object instance = type.getDeclaredConstructor().newInstance();
            existing.set(instance);
            assertEquals("old", type.getMethod("message").invoke(instance));
            fixture.writeMethod("return \"new\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals("new", duringReplacement.get(), outcome::detail);
            assertEquals("old", duringRecovery.get(),
                () -> "recovery ran against the rejected method body: " + outcome.detail());
            assertEquals(1, rollbacks.get(), outcome::detail);
            assertEquals("old", duringRollback.get(),
                () -> "framework reconciliation ran before live bytes were restored: " + outcome.detail());
            assertFalse(outcome.applied(), outcome::detail);
            assertFalse(outcome.detail().contains("unrecoverable"), outcome::detail);
            assertEquals("old", type.getMethod("message").invoke(instance));
            fixture.writeMethod("return \"again\";");
            final ReloadOutcome again = engine.reloadNow(List.of(fixture.source()));
            assertFalse(again.detail().contains("unrecoverable"), again::detail);
            assertFalse(again.applied(), again::detail);
        }
    }

    @Test
    void rejectedTransactionalRecoveryWithoutRedefinitionStaysUsable() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("no-redefine-transaction-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("no-redefine-transaction-classes");
        Files.createDirectories(source.getParent());
        writeSource(source, "return \"one\";");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicInteger redefines = new AtomicInteger();
        final AtomicInteger recoveries = new AtomicInteger();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "replacement rejected"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                recoveries.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "nothing to restore");
            }
        };
        final PostRedefinitionHandler post = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                throw new AssertionError("no class was redefined");
            }

            @Override
            public PostRedefinitionOutcome afterPublication(final List<Path> sources) {
                return PostRedefinitionOutcome.contextRebuild(Duration.ZERO,
                    "published bytes need a context rebuild");
            }

            @Override
            public PostRedefinitionOutcome afterRollback(final List<Path> sources) {
                return PostRedefinitionOutcome.success(Duration.ZERO, "no classes to reconcile");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
             ReloadEngine engine = new ReloadEngine(engineConfig(sourceRoot, output, loader), new RecordingListener(),
                 Optional.of(handler),
                 Optional.of(resources -> EvictionOutcome.success(0, Duration.ZERO, "unused")),
                 Optional.of(post), () -> false,
                 replacements -> {
                     redefines.incrementAndGet();
                     throw new AssertionError("unloaded class must not be redefined");
                 },
                 (name, targetLoader) -> Optional.empty())) {
            writeSource(source, "return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertEquals(0, redefines.get(), outcome::detail);
            assertEquals(1, recoveries.get(), outcome::detail);
            assertFalse(outcome.applied(), outcome::detail);
            assertFalse(outcome.detail().contains("unrecoverable"), outcome::detail);
            final ReloadOutcome again = engine.reloadNow(List.of(source));
            assertFalse(again.applied(), again::detail);
            assertFalse(again.detail().contains("unrecoverable"), again::detail);
            assertEquals(0, redefines.get(), again::detail);
            assertEquals(2, recoveries.get(), again::detail);
        }
    }

    private static String message(final Object instance) {
        try {
            return (String) instance.getClass().getMethod("message").invoke(instance);
        } catch (final ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    void transactionalContextRecoveryRunsAfterExactOutputRollbackAndLeavesEngineUsable() throws Exception {
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final List<String> phases = new ArrayList<>();
        final AtomicReference<byte[]> oldBytes = new AtomicReference<>();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                phases.add("replacement");
                assertFalse(java.util.Arrays.equals(oldBytes.get(), readBytes(classFile)));
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                phases.add("recovery");
                assertArrayEquals(oldBytes.get(), readBytes(classFile));
                return RebuildOutcome.success(Duration.ZERO, "old context active");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", handler);
        oldBytes.set(Files.readAllBytes(classFile));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            assertSame(loader, fixture.loader());
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome recovered = engine.reloadNow(List.of(fixture.source()));

            assertFalse(recovered.applied());
            assertEquals(ReloadTier.CONTEXT_REBUILD, recovered.tier());
            assertEquals(List.of("replacement", "recovery"), phases);
            assertArrayEquals(oldBytes.get(), Files.readAllBytes(classFile));
            fixture.writeMethod("return \"three\"; } public int added() { return 3;");
            assertFalse(engine.reloadNow(List.of(fixture.source())).applied());
        }
    }

    @Test
    void completedUnsuccessfulTransactionalReplacementRestoresOutputWithoutRecovery() throws Exception {
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final AtomicInteger replacements = new AtomicInteger();
        final AtomicInteger recoveries = new AtomicInteger();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                replacements.incrementAndGet();
                return ContextReplacementOutcome.completed(
                    RebuildOutcome.failure(Duration.ZERO, "replacement did not complete"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                recoveries.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected recovery");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", handler);
        final byte[] originalBytes = Files.readAllBytes(classFile);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            assertSame(loader, fixture.loader());
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertFalse(outcome.applied());
            assertArrayEquals(originalBytes, Files.readAllBytes(classFile));
            assertEquals(0, recoveries.get());
            fixture.writeMethod("return \"three\"; } public int added() { return 3;");
            assertFalse(engine.reloadNow(List.of(fixture.source())).applied());
            assertEquals(2, replacements.get());
        }
    }

    @Test
    void escapedTransactionalReplacementFailureRestoresOutputAndTerminalizesEngine() throws Exception {
        final AtomicReference<Boolean> simulatedContextClosed = new AtomicReference<>(false);
        final AtomicInteger recoveries = new AtomicInteger();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                simulatedContextClosed.set(true);
                throw new IllegalStateException("replacement escaped after closing context");
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                recoveries.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected recovery");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", handler);
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(temporaryDirectory.resolve("classes"));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            assertSame(loader, fixture.loader());
            engine.start();
            assertTrue(engine.isRunning());
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome terminal = engine.reloadNow(List.of(fixture.source()));

            assertTrue(simulatedContextClosed.get());
            assertEquals(ReloadTier.JVM_RESTART, terminal.tier());
            assertFalse(terminal.applied());
            assertTrue(terminal.detail().contains("unknown state"), terminal::detail);
            assertClassOutputEquals(originalOutput, temporaryDirectory.resolve("classes"));
            assertEquals(0, recoveries.get());
            assertFalse(engine.isRunning());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, engine::start);
        }
    }

    @Test
    void escapedTransactionalReplacementAndRollbackFailurePreserveBothCauses() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("escaped-replacement-rollback-failure-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("escaped-replacement-rollback-failure-classes");
        Files.createDirectories(source.getParent());
        writeRollbackSource(source, "one", "Removed");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                throw new IllegalStateException("replacement escaped after mutation");
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                return RebuildOutcome.success(Duration.ZERO, "unexpected recovery");
            }
        };
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failPublishedBackupRestore = true;
        writeRollbackSource(source, "two", "Created");
        try (ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()),
            new RecordingListener(), handler, fileOperations)) {
            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(source)));

            assertTrue(failure.getMessage().contains("live output may be inconsistent"), failure::getMessage);
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("replacement escaped after mutation", failure.getSuppressed()[0].getMessage());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, () -> engine.reloadNow(List.of(source)));
        }
    }

    @Test
    void transactionalOutputRollbackFailureTerminalizesBeforeRecovery() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("transactional-rollback-failure-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("transactional-rollback-failure-classes");
        Files.createDirectories(source.getParent());
        writeRollbackSource(source, "one", "Removed");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicInteger recoveries = new AtomicInteger();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                recoveries.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected recovery");
            }
        };
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failPublishedBackupRestore = true;
        writeRollbackSource(source, "two", "Created");
        try (ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()),
            new RecordingListener(), handler, fileOperations)) {
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(source)));
            assertEquals(0, recoveries.get());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, () -> engine.reloadNow(List.of(source)));
        }
    }

    @Test
    void failedContextOutcomeDoesNotCommitChangedClassOwnership() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final LegacyContextFixture fixture = legacyContextFixture(changedSources ->
            rebuilds.getAndIncrement() == 0
                ? RebuildOutcome.failure(Duration.ZERO, "replacement failed")
                : RebuildOutcome.success(Duration.ZERO, "replacement active"));
        try (ReloadEngine engine = fixture.engine()) {
            assertFalse(engine.reloadNow(List.of(fixture.source())).applied());
            writeRollbackSource(fixture.source(), "three", "Third");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertFalse(Files.exists(fixture.output().resolve("example/Reloadable$Removed.class")));
            assertFalse(Files.exists(fixture.output().resolve("example/Reloadable$Created.class")));
            assertTrue(Files.exists(fixture.output().resolve("example/Reloadable$Third.class")));
        }
    }

    @Test
    void failedTransactionalRecoveryRequiresRestartAndRejectsFutureReloads() throws Exception {
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                return RebuildOutcome.failure(Duration.ZERO, "recovery failed");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", handler);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            assertSame(loader, fixture.loader());
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome terminal = engine.reloadNow(List.of(fixture.source()));

            assertEquals(ReloadTier.JVM_RESTART, terminal.tier());
            assertFalse(terminal.applied());
            assertTrue(terminal.detail().contains("JVM restart required"), terminal::detail);
            assertFalse(engine.isRunning());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
        }
    }

    @Test
    void stagingCleanupFailureAbortsBeforeLiveMutationAndEmitsOneTerminalNotification() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("cleanup-src");
        final Path source = sourceRoot.resolve("example/NewType.java");
        final Path output = temporaryDirectory.resolve("cleanup-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package example; class NewType {}", StandardCharsets.UTF_8);
        final RecordingListener listener = new RecordingListener();
        final AtomicInteger rebuilds = new AtomicInteger();
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failStagingCleanup = true;
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        try (ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()),
            listener,
            changedSources -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected");
            },
            fileOperations)) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied());
            assertClassOutputEquals(originalOutput, output);
            assertEquals(0, rebuilds.get());
            assertEquals(0, listener.completedReloads.get());
            assertEquals(1, listener.failedReloads.get());
        }
    }

    @Test
    void publicationFailurePartwayThroughBatchRestoresEntireClassOutput() throws Exception {
        final PublicationFixture fixture = publicationFixture("publication-safe");
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(fixture.output());
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.preparedMoveFailure = 2;
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "unexpected"),
            fileOperations)) {
            fixture.writeStructuralChange();

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertFalse(outcome.applied());
            assertClassOutputEquals(originalOutput, fixture.output());
        }
    }

    @Test
    void failedPublicationRollbackMarksEngineUnrecoverableAndPropagatesExplicitError() throws Exception {
        final PublicationFixture fixture = publicationFixture("publication-fatal");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.preparedMoveFailure = 2;
        fileOperations.failBackupRestore = true;
        final RecordingListener listener = new RecordingListener();
        final AtomicInteger rebuilds = new AtomicInteger();
        final ReloadEngine engine = testEngine(
            fixture.config(),
            listener,
            changedSources -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected");
            },
            fileOperations);
        try {
            engine.start();
            fixture.writeStructuralChange();

            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));

            assertTrue(failure.getMessage().contains("live output may be inconsistent"), failure::getMessage);
            assertFalse(engine.isRunning(), "terminalization must stop the watcher");
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, engine::start);
            final Path sourceRoot = fixture.source().getParent().getParent();
            engine.handleWatchBatch(new WatchBatch(
                List.of(new WatchedFile(sourceRoot, WatchEventKind.MODIFIED, java.time.Instant.now())),
                java.time.Instant.now()));
            assertEquals(0, rebuilds.get(), "terminal full rebuild batch must not invoke its handler");
            final ReloadEngine.UnrecoverableOutputException repeated = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
            assertTrue(repeated.getMessage().contains("unrecoverable"), repeated::getMessage);
            assertEquals(0, listener.completedReloads.get());
            assertEquals(2, listener.failedReloads.get());
        } finally {
            engine.close();
            engine.close();
        }
    }

    @Test
    void uncheckedRollbackFailureMarksEngineUnrecoverableAndPreservesPostPublicationFailure() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("unchecked-rollback-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("unchecked-rollback-classes");
        Files.createDirectories(source.getParent());
        writeTwoClassSource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failBackupRestoreWithSecurityException = true;
        final RecordingListener listener = new RecordingListener();
        final AtomicInteger siblingLookups = new AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(
            new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> reloadable = Class.forName("example.Reloadable", true, loader);
            try (ReloadEngine engine = new ReloadEngine(
            engineConfig(sourceRoot, output, loader),
            listener,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            () -> false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
            (name, targetLoader) -> {
                if (name.equals("example.Reloadable")) {
                    return Optional.of(reloadable);
                }
                if (name.equals("example.Sibling") && siblingLookups.incrementAndGet() > 1) {
                    throw new IllegalStateException("injected post-publication lookup failure");
                }
                return Optional.empty();
            },
            fileOperations)) {
            writeTwoClassSource(source, "two");

            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(source)));

            assertTrue(failure.getMessage().contains("live output may be inconsistent"), failure::getMessage);
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("injected post-publication lookup failure", failure.getSuppressed()[0].getMessage());
            assertEquals(0, listener.completedReloads.get());
            assertEquals(1, listener.failedReloads.get());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(source)));
            }
        }
    }

    @Test
    void commitCleanupFailureKeepsTheReloadAndLeavesNoClassNamedTransactionArtifacts() throws Exception {
        final PublicationFixture fixture = publicationFixture("commit-cleanup-fatal");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failBackupCleanup = true;
        assertCommitSurvivesCleanupFailure(fixture, fileOperations);
    }

    @Test
    void uncheckedCommitCleanupFailureKeepsTheReloadToo() throws Exception {
        final PublicationFixture fixture = publicationFixture("commit-cleanup-security-fatal");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.failBackupCleanupWithSecurityException = true;
        assertCommitSurvivesCleanupFailure(fixture, fileOperations);
    }

    private static void assertCommitSurvivesCleanupFailure(
        final PublicationFixture fixture,
        final FaultingFileOperations fileOperations
    ) throws Exception {
        final RecordingListener listener = new RecordingListener();
        final AtomicInteger rebuilds = new AtomicInteger();
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            listener,
            changedSources -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            },
            fileOperations);
             WarningCapture warnings = new WarningCapture(ReloadEngine.class)) {
            fixture.writeStructuralChange();

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(1, warnings.count("Unable to remove a class-publication backup"),
                "a leftover backup must be reported once");
            final List<Path> classArtifacts = classNamedTransactionArtifacts(fixture.output());
            assertTrue(classArtifacts.isEmpty(), classArtifacts::toString);
            assertEquals(1, listener.completedReloads.get());
            assertEquals(0, listener.failedReloads.get());

            fileOperations.failBackupCleanup = false;
            fileOperations.failBackupCleanupWithSecurityException = false;
            Files.writeString(fixture.source(), publicationSource(false), StandardCharsets.UTF_8);
            final ReloadOutcome next = engine.reloadNow(List.of(fixture.source()));
            assertTrue(next.applied(), next::detail);
            assertEquals(2, rebuilds.get(), "the engine must stay usable");
        }
    }

    @Test
    void fatalCommitCleanupFailureStopsTheEngineWithoutRollingBackTheCommittedOutput() throws Exception {
        final PublicationFixture fixture = publicationFixture("commit-cleanup-oom");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        final OutOfMemoryError fatal = new OutOfMemoryError("injected");
        fileOperations.fatalBackupCleanup = fatal;
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"),
            fileOperations)) {
            final byte[] before = Files.readAllBytes(fixture.output().resolve("example/Reloadable.class"));
            fixture.writeStructuralChange();

            assertSame(fatal, assertThrows(OutOfMemoryError.class,
                () -> engine.reloadNow(List.of(fixture.source()))));

            assertFalse(Arrays.equals(before,
                Files.readAllBytes(fixture.output().resolve("example/Reloadable.class"))));
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
        }
    }

    @Test
    void classPublicationWaitsForATransientLock() throws Exception {
        final PublicationFixture fixture = publicationFixture("transient-lock");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.lockedMoves = 2;
        fileOperations.lockedBackupDeletions = 2;
        final RecordingListener listener = new RecordingListener();
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            listener,
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"),
            fileOperations);
             WarningCapture warnings = new WarningCapture(ReloadEngine.class)) {
            fixture.writeStructuralChange();

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(0, fileOperations.lockedMoves, "every injected lock must have been hit");
            assertEquals(0, fileOperations.lockedBackupDeletions);
            assertEquals(0, warnings.count("Unable to remove a class-publication backup"));
            try (Stream<Path> files = Files.walk(fixture.output())) {
                assertEquals(List.of(), files.filter(path -> path.toString().endsWith(".artifact")).toList());
            }
        }
    }

    @Test
    void aLockThatStaysRollsTheClassPublicationBack() throws Exception {
        final PublicationFixture fixture = publicationFixture("permanent-lock");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.lockedPreparedMoves = Integer.MAX_VALUE;
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"),
            fileOperations)) {
            final byte[] before = Files.readAllBytes(fixture.output().resolve("example/Reloadable.class"));
            fixture.writeStructuralChange();

            assertFalse(engine.reloadNow(List.of(fixture.source())).applied());
            assertArrayEquals(before, Files.readAllBytes(fixture.output().resolve("example/Reloadable.class")));

            fileOperations.lockedPreparedMoves = 0;
            assertTrue(engine.reloadNow(List.of(fixture.source())).applied());
        }
    }

    @Test
    void mixedBatchCompilationFailureLeavesLiveClassOutputUnchanged() throws Exception {
        final Fixture fixture = createFixture("return \"one\";");
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final byte[] originalBytes = Files.readAllBytes(classFile);
        final Path brokenSource = fixture.source().resolveSibling("Broken.java");
        Files.writeString(brokenSource, "package example; class Broken { missing }", StandardCharsets.UTF_8);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source(), brokenSource));

            assertFalse(outcome.applied());
            assertArrayEquals(originalBytes, Files.readAllBytes(classFile));
            assertFalse(Files.exists(temporaryDirectory.resolve("classes/example/Broken.class")));
        }
    }

    @Test
    void successfulInPlaceReloadCommitsStagedClassBytes() throws Exception {
        final Map<Class<?>, byte[]> replacements = new java.util.concurrent.ConcurrentHashMap<>();
        final Fixture fixture = createFixture(
            "return \"one\";",
            false,
            changed -> {
                replacements.putAll(changed);
                return RedefinitionResult.success(changed.size(), Duration.ZERO);
            });
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> reloadable = Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertArrayEquals(replacements.get(reloadable), Files.readAllBytes(classFile));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"framework", "resource", "reconciliation-throws"})
    void unreconciledPluginStateAfterBodyRollbackTerminalizesEngine(final String phase) throws Exception {
        final AtomicInteger redefinitions = new AtomicInteger();
        final AtomicReference<String> pluginState = new AtomicReference<>("one");
        final PostRedefinitionHandler handler = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                pluginState.set("two");
                if (phase.equals("resource")) {
                    return PostRedefinitionOutcome.success(Duration.ZERO, "plugin cached two");
                }
                return PostRedefinitionOutcome.failure(Duration.ZERO, "plugin rejected two after caching it");
            }

            @Override
            public PostRedefinitionOutcome afterRollback(final List<Path> sources) {
                if (phase.equals("reconciliation-throws")) {
                    throw new IllegalStateException("plugin rollback callback failed");
                }
                return PostRedefinitionOutcome.failure(Duration.ZERO, "plugin remains at rejected generation");
            }
        };
        final Fixture fixture = createFixture("return \"one\";", null,
            resources -> EvictionOutcome.failure(0, Duration.ZERO, "resource cache rejected two"), handler, false,
            replacements -> {
                redefinitions.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            });
        final Path classFile = temporaryDirectory.resolve("classes/example/Reloadable.class");
        final Path resource = temporaryDirectory.resolve("src/asset.css");
        Files.writeString(resource, "two");
        final byte[] previous = Files.readAllBytes(classFile);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(phase.equals("resource")
                ? List.of(fixture.source(), resource) : List.of(fixture.source()));

            assertFalse(outcome.applied());
            assertEquals(2, redefinitions.get(), "body-only class rollback must still run");
            assertArrayEquals(previous, Files.readAllBytes(classFile));
            assertEquals("two", pluginState.get());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertFalse(engine.isRunning());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
        }
    }

    @Test
    void rejectedContextRebuildWithoutRedefinitionDoesNotDisableLaterReloads() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("no-redefine-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("no-redefine-classes");
        Files.createDirectories(source.getParent());
        writeSource(source, "return \"one\";");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final AtomicInteger redefines = new AtomicInteger();
        final PostRedefinitionHandler handler = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                throw new AssertionError("no class was redefined");
            }

            @Override
            public PostRedefinitionOutcome afterPublication(final List<Path> sources) {
                return PostRedefinitionOutcome.contextRebuild(Duration.ZERO,
                    "published bytes need a context rebuild");
            }
        };
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
             ReloadEngine engine = new ReloadEngine(engineConfig(sourceRoot, output, loader), new RecordingListener(),
                 Optional.of(changedSources -> RebuildOutcome.failure(Duration.ZERO, "replacement rejected")),
                 Optional.of(resources -> EvictionOutcome.success(0, Duration.ZERO, "unused")),
                 Optional.of(handler), () -> false,
                 replacements -> {
                     redefines.incrementAndGet();
                     throw new AssertionError("unloaded class must not be redefined");
                 },
                 (name, targetLoader) -> Optional.empty())) {
            writeSource(source, "return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertEquals(0, redefines.get(), outcome::detail);
            assertFalse(outcome.applied(), outcome::detail);
            assertFalse(outcome.detail().contains("unrecoverable"), outcome::detail);
            final ReloadOutcome again = engine.reloadNow(List.of(source));
            assertFalse(again.detail().contains("unrecoverable"), again::detail);
            assertEquals(0, redefines.get(), again::detail);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "framework", "resource", "throws"})
    void publicationOnlyReloadNotifiesFrameworkAndReconcilesRollback(final String phase) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("publication-only-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("publication-only-classes");
        final Path classFile = output.resolve("example/Reloadable.class");
        Files.createDirectories(source.getParent());
        writeSource(source, "return \"one\";");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final byte[] previous = Files.readAllBytes(classFile);
        final AtomicInteger notifications = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final PostRedefinitionHandler handler = new PostRedefinitionHandler() {
            @Override
            public PostRedefinitionOutcome afterRedefinition(final List<Path> sources) {
                throw new AssertionError("no JVM redefinition occurred");
            }

            @Override
            public PostRedefinitionOutcome afterPublication(final List<Path> sources) {
                assertEquals(List.of(source), sources);
                try {
                    assertFalse(java.util.Arrays.equals(previous, Files.readAllBytes(classFile)));
                } catch (final IOException failure) {
                    throw new IllegalStateException(failure);
                }
                notifications.incrementAndGet();
                if (phase.equals("throws")) {
                    throw new IllegalStateException("publication callback threw after mutation");
                }
                return phase.equals("framework")
                    ? PostRedefinitionOutcome.failure(Duration.ZERO, "publication callback rejected generation")
                    : PostRedefinitionOutcome.success(Duration.ZERO, "publication delivered");
            }

            @Override
            public PostRedefinitionOutcome afterRollback(final List<Path> sources) {
                rollbacks.incrementAndGet();
                try {
                    assertArrayEquals(previous, Files.readAllBytes(classFile));
                } catch (final IOException failure) {
                    throw new IllegalStateException(failure);
                }
                return PostRedefinitionOutcome.failure(Duration.ZERO, "plugin retains published generation");
            }
        };
        final Path resource = sourceRoot.resolve("asset.css");
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
             ReloadEngine engine = new ReloadEngine(engineConfig(sourceRoot, output, loader), new RecordingListener(),
                 Optional.empty(), Optional.of(resources -> EvictionOutcome.failure(0, Duration.ZERO, "resource failure")),
                 Optional.of(handler), () -> false,
                 replacements -> { throw new AssertionError("unloaded class must not be redefined"); },
                 (name, targetLoader) -> Optional.empty())) {
            writeSource(source, "return \"two\";");
            Files.writeString(resource, "two");

            final ReloadOutcome outcome = engine.reloadNow(phase.equals("resource")
                ? List.of(source, resource) : List.of(source));

            assertEquals(1, notifications.get(), outcome::detail);
            assertEquals(phase.equals("success"), outcome.applied(), outcome::detail);
            assertEquals(phase.equals("success") ? 0 : 1, rollbacks.get());
            if (!phase.equals("success")) {
                assertEquals(ReloadTier.JVM_RESTART, outcome.tier(), outcome::detail);
                assertArrayEquals(previous, Files.readAllBytes(classFile));
                assertThrows(ReloadEngine.UnrecoverableOutputException.class, () -> engine.reloadNow(List.of(source)));
            }
        }
    }

    @Test
    void postRedefinitionFailureDowngradesReturnedOutcome() throws Exception {
        final AtomicInteger refreshes = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            null,
            changedSources -> {
                refreshes.incrementAndGet();
                return PostRedefinitionOutcome.failure(
                    Duration.ofMillis(3), "Grails refresh application unavailable");
            },
            false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ofMillis(2)));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(1, refreshes.get());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("Grails refresh application unavailable"), outcome::detail);
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(1, fixture.listener().failedReloads.get());
        }
    }

    @Test
    void enhancedPostRedefinitionFailureRequiresRestartWithoutClaimingFieldStateRollback() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            null,
            changedSources -> PostRedefinitionOutcome.failure(Duration.ZERO, "framework refresh failed"),
            true,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } private int added; public void marker() {");

            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));

            assertTrue(failure.getMessage().contains("field state cannot be restored"), failure::getMessage);
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
        }
    }

    @Test
    void rejectedEnhancedFieldReplacementRequiresJvmRestart() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            changedSources -> RebuildOutcome.failure(Duration.ZERO, "replacement rejected"),
            null,
            changedSources -> PostRedefinitionOutcome.contextRebuild(
                Duration.ZERO, "field initialization requires context replacement"),
            true,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } private int added; public void marker() {");

            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));

            assertTrue(failure.getMessage().contains("field state cannot be restored"), failure::getMessage);
            assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(fixture.source())));
        }
    }

    @Test
    void enhancedEligibleMixedBatchWithFailingResourceNeverRedefinesClasses() throws Exception {
        final Path resource = temporaryDirectory.resolve("messages.properties");
        Files.writeString(resource, "sample.greeting=changed", StandardCharsets.UTF_8);
        final List<Map<Class<?>, byte[]>> redefinitionAttempts = new ArrayList<>();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> EvictionOutcome.failure(0, Duration.ZERO, "Message-source publication failed."),
            changedSources -> PostRedefinitionOutcome.success(Duration.ZERO, "Framework state refreshed."),
            true,
            replacements -> {
                redefinitionAttempts.add(new LinkedHashMap<>(replacements));
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engineWithPolicy(request -> true)) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } private int added; public void marker() {");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source(), resource));

            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(redefinitionAttempts.isEmpty(),
                "a mixed batch must never reach enhanced redefinition, so a resource failure cannot follow it");
        }
    }

    @Test
    void deletingSourceRemovesItsCompiledClassAndRebuilds() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            changedSources -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ofMillis(4), "Replacement context is active.");
            });
        final Path compiledClass = temporaryDirectory.resolve("classes/example/Reloadable.class");
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");
            assertTrue(engine.reloadNow(List.of(fixture.source())).applied());
            assertTrue(Files.exists(compiledClass), "compiled class should exist before deletion");
            Files.delete(fixture.source());

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(1, rebuilds.get());
            assertFalse(Files.exists(compiledClass), "deleted source must not leave its compiled class behind");
        }
    }

    @Test
    void firstSeenDeletionWithPackagePathMismatchEscalatesWithoutMutatingOutput() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("unknown-owner-src");
        final Path source = sourceRoot.resolve("wrong/path/Same.java");
        final Path output = temporaryDirectory.resolve("unknown-owner-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package actual; class Same {}", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        final AtomicInteger rebuilds = new AtomicInteger();
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        Files.delete(source);
        try (ReloadEngine engine = new ReloadEngine(config, new RecordingListener(), changedSources -> {
            rebuilds.incrementAndGet();
            return RebuildOutcome.success(Duration.ZERO, "unexpected");
        })) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertEquals(0, rebuilds.get());
            assertClassOutputEquals(originalOutput, output);
        }
    }

    @Test
    void firstReloadDeletesExactClassesRemovedFromBaselineSource() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("baseline-owner-src");
        final Path source = sourceRoot.resolve("misleading/Multi.java");
        final Path output = temporaryDirectory.resolve("baseline-owner-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
            package actual;
            class First { static class Nested {} }
            class Removed { static class Nested {} }
            """, StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config, new RecordingListener(), changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"))) {
            Files.writeString(source, """
                package actual;
                class First { static class Nested {} int changed; }
                """, StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(Files.exists(output.resolve("actual/First.class")));
            assertTrue(Files.exists(output.resolve("actual/First$Nested.class")));
            assertFalse(Files.exists(output.resolve("actual/Removed.class")));
            assertFalse(Files.exists(output.resolve("actual/Removed$Nested.class")));
        }
    }

    @Test
    void unavailableBaselineForExistingSourceForcesMutationFreeRestart() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("failed-baseline-src");
        final Path source = sourceRoot.resolve("example/Multi.java");
        final Path output = temporaryDirectory.resolve("failed-baseline-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package actual; class First {} class Removed {}", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        Files.writeString(source, "package actual; class First { broken }", StandardCharsets.UTF_8);
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config, new RecordingListener(), changedSources -> RebuildOutcome.success(Duration.ZERO, "unexpected"))) {
            Files.writeString(source, "package actual; class First { int changed; }", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertClassOutputEquals(originalOutput, output);
        }
    }

    @Test
    void newSourceCannotClaimBinaryNameOwnedByUnchangedBaselineSource() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("name-conflict-src");
        final Path originalSource = sourceRoot.resolve("original/Same.java");
        final Path newSource = sourceRoot.resolve("different/Replacement.java");
        final Path output = temporaryDirectory.resolve("name-conflict-classes");
        Files.createDirectories(originalSource.getParent());
        Files.writeString(originalSource,
            "package actual; class Same { int original; }", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(originalSource), output).success());
        }
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        final AtomicInteger redefinitions = new AtomicInteger();
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new RecordingListener(),
            Optional.of(changedSources -> RebuildOutcome.success(Duration.ZERO, "unexpected")),
            Optional.empty(),
            Optional.empty(),
            () -> false,
            replacements -> {
                redefinitions.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            },
            ReloadEngineTest::findLoadedClass)) {
            Files.createDirectories(newSource.getParent());
            Files.writeString(newSource,
                "package actual; class Same { int replacement; }", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(newSource));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertEquals(0, redefinitions.get());
            assertClassOutputEquals(originalOutput, output);
        }
    }

    @Test
    void newSourceCannotClaimHistoricallyUnownedPublishedBinaryName() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("unowned-name-conflict-src");
        final Path temporarySource = sourceRoot.resolve("original/Same.java");
        final Path newSource = sourceRoot.resolve("different/Replacement.java");
        final Path output = temporaryDirectory.resolve("unowned-name-conflict-classes");
        Files.createDirectories(temporarySource.getParent());
        Files.writeString(temporarySource,
            "package actual; class Same { int published; }", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(temporarySource), output).success());
        }
        Files.delete(temporarySource);
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        final AtomicInteger redefinitions = new AtomicInteger();
        try (ReloadEngine engine = new ReloadEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()), new RecordingListener(),
            Optional.of(changedSources -> RebuildOutcome.success(Duration.ZERO, "unexpected")),
            Optional.empty(), Optional.empty(), () -> true, replacements -> {
                redefinitions.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            }, ReloadEngineTest::findLoadedClass)) {
            Files.createDirectories(newSource.getParent());
            Files.writeString(newSource,
                "package actual; class Same { int replacement; }", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(newSource));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertEquals(0, redefinitions.get());
            assertClassOutputEquals(originalOutput, output);
        }
    }

    @Test
    void sameBatchMayTransferBinaryNameAfterPreviousOwnerRelinquishesIt() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("name-transfer-src");
        final Path originalSource = sourceRoot.resolve("original/Same.java");
        final Path newSource = sourceRoot.resolve("different/Replacement.java");
        final Path output = temporaryDirectory.resolve("name-transfer-classes");
        Files.createDirectories(originalSource.getParent());
        Files.writeString(originalSource,
            "package actual; class Same { int original; }", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(originalSource), output).success());
        }
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config, new RecordingListener(), changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"))) {
            Files.writeString(originalSource,
                "package actual; class FormerOwner {}", StandardCharsets.UTF_8);
            Files.createDirectories(newSource.getParent());
            Files.writeString(newSource,
                "package actual; class Same { int replacement; }", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(originalSource, newSource));

            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(Files.exists(output.resolve("actual/Same.class")));
            assertTrue(Files.exists(output.resolve("actual/FormerOwner.class")));
        }
    }

    @Test
    void closeWaitsForActiveReloadAndRejectsFutureReloads() throws Exception {
        final CountDownLatch rebuildStarted = new CountDownLatch(1);
        final CountDownLatch allowRebuild = new CountDownLatch(1);
        final Fixture fixture = createFixture("return \"one\";", changedSources -> {
            rebuildStarted.countDown();
            try {
                assertTrue(allowRebuild.await(AWAIT_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
            } catch (final InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while controlling rebuild", exception);
            }
            return RebuildOutcome.success(Duration.ZERO, "rebuilt");
        });
        final ReloadEngine engine = fixture.engine();
        try (URLClassLoader loader = fixture.loader()) {
            assertSame(loader, fixture.loader());
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            final AtomicReference<ReloadOutcome> reloadOutcome = new AtomicReference<>();
            final Thread reloadThread = Thread.startVirtualThread(
                () -> reloadOutcome.set(engine.reloadNow(List.of(fixture.source()))));
            assertTrue(rebuildStarted.await(AWAIT_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));

            final CountDownLatch closeStarted = new CountDownLatch(1);
            final Thread closeThread = Thread.startVirtualThread(() -> {
                closeStarted.countDown();
                engine.close();
            });
            assertTrue(closeStarted.await(AWAIT_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
            Thread.sleep(100);
            assertTrue(closeThread.isAlive(), "close must wait for the active reload transaction");

            allowRebuild.countDown();
            reloadThread.join(AWAIT_TIMEOUT.toMillis());
            closeThread.join(AWAIT_TIMEOUT.toMillis());
            assertFalse(reloadThread.isAlive());
            assertFalse(closeThread.isAlive());
            assertTrue(reloadOutcome.get().applied(), reloadOutcome.get()::detail);
            assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(fixture.source())));
        } finally {
            allowRebuild.countDown();
            engine.close();
        }
    }

    @Test
    void deletingSourceRemovesEveryExactlyOwnedTopLevelAndNestedClass() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("owned-src");
        final Path source = sourceRoot.resolve("example/Multi.java");
        final Path output = temporaryDirectory.resolve("owned-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
            package example;
            class First { static class Nested {} }
            class Second {}
            """, StandardCharsets.UTF_8);
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"))) {
            assertTrue(engine.reloadNow(List.of(source)).applied());
            assertTrue(Files.exists(output.resolve("example/First.class")));
            assertTrue(Files.exists(output.resolve("example/First$Nested.class")));
            assertTrue(Files.exists(output.resolve("example/Second.class")));

            Files.delete(source);
            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertTrue(outcome.applied(), outcome::detail);
            assertFalse(Files.exists(output.resolve("example/First.class")));
            assertFalse(Files.exists(output.resolve("example/First$Nested.class")));
            assertFalse(Files.exists(output.resolve("example/Second.class")));
        }
    }

    @Test
    void deletionNeverRemovesSameNamedClassOwnedByAnotherSourcePackage() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("package-owner-src-1");
        final Path secondSourceRoot = temporaryDirectory.resolve("package-owner-src-2");
        final Path deletedSource = sourceRoot.resolve("alpha/Same.java");
        final Path retainedSource = secondSourceRoot.resolve("alpha/Same.java");
        final Path output = temporaryDirectory.resolve("package-owner-classes");
        Files.createDirectories(deletedSource.getParent());
        Files.createDirectories(retainedSource.getParent());
        Files.writeString(deletedSource, "package beta; class Same {}", StandardCharsets.UTF_8);
        Files.writeString(retainedSource, "package alpha; class Same {}", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(deletedSource, retainedSource), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        final byte[] retainedBytes = Files.readAllBytes(output.resolve("alpha/Same.class"));
        final EngineConfig config = new EngineConfig(List.of(sourceRoot, secondSourceRoot), output,
            Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"))) {
            Files.delete(deletedSource);
            final ReloadOutcome outcome = engine.reloadNow(List.of(deletedSource));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(Files.exists(output.resolve("beta/Same.class")));
            assertArrayEquals(retainedBytes, Files.readAllBytes(output.resolve("alpha/Same.class")));
        }
    }

    @Test
    void invokesHandlerForContextRebuild() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        final ContextRebuildHandler handler = changedSources -> {
            invocations.incrementAndGet();
            assertEquals(1, changedSources.size());
            return RebuildOutcome.success(Duration.ofMillis(17), "Replacement context is active.");
        };
        final Fixture fixture = createFixture("return \"one\";", handler);
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(1, invocations.get());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.applied());
            assertEquals(Duration.ofMillis(17), outcome.duration());
            assertTrue(outcome.detail().matches("Replacement context is active\\..* compiled 1 of 1 sources in \\d+ms"),
                outcome::detail);
        }
    }

    @Test
    void doesNotInvokeHandlerForInPlaceClassification() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            changedSources -> {
                invocations.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected");
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            engine.reloadNow(List.of(fixture.source()));

            assertEquals(List.of(ReloadTier.IN_PLACE), fixture.listener().classifiedTiers);
            assertEquals(0, invocations.get());
        }
    }

    @Test
    void convertsThrowingHandlerToFailedOutcome() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            changedSources -> {
                throw new IllegalStateException("cannot rebuild");
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().matches(
                "Context rebuild handler failed: cannot rebuild.* compiled 1 of 1 sources in \\d+ms"),
                outcome::detail);
        }
    }

    @Test
    void invokesResourceHandlerForResourceOnlyChangeAndSurfacesEvictedCount() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        final Path resource = temporaryDirectory.resolve("views/home.gsp");
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                invocations.incrementAndGet();
                assertEquals(List.of(resource), changedResources);
                return EvictionOutcome.success(3, Duration.ofMillis(7), "Template caches cleared.");
            });
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(resource));

            assertEquals(1, invocations.get());
            assertEquals(ReloadTier.RESOURCE, outcome.tier());
            assertTrue(outcome.applied());
            assertEquals(Duration.ofMillis(7), outcome.duration());
            assertEquals("Resource eviction handler cleared 3 framework caches: Template caches cleared.", outcome.detail());
        } finally {
            fixture.loader().close();
        }
    }

    @Test
    void mixedJavaAndResourceBatchUsesTheHighestRequiredTier() throws Exception {
        final AtomicInteger evictions = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                evictions.incrementAndGet();
                return EvictionOutcome.success(1, Duration.ZERO, "unexpected");
            });
        final Path resource = temporaryDirectory.resolve("messages.properties");
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source(), resource));

            assertEquals(List.of(ReloadTier.IN_PLACE), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.IN_PLACE, outcome.tier());
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(1, evictions.get());
        }
    }

    @Test
    void successfulInPlaceBatchAlsoAppliesItsResourceChanges() throws Exception {
        final AtomicInteger refreshes = new AtomicInteger();
        final AtomicInteger evictions = new AtomicInteger();
        final Path resource = temporaryDirectory.resolve("messages.properties");
        Files.writeString(resource, "sample.greeting=changed", StandardCharsets.UTF_8);
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                evictions.incrementAndGet();
                assertEquals(List.of(resource), changedResources);
                return EvictionOutcome.success(1, Duration.ofMillis(2), "Message-source cache cleared.");
            },
            changedSources -> {
                refreshes.incrementAndGet();
                return PostRedefinitionOutcome.success(Duration.ofMillis(3), "Framework state refreshed.");
            },
            false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ofMillis(1)));
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source(), resource));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.IN_PLACE, outcome.tier());
            assertEquals(1, refreshes.get());
            assertEquals(1, evictions.get());
            assertTrue(outcome.detail().contains("Message-source cache cleared"), outcome::detail);
        }
    }

    @Test
    void resourceFailureDowngradesOtherwiseSuccessfulInPlaceBatch() throws Exception {
        final Path resource = temporaryDirectory.resolve("messages.properties");
        Files.writeString(resource, "sample.greeting=changed", StandardCharsets.UTF_8);
        final List<Map<Class<?>, byte[]>> redefinitionAttempts = new ArrayList<>();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> EvictionOutcome.failure(
                0, Duration.ofMillis(2), "Message-source publication failed."),
            changedSources -> PostRedefinitionOutcome.success(
                Duration.ofMillis(3), "Framework state refreshed."),
            false,
            replacements -> {
                redefinitionAttempts.add(new LinkedHashMap<>(replacements));
                return RedefinitionResult.success(replacements.size(), Duration.ofMillis(1));
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            final Class<?> reloadable = Class.forName("example.Reloadable", true, loader);
            final Map<Path, byte[]> originalOutput = snapshotClassOutput(temporaryDirectory.resolve("classes"));
            final byte[] originalClass = Files.readAllBytes(
                temporaryDirectory.resolve("classes/example/Reloadable.class"));
            fixture.writeMethod("return \"two\";");

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source(), resource));

            assertFalse(outcome.applied());
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.detail().contains("Message-source publication failed"), outcome::detail);
            assertClassOutputEquals(originalOutput, temporaryDirectory.resolve("classes"));
            assertEquals(2, redefinitionAttempts.size());
            assertFalse(java.util.Arrays.equals(originalClass, redefinitionAttempts.get(0).get(reloadable)));
            assertArrayEquals(originalClass, redefinitionAttempts.get(1).get(reloadable));
        }
    }

    @Test
    void configurationResourceWithoutTransactionalMappingFailsContextRebuild() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            changedSources -> {
                rebuilds.incrementAndGet();
                assertEquals(List.of(temporaryDirectory.resolve("application.yml")), changedSources);
                return RebuildOutcome.success(Duration.ZERO, "Context rebuilt for configuration change.");
            });
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(temporaryDirectory.resolve("application.yml")));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("No transactional resource output mapping"), outcome::detail);
            assertEquals(0, rebuilds.get());
        } finally {
            fixture.loader().close();
        }
    }

    @Test
    void resourceRebuildFailureDoesNotPoisonLaterCodeReload() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("resource-poison-src"));
        final Path output = temporaryDirectory.resolve("resource-poison-classes");
        final Path typeA = root.resolve("A.java");
        final Path typeB = root.resolve("B.java");
        final Path unrelated = root.resolve("Unrelated.java");
        final Path resource = root.resolve("application.yml");
        Files.writeString(typeA, "public class A { public int value() { return 1; } }");
        Files.writeString(typeB, "public class B { public int value() { return 1; } }");
        Files.writeString(unrelated, "public class Unrelated { public int value() { return 7; } }");
        Files.writeString(resource, "sample: old", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(typeA, typeB, unrelated), output).success());
        }
        final AtomicInteger publications = new AtomicInteger();
        final TransactionalResourcePublisher publisher = changedResources -> new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() throws IOException {
                if (publications.getAndIncrement() == 0) {
                    throw new TransactionalResourcePublisher.PublicationException(
                        new IOException("resource rebuild failed"), null);
                }
            }

            @Override
            public void commit() {
            }

            @Override
            public void rollback() {
            }
        };
        try (ReloadEngine engine = new ReloadEngine(
            engineConfig(root, output, getClass().getClassLoader()),
            new RecordingListener(),
            Optional.of(changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt")),
            Optional.empty(),
            Optional.empty(),
            Optional.of(publisher),
            () -> false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
            ReloadEngineTest::findLoadedClass,
            ReloadEngine.defaultFileOperations())) {
            Files.writeString(resource, "sample: broken", StandardCharsets.UTF_8);
            final ReloadOutcome failed = engine.reloadNow(List.of(resource));
            assertFalse(failed.applied(), failed::detail);
            Files.writeString(resource, "sample: fixed", StandardCharsets.UTF_8);
            final ReloadOutcome retried = engine.reloadNow(List.of(resource));
            assertTrue(retried.applied(), retried::detail);
            Files.writeString(typeB, "public class B { public int value() { return 4; } }");
            final ReloadOutcome code = engine.reloadNow(List.of(typeB));
            assertTrue(code.applied(), code::detail);
            assertTrue(code.detail().contains("compiled 1 of 3 sources"), code::detail);
        }
    }

    @Test
    void mixedContextResourcePublicationRollbackFailureTerminalizesBeforeFrameworkReplacement() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("mixed-resource-publication-failure-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path resource = sourceRoot.resolve("application.yml");
        final Path output = temporaryDirectory.resolve("mixed-resource-publication-failure-classes");
        Files.createDirectories(source.getParent());
        writeSource(source, "return \"one\";");
        Files.writeString(resource, "sample: old", StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        writeSource(source, "return \"two\"; } public int added() { return 2;");

        assertTerminalResourcePublicationFailure(sourceRoot, output, List.of(source, resource));
    }

    @Test
    void configurationResourcePublicationRollbackFailureTerminalizesBeforeFrameworkReplacement() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("config-resource-publication-failure-src");
        final Path resource = sourceRoot.resolve("application.yml");
        final Path output = temporaryDirectory.resolve("config-resource-publication-failure-classes");
        Files.createDirectories(sourceRoot);
        Files.writeString(resource, "sample: changed", StandardCharsets.UTF_8);

        assertTerminalResourcePublicationFailure(sourceRoot, output, List.of(resource));
    }

    private void assertTerminalResourcePublicationFailure(
        final Path sourceRoot,
        final Path output,
        final List<Path> changedPaths
    ) throws Exception {
        final AtomicInteger replacements = new AtomicInteger();
        final AtomicInteger recoveries = new AtomicInteger();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                replacements.incrementAndGet();
                return ContextReplacementOutcome.completed(RebuildOutcome.success(Duration.ZERO, "unexpected"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                recoveries.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "unexpected");
            }
        };
        final IOException publicationCause = new IOException("injected partial publication failure");
        final IOException restoreCause = new IOException("injected resource restore failure");
        final TransactionalResourcePublisher publisher = changedResources -> new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() throws IOException {
                throw new TransactionalResourcePublisher.PublicationException(publicationCause, restoreCause);
            }

            @Override
            public void commit() {
            }

            @Override
            public void rollback() {
                throw new AssertionError("publisher already attempted restoration");
            }
        };
        final RecordingListener listener = new RecordingListener();
        final EngineConfig config = engineConfig(sourceRoot, output, getClass().getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            listener,
            handler,
            changedResources -> EvictionOutcome.success(0, Duration.ZERO, "unused"),
            changedSources -> PostRedefinitionOutcome.success(Duration.ZERO, "unused"),
            publisher)) {
            engine.start();

            final ReloadOutcome outcome = engine.reloadNow(changedPaths);

            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains(publicationCause.getMessage()), outcome::detail);
            assertTrue(outcome.detail().contains(restoreCause.getMessage()), outcome::detail);
            assertEquals(0, replacements.get());
            assertEquals(0, recoveries.get());
            assertFalse(engine.isRunning());
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, () -> engine.reloadNow(changedPaths));
        }
    }

    @Test
    void grailsGroovyConfigurationWithoutTransactionalMappingFailsBeforeRebuild() throws Exception {
        final AtomicInteger rebuilds = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            changedSources -> {
                rebuilds.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "Context rebuilt for Groovy configuration change.");
            });
        final Path configuration = temporaryDirectory.resolve("grails-app/conf/application.groovy");
        Files.createDirectories(configuration.getParent());
        Files.writeString(configuration, "sample.value = 'changed'", StandardCharsets.UTF_8);
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(configuration));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("No transactional resource output mapping"), outcome::detail);
            assertEquals(0, rebuilds.get());
        } finally {
            fixture.loader().close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "grails-app/conf/application.yml",
        "grails-app/conf/application.groovy",
        "grails-app/conf/resources.groovy"
    })
    void mappedGrailsConfigurationRebuildsWithoutAskingEnhancedPolicy(final String relative) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("mapped-conf-src");
        final Path configuration = sourceRoot.resolve(relative);
        final Path classOutput = temporaryDirectory.resolve("mapped-conf-classes");
        final Path resourceOutput = temporaryDirectory.resolve("mapped-conf-resources").resolve(configuration.getFileName());
        Files.createDirectories(configuration.getParent());
        Files.createDirectories(resourceOutput.getParent());
        Files.writeString(configuration, "triumph.probe: original", StandardCharsets.UTF_8);
        Files.writeString(resourceOutput, "triumph.probe: original", StandardCharsets.UTF_8);
        final AtomicInteger policyCalls = new AtomicInteger();
        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicInteger redefinitions = new AtomicInteger();
        final AtomicInteger evictions = new AtomicInteger();
        final RecordingListener listener = new RecordingListener();
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), classOutput, Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader())
            .withEnhancedRedefinitionPolicy(request -> {
                policyCalls.incrementAndGet();
                return true;
            });
        final TransactionalResourcePublisher publisher = changedResources -> {
            assertEquals(List.of(configuration.toAbsolutePath().normalize()),
                changedResources.stream().map(path -> path.toAbsolutePath().normalize()).toList());
            return new TransactionalResourcePublisher.Publication() {
                private byte[] previous;

                @Override
                public void publish() throws IOException {
                    previous = Files.readAllBytes(resourceOutput);
                    Files.write(resourceOutput, Files.readAllBytes(configuration));
                }

                @Override
                public void commit() {
                }

                @Override
                public void rollback() throws IOException {
                    Files.write(resourceOutput, previous);
                }
            };
        };
        try (ReloadEngine engine = new ReloadEngine(
            config,
            listener,
            Optional.of(changedSources -> {
                rebuilds.incrementAndGet();
                assertEquals(List.of(configuration.toAbsolutePath().normalize()),
                    changedSources.stream().map(path -> path.toAbsolutePath().normalize()).toList());
                return RebuildOutcome.success(Duration.ZERO, "Context rebuilt for configuration change.");
            }),
            Optional.of(changedResources -> {
                evictions.incrementAndGet();
                return EvictionOutcome.failure(0, Duration.ZERO, "resource-tier eviction must not run");
            }),
            Optional.of(changedSources -> PostRedefinitionOutcome.success(Duration.ZERO, "unused")),
            Optional.of(publisher),
            () -> true,
            replacements -> {
                redefinitions.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            },
            ReloadEngineTest::findLoadedClass,
            ReloadEngine.defaultFileOperations())) {
            Files.writeString(configuration, "triumph.probe: changed-live", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(configuration));

            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), listener.classifiedTiers);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier());
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(1, rebuilds.get());
            assertEquals(0, policyCalls.get());
            assertEquals(0, redefinitions.get());
            assertEquals(0, evictions.get());
            assertEquals("triumph.probe: changed-live", Files.readString(resourceOutput));
        }
    }

    @Test
    void doesNotInvokeResourceHandlerForInPlaceClassification() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                invocations.incrementAndGet();
                return EvictionOutcome.success(0, Duration.ZERO, "unexpected");
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\";");

            engine.reloadNow(List.of(fixture.source()));

            assertEquals(0, invocations.get());
        }
    }

    @Test
    void doesNotInvokeResourceHandlerForContextRebuildClassification() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                invocations.incrementAndGet();
                return EvictionOutcome.success(0, Duration.ZERO, "unexpected");
            });
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");

            engine.reloadNow(List.of(fixture.source()));

            assertEquals(0, invocations.get());
        }
    }

    @Test
    void doesNotInvokeResourceHandlerForJvmRestartClassification() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                invocations.incrementAndGet();
                return EvictionOutcome.success(0, Duration.ZERO, "unexpected");
            });
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(temporaryDirectory.resolve("build.gradle")));

            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertFalse(outcome.applied());
            assertEquals(0, invocations.get());
        } finally {
            fixture.loader().close();
        }
    }

    @Test
    void convertsThrowingResourceHandlerToFailedOutcome() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> {
                throw new IllegalStateException("cannot evict");
            });
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(temporaryDirectory.resolve("views/home.gsp")));

            assertEquals(ReloadTier.RESOURCE, outcome.tier());
            assertFalse(outcome.applied());
            assertEquals("Resource eviction handler failed: cannot evict", outcome.detail());
        } finally {
            fixture.loader().close();
        }
    }

    @Test
    void terminalResourceRollbackFailureMarksEngineUnrecoverable() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";",
            null,
            changedResources -> EvictionOutcome.terminalFailure(
                1, Duration.ZERO, "resource cache reconciliation failed"));
        final Path resource = temporaryDirectory.resolve("messages.properties");
        try (ReloadEngine engine = fixture.engine()) {
            engine.start();
            final ReloadEngine.UnrecoverableOutputException failure = assertThrows(
                ReloadEngine.UnrecoverableOutputException.class,
                () -> engine.reloadNow(List.of(resource)));
            assertTrue(failure.getMessage().contains("resource cache reconciliation failed"), failure::getMessage);
            assertFalse(engine.isRunning(), "terminalization must stop the watcher");
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, engine::start);
            assertThrows(ReloadEngine.UnrecoverableOutputException.class, () -> engine.reloadNow(List.of(resource)));
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(2, fixture.listener().failedReloads.get());
        } finally {
            fixture.loader().close();
        }
    }

    @Test
    void reportsStaleContentRiskWhenNoResourceHandlerIsRegistered() throws Exception {
        final Fixture fixture = createFixture("return \"one\";");
        try (ReloadEngine engine = fixture.engine()) {
            final ReloadOutcome outcome = engine.reloadNow(List.of(temporaryDirectory.resolve("views/home.gsp")));

            assertEquals(ReloadTier.RESOURCE, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("no resource eviction handler is registered"), outcome::detail);
            assertTrue(outcome.detail().contains("stale content"), outcome::detail);
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(1, fixture.listener().failedReloads.get());
        } finally {
            fixture.loader().close();
        }
    }

    @Test
    void reactsToRealSourceWatcherChange() throws Exception {
        final Fixture fixture = createFixture("return \"one\";");
        try (URLClassLoader loader = fixture.loader(); ReloadEngine engine = fixture.engine()) {
            Class.forName("example.Reloadable", true, loader);
            engine.start();
            assertTrue(engine.isRunning());
            fixture.writeMethod("return \"two\";");

            await(() -> fixture.listener().classifiedTiers.contains(ReloadTier.IN_PLACE));

            engine.stop();
            assertFalse(engine.isRunning());
        }
    }

    @Test
    void overflowBatchCompilesAndPublishesChangedSourceBeforeRebuilding() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-changed");
        final List<List<Path>> rebuilds = new CopyOnWriteArrayList<>();
        final Path reloadableClass = fixture.output().resolve("example/Reloadable.class");
        final byte[] before = Files.readAllBytes(reloadableClass);
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            rebuilds.add(List.copyOf(changedSources));
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            writeSource(fixture.reloadable(), "return \"two\"; } public int added() { return 2;");

            engine.handleWatchBatch(fixture.overflowBatch());

            assertEquals(List.of(List.of(fixture.reloadable().toAbsolutePath().normalize())), rebuilds);
            assertEquals(List.of(ReloadTier.CONTEXT_REBUILD), fixture.listener().classifiedTiers);
            assertEquals(1, fixture.listener().completedReloads.get());
            assertEquals(0, fixture.listener().failedReloads.get());
            assertFalse(Arrays.equals(before, Files.readAllBytes(reloadableClass)), "changed class was not published");
            assertTrue(Files.exists(fixture.output().resolve("example/Extra.class")));
        }
    }

    @Test
    void overflowAppliesSourceSavedAfterTheCompilerReadIt() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-during-compile");
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            engine.runAfterNextCompilationRead(() -> {
                try {
                    writeSource(fixture.reloadable(), "return \"three\"; } public int added() { return 3;");
                } catch (final Exception exception) {
                    throw new IllegalStateException(exception);
                }
            });
            writeSource(fixture.reloadable(), "return \"two\"; } public int added() { return 2;");

            final ReloadOutcome raced = engine.reloadNow(List.of(fixture.reloadable()));
            assertTrue(raced.applied(), raced::detail);
            engine.handleWatchBatch(fixture.overflowBatch());

            final String published = new String(
                Files.readAllBytes(fixture.output().resolve("example/Reloadable.class")),
                StandardCharsets.ISO_8859_1);
            assertTrue(published.contains("three"), "latest source was not compiled");
            assertTrue(published.contains("added"));
            assertFalse(published.contains("two"), "stale compilation remained published");
        }
    }

    @Test
    void overflowIgnoresMalformedSourceUnderExcludedBuildDirectory() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-excluded-build");
        final Path reloadableClass = fixture.output().resolve("example/Reloadable.class");
        final byte[] before = Files.readAllBytes(reloadableClass);
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            final Path broken = fixture.config().sourceRoots().getFirst().resolve("build/Broken.java");
            Files.createDirectories(broken.getParent());
            Files.writeString(broken, "this is not java");
            writeSource(fixture.reloadable(), "return \"two\"; } public int added() { return 2;");

            engine.handleWatchBatch(fixture.overflowBatch());

            assertEquals(0, fixture.listener().failedReloads.get());
            assertEquals(1, fixture.listener().completedReloads.get());
            assertFalse(Arrays.equals(before, Files.readAllBytes(reloadableClass)), "changed class was not published");
            assertFalse(Files.exists(fixture.output().resolve("Broken.class")));
        }
    }

    @Test
    void structuralCompileIncludesExplicitRootInsideExcludedDirectory() throws Exception {
        final Path application = temporaryDirectory.resolve("overlap-app");
        final Path generated = application.resolve("build/generated/java");
        final Path watched = generated.resolve("demo/Watched.java");
        final Path output = temporaryDirectory.resolve("overlap-classes");
        Files.createDirectories(watched.getParent());
        Files.writeString(watched, """
            package demo;
            public class Watched {
                public String message() { return "one"; }
            }
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(watched), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        try (ReloadEngine engine = testEngine(
            new EngineConfig(List.of(application, generated), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()),
            new RecordingListener(),
            new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> paths) {
                    return true;
                }

                @Override
                public RebuildOutcome rebuild(final List<Path> paths) {
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            },
            ReloadEngine.defaultFileOperations())) {
            Files.writeString(watched, """
                package demo;
                public class Watched {
                    public String message() { return "two"; }
                    public int added() { return 2; }
                }
                """);
            final ReloadOutcome outcome = engine.reloadNow(List.of(watched));
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 1 of 1 sources"), outcome::detail);
        }
    }

    @Test
    void overflowDoesNotRecompileExcludedSourcePresentAtStartup() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-startup-excluded");
        final Path broken = fixture.config().sourceRoots().getFirst().resolve("build/Broken.java");
        Files.createDirectories(broken.getParent());
        Files.writeString(broken, "this is not java");
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            engine.handleWatchBatch(fixture.overflowBatch());

            assertEquals(0, fixture.listener().failedReloads.get());
            assertEquals(0, fixture.listener().completedReloads.get(), "nothing was reloaded");
            assertFalse(Files.exists(fixture.output().resolve("Broken.class")));
        }
    }

    @Test
    void overflowBatchReconcilesSourceDeletedSinceLastCommit() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-deleted");
        final List<List<Path>> rebuilds = new CopyOnWriteArrayList<>();
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            rebuilds.add(List.copyOf(changedSources));
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            Files.delete(fixture.extra());

            engine.handleWatchBatch(fixture.overflowBatch());

            assertEquals(List.of(List.of(fixture.extra().toAbsolutePath().normalize())), rebuilds);
            assertFalse(Files.exists(fixture.output().resolve("example/Extra.class")), "deleted class survived");
            assertTrue(Files.exists(fixture.output().resolve("example/Reloadable.class")));
            assertEquals(1, fixture.listener().completedReloads.get());
        }
    }

    @Test
    void overflowBatchReconcilesDeletionOfLastSource() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-last-source");
        final List<List<Path>> rebuilds = new CopyOnWriteArrayList<>();
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            rebuilds.add(List.copyOf(changedSources));
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            Files.delete(fixture.reloadable());
            Files.delete(fixture.extra());

            engine.handleWatchBatch(fixture.overflowBatch());

            assertEquals(1, rebuilds.size());
            assertEquals(Set.of(fixture.reloadable().toAbsolutePath().normalize(),
                fixture.extra().toAbsolutePath().normalize()), Set.copyOf(rebuilds.getFirst()));
            assertFalse(Files.exists(fixture.output().resolve("example/Reloadable.class")));
            assertFalse(Files.exists(fixture.output().resolve("example/Extra.class")));
            assertEquals(1, fixture.listener().completedReloads.get());
            assertEquals(0, fixture.listener().failedReloads.get());
        }
    }

    @Test
    void overflowBatchWithMalformedSourceFailsClosedWithoutRebuildOrPublication() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-malformed");
        final AtomicInteger rebuilds = new AtomicInteger();
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(fixture.output());
        try (ReloadEngine engine = testEngine(fixture.config(), fixture.listener(), changedSources -> {
            rebuilds.incrementAndGet();
            return RebuildOutcome.success(Duration.ZERO, "stale context reported as active");
        }, ReloadEngine.defaultFileOperations())) {
            Files.writeString(fixture.reloadable(), "package example; class Reloadable { missing",
                StandardCharsets.UTF_8);

            engine.handleWatchBatch(fixture.overflowBatch());

            assertEquals(0, rebuilds.get());
            assertEquals(0, fixture.listener().completedReloads.get());
            assertEquals(1, fixture.listener().failedReloads.get());
            assertFalse(fixture.listener().decisions.getLast().applied());
            assertClassOutputEquals(originalOutput, fixture.output());
        }
    }

    @Test
    void overflowBatchIgnoresOptionalSourceRootAbsentAtStartup() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-optional-root");
        final List<List<Path>> rebuilds = new CopyOnWriteArrayList<>();
        final Path optionalRoot = temporaryDirectory.resolve("overflow-optional-root-never-created");
        final EngineConfig config = new EngineConfig(
            List.of(fixture.config().sourceRoots().getFirst(), optionalRoot), fixture.output(),
            Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());
        try (ReloadEngine engine = testEngine(config, fixture.listener(), changedSources -> {
            rebuilds.add(List.copyOf(changedSources));
            return RebuildOutcome.success(Duration.ZERO, "Replacement context is active.");
        }, ReloadEngine.defaultFileOperations())) {
            writeSource(fixture.reloadable(), "return \"two\"; } public int added() { return 2;");

            engine.handleWatchBatch(new WatchBatch(List.of(
                new WatchedFile(config.sourceRoots().getFirst(), WatchEventKind.MODIFIED, java.time.Instant.now()),
                new WatchedFile(optionalRoot, WatchEventKind.MODIFIED, java.time.Instant.now())),
                java.time.Instant.now()));

            assertEquals(List.of(List.of(fixture.reloadable().toAbsolutePath().normalize())), rebuilds);
            assertEquals(1, fixture.listener().completedReloads.get());
            assertEquals(0, fixture.listener().failedReloads.get());
        }
    }

    @Test
    void classPublicationWaitsForALockOnTheBackupPlaceholder() throws Exception {
        final PublicationFixture fixture = publicationFixture("locked-placeholder");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.lockedPlaceholderDeletions = 2;
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"),
            fileOperations)) {
            fixture.writeStructuralChange();

            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(0, fileOperations.lockedPlaceholderDeletions, "every injected lock must have been hit");
            try (Stream<Path> files = Files.walk(fixture.output())) {
                assertEquals(List.of(), files.filter(path -> path.toString().endsWith(".artifact")).toList());
            }
        }
    }

    @Test
    void aBackupPlaceholderThatStaysLockedLeavesNoOtherArtifactBehind() throws Exception {
        final PublicationFixture fixture = publicationFixture("stuck-placeholder");
        final FaultingFileOperations fileOperations = new FaultingFileOperations();
        fileOperations.lockedPlaceholderDeletions = Integer.MAX_VALUE;
        final byte[] before = Files.readAllBytes(fixture.output().resolve("example/Reloadable.class"));
        try (ReloadEngine engine = testEngine(
            fixture.config(),
            new RecordingListener(),
            changedSources -> RebuildOutcome.success(Duration.ZERO, "rebuilt"),
            fileOperations)) {
            fixture.writeStructuralChange();

            assertFalse(engine.reloadNow(List.of(fixture.source())).applied());

            assertArrayEquals(before, Files.readAllBytes(fixture.output().resolve("example/Reloadable.class")));
            try (Stream<Path> files = Files.walk(fixture.output())) {
                assertEquals(List.of(), files.filter(path -> path.getFileName().toString()
                    .startsWith(".triumph-reload-prepared-")).toList());
            }
        }
    }

    @Test
    void overflowBatchFailsClosedWhenSourceRootDisappeared() throws Exception {
        final OverflowFixture fixture = overflowFixture("overflow-missing-root");
        final AtomicInteger rebuilds = new AtomicInteger();
        final Path secondRoot = temporaryDirectory.resolve("overflow-missing-root-second");
        Files.createDirectories(secondRoot);
        final EngineConfig config = new EngineConfig(
            List.of(fixture.config().sourceRoots().getFirst(), secondRoot), fixture.output(),
            Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());
        try (ReloadEngine engine = testEngine(config, fixture.listener(), changedSources -> {
            rebuilds.incrementAndGet();
            return RebuildOutcome.success(Duration.ZERO, "unexpected");
        }, ReloadEngine.defaultFileOperations())) {
            Files.delete(secondRoot);

            engine.handleWatchBatch(new WatchBatch(List.of(
                new WatchedFile(config.sourceRoots().getFirst(), WatchEventKind.MODIFIED, java.time.Instant.now()),
                new WatchedFile(secondRoot, WatchEventKind.MODIFIED, java.time.Instant.now())),
                java.time.Instant.now()));

            assertEquals(0, rebuilds.get());
            assertEquals(1, fixture.listener().failedReloads.get());
            assertFalse(fixture.listener().decisions.getLast().applied());
            assertTrue(fixture.listener().decisions.getLast().detail().contains("reconciliation was incomplete"),
                () -> fixture.listener().decisions.getLast().detail());
        }
    }

    @Test
    void reloadReadsOnlyPublishedBytesOfAffectedClasses() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("lazy-read-src");
        final Path output = temporaryDirectory.resolve("lazy-read-classes");
        final List<Path> sources = new ArrayList<>();
        for (final String name : List.of("Reloadable", "Alpha", "Beta", "Gamma", "Delta")) {
            final Path source = sourceRoot.resolve("example/" + name + ".java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, "package example; public class " + name
                + " { public String message() { return \"one\"; } static class Inner { } }", StandardCharsets.UTF_8);
            sources.add(source);
        }
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(sources, output).success());
        }
        final RecordingFileOperations fileOperations = new RecordingFileOperations();
        try (ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()), new RecordingListener(),
            changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fileOperations)) {
            fileOperations.reads.clear();
            Files.writeString(sources.getFirst(), "package example; public class Reloadable"
                + " { public String message() { return \"two\"; } static class Inner { } }", StandardCharsets.UTF_8);

            final ReloadOutcome outcome = engine.reloadNow(List.of(sources.getFirst()));

            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.IN_PLACE, outcome.tier());
            assertEquals(java.util.Set.of(
                    output.resolve("example/Reloadable.class"), output.resolve("example/Reloadable$Inner.class")),
                java.util.Set.copyOf(fileOperations.reads));
            assertEquals(2, fileOperations.reads.size(), fileOperations.reads::toString);
        }
    }

    @Test
    void firstGroovyEditDoesNotReuseWholeApplicationCompilerBaseline() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("groovy-batch-src");
        final Path source = sourceRoot.resolve("example/GroovyReloadable.groovy");
        final Path companion = sourceRoot.resolve("example/Companion.groovy");
        final Path output = temporaryDirectory.resolve("groovy-batch-classes");
        Files.createDirectories(source.getParent());
        writeGroovySource(source, "one");
        Files.writeString(companion, "package example; class Companion {}", StandardCharsets.UTF_8);
        final CompilationResult initial;
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            initial = compiler.compile(List.of(source, companion), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final RecordingFileOperations fileOperations = new RecordingFileOperations();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("example.GroovyReloadable", true, loader);
            try (ReloadEngine engine = testEngine(
                engineConfig(sourceRoot, output, loader), new RecordingListener(),
                changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fileOperations)) {
                final var acceptStartup = ReloadEngine.class.getDeclaredMethod(
                    "acceptStartupOwnership", Map.class, Map.class, boolean.class, boolean.class);
                acceptStartup.setAccessible(true);
                acceptStartup.invoke(engine, initial.sourceOwnership(), initial.classBytes(), true, true);

                writeGroovySource(source, "two");
                final ReloadOutcome first = engine.reloadNow(List.of(source));
                assertTrue(first.applied(), first::detail);
                assertEquals(ReloadTier.IN_PLACE, first.tier());
                assertEquals(1, fileOperations.snapshotSourceDirectories(),
                    "whole-application output must not replace an isolated-source compiler baseline");

                writeGroovySource(source, "three");
                final ReloadOutcome second = engine.reloadNow(List.of(source));
                assertTrue(second.applied(), second::detail);
                assertEquals(ReloadTier.IN_PLACE, second.tier());
                assertEquals(1, fileOperations.snapshotSourceDirectories(),
                    "a subsequent isolated edit should still reuse its matching baseline");
            }
        }
    }

    @Test
    void secondGroovyEditReusesEngineCommittedBytesInsteadOfRecompilingSnapshot() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("groovy-snapshot-src");
        final Path source = sourceRoot.resolve("example/GroovyReloadable.groovy");
        final Path output = temporaryDirectory.resolve("groovy-snapshot-classes");
        Files.createDirectories(source.getParent());
        writeGroovySource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(source), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final RecordingFileOperations fileOperations = new RecordingFileOperations();
        final RecordingListener listener = new RecordingListener();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("example.GroovyReloadable", true, loader);
            try (ReloadEngine engine = testEngine(
                engineConfig(sourceRoot, output, loader), listener,
                changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fileOperations)) {
                writeGroovySource(source, "two");
                final ReloadOutcome first = engine.reloadNow(List.of(source));
                assertTrue(first.applied(), first::detail);
                assertEquals(ReloadTier.IN_PLACE, first.tier());
                assertEquals(1, fileOperations.snapshotSourceDirectories());

                writeGroovySource(source, "three");
                final ReloadOutcome second = engine.reloadNow(List.of(source));

                assertTrue(second.applied(), second::detail);
                assertEquals(ReloadTier.IN_PLACE, second.tier());
                assertEquals(1, fileOperations.snapshotSourceDirectories(),
                    "second edit recompiled the previous Groovy snapshot");
                assertEquals(List.of(ReloadTier.IN_PLACE, ReloadTier.IN_PLACE), listener.classifiedTiers);
            }
        }
    }

    @Test
    void startupIsolatedBaselineReplacesFirstEditSnapshotCompile() throws Exception {
        System.setProperty("triumph.reload.startupBaselines", "true");
        final GroovyBaselineFixture fixture = groovyBaselineFixture("groovy-background");
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = testEngine(
                 new EngineConfig(
                     List.of(fixture.sourceRoot()), fixture.output(), Duration.ofMinutes(5), Duration.ofMinutes(5), loader),
                 new RecordingListener(),
                 changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fixture.fileOperations())) {
            engine.start();
            engine.stop();
            assertTrue(engine.awaitIsolatedBaselines(Duration.ofMinutes(2)));
            assertTrue(engine.hasIsolatedBaseline(fixture.source()));

            writeGroovySource(fixture.source(), "two");
            final ReloadOutcome first = engine.reloadNow(List.of(fixture.source()));

            assertTrue(first.applied(), first::detail);
            assertEquals(ReloadTier.IN_PLACE, first.tier());
            assertEquals(0, fixture.fileOperations().snapshotSourceDirectories(), first::detail);
            assertTrue(first.detail().contains("(background)"), first::detail);
            assertFalse(engine.hasIsolatedBaseline(fixture.source()), "a reload must discard startup baselines");
        } finally {
            System.clearProperty("triumph.reload.startupBaselines");
        }
    }

    @Test
    void startupIsolatedBaselineIsIgnoredWhenPublishedOutputChanged() throws Exception {
        System.setProperty("triumph.reload.startupBaselines", "true");
        final GroovyBaselineFixture fixture = groovyBaselineFixture("groovy-background-stale");
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = testEngine(
                 new EngineConfig(
                     List.of(fixture.sourceRoot()), fixture.output(), Duration.ofMinutes(5), Duration.ofMinutes(5), loader),
                 new RecordingListener(),
                 changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fixture.fileOperations())) {
            engine.start();
            engine.stop();
            assertTrue(engine.awaitIsolatedBaselines(Duration.ofMinutes(2)));
            assertTrue(engine.hasIsolatedBaseline(fixture.source()));
            final Path published = fixture.output().resolve("example/GroovyReloadable.class");
            Files.setLastModifiedTime(published, java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(published).toMillis() - 60_000L));

            writeGroovySource(fixture.source(), "two");
            final ReloadOutcome first = engine.reloadNow(List.of(fixture.source()));

            assertTrue(first.applied(), first::detail);
            assertEquals(ReloadTier.IN_PLACE, first.tier());
            assertEquals(1, fixture.fileOperations().snapshotSourceDirectories(),
                "a stale startup baseline must not replace the previous-text compile");
            assertTrue(first.detail().contains("(concurrent)"), first::detail);
        } finally {
            System.clearProperty("triumph.reload.startupBaselines");
        }
    }

    @Test
    void warmedControllerBaselineSkipsPreviousTextCompileOnBodyEdit() throws Exception {
        System.setProperty("triumph.reload.controllerBaselines", "true");
        System.setProperty("triumph.reload.baselineWarmup", "sync");
        final Path sourceRoot = temporaryDirectory.resolve("warm-controller-src");
        final Path controller = sourceRoot.resolve("grails-app/controllers/demo/CustomerController.groovy");
        final Path other = sourceRoot.resolve("example/Other.groovy");
        final Path output = temporaryDirectory.resolve("warm-controller-classes");
        Files.createDirectories(controller.getParent());
        Files.createDirectories(other.getParent());
        Files.writeString(controller, """
            package demo
            class CustomerController {
                static String evidence() { 'controller-v1' }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(other, """
            package example
            class Other {
                String message() { 'other-v1' }
            }
            """, StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(controller, other), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final RecordingFileOperations fileOperations = new RecordingFileOperations();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("demo.CustomerController", true, loader);
            try (ReloadEngine engine = testEngine(
                engineConfig(sourceRoot, output, loader), new RecordingListener(),
                changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fileOperations)) {
                engine.start();
                engine.stop();
                assertTrue(engine.hasIsolatedBaseline(controller));

                Files.writeString(controller, """
                    package demo
                    class CustomerController {
                        static String evidence() { 'controller-v2' }
                    }
                    """, StandardCharsets.UTF_8);
                final ReloadOutcome edited = engine.reloadNow(List.of(controller));

                assertTrue(edited.applied(), edited::detail);
                assertEquals(ReloadTier.IN_PLACE, edited.tier(), edited::detail);
                assertEquals(0, fileOperations.snapshotSourceDirectories(), edited::detail);
                assertTrue(edited.detail().contains("(background)"), edited::detail);
                assertTrue(edited.detail().contains("compiled 1 of 2 sources"), edited::detail);
            }
        } finally {
            System.clearProperty("triumph.reload.controllerBaselines");
            System.clearProperty("triumph.reload.baselineWarmup");
        }
    }

    @Test
    void asyncControllerBaselineWarmupPopulatesBaselineInBackgroundAndClosesCleanly() throws Exception {
        System.setProperty("triumph.reload.controllerBaselines", "true");
        System.clearProperty("triumph.reload.baselineWarmup");
        final Path sourceRoot = temporaryDirectory.resolve("async-controller-src");
        final Path controller = sourceRoot.resolve("grails-app/controllers/demo/AsyncController.groovy");
        final Path output = temporaryDirectory.resolve("async-controller-classes");
        Files.createDirectories(controller.getParent());
        Files.writeString(controller, """
            package demo
            class AsyncController {
                static String evidence() { 'async-v1' }
            }
            """, StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(controller), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final RecordingFileOperations fileOperations = new RecordingFileOperations();
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class.forName("demo.AsyncController", true, loader);
            try (ReloadEngine engine = testEngine(
                engineConfig(sourceRoot, output, loader), new RecordingListener(),
                changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fileOperations)) {
                engine.start();
                final long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (!engine.hasIsolatedBaseline(controller) && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(engine.hasIsolatedBaseline(controller),
                    "default async baseline warmup should populate the controller baseline in the background");
            }
            // Immediate start + close while async warmup is launching must shut down cleanly without hanging.
            try (ReloadEngine immediateClose = testEngine(
                engineConfig(sourceRoot, output, loader), new RecordingListener(),
                changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fileOperations)) {
                immediateClose.start();
            }
        } finally {
            System.clearProperty("triumph.reload.controllerBaselines");
        }
    }

    @Test
    void startupBaselinesAreOptInAndFirstEditStillUsesProvenPreviousText() throws Exception {
        final GroovyBaselineFixture fixture = groovyBaselineFixture("groovy-background-opt-in");
        try (URLClassLoader loader = fixture.loader();
             ReloadEngine engine = testEngine(
                 engineConfig(fixture.sourceRoot(), fixture.output(), loader), new RecordingListener(),
                 changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected"), fixture.fileOperations())) {
            engine.start();
            engine.stop();
            assertFalse(engine.awaitIsolatedBaselines(Duration.ofMinutes(2)), "startup must not launch competing compilations");

            writeGroovySource(fixture.source(), "two");
            final ReloadOutcome first = engine.reloadNow(List.of(fixture.source()));

            assertTrue(first.applied(), first::detail);
            assertEquals(ReloadTier.IN_PLACE, first.tier());
            assertEquals(1, fixture.fileOperations().snapshotSourceDirectories());
        }
    }

    private GroovyBaselineFixture groovyBaselineFixture(final String directoryName) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve(directoryName + "-src");
        final Path source = sourceRoot.resolve("example/GroovyReloadable.groovy");
        final Path output = temporaryDirectory.resolve(directoryName + "-classes");
        Files.createDirectories(source.getParent());
        writeGroovySource(source, "one");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(source), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final URLClassLoader loader = new URLClassLoader(
            new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        Class.forName("example.GroovyReloadable", true, loader);
        return new GroovyBaselineFixture(sourceRoot, source, output, loader, new RecordingFileOperations());
    }

    private record GroovyBaselineFixture(
        Path sourceRoot,
        Path source,
        Path output,
        URLClassLoader loader,
        RecordingFileOperations fileOperations
    ) {
    }

    private OverflowFixture overflowFixture(final String directoryName) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve(directoryName + "-src");
        final Path reloadable = sourceRoot.resolve("example/Reloadable.java");
        final Path extra = sourceRoot.resolve("example/Extra.java");
        final Path output = temporaryDirectory.resolve(directoryName + "-classes");
        Files.createDirectories(reloadable.getParent());
        writeSource(reloadable, "return \"one\";");
        Files.writeString(extra, "package example; public class Extra { int value() { return 1; } }",
            StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(reloadable, extra), output).success());
        }
        return new OverflowFixture(
            reloadable, extra, output, engineConfig(sourceRoot, output, getClass().getClassLoader()),
            new RecordingListener());
    }

    private record OverflowFixture(
        Path reloadable,
        Path extra,
        Path output,
        EngineConfig config,
        RecordingListener listener
    ) {
        WatchBatch overflowBatch() {
            return new WatchBatch(
                List.of(new WatchedFile(config.sourceRoots().getFirst(), WatchEventKind.MODIFIED,
                    java.time.Instant.now())),
                java.time.Instant.now());
        }
    }

    private static final class RecordingFileOperations implements ReloadEngine.FileOperations {
        private final ReloadEngine.FileOperations delegate = ReloadEngine.defaultFileOperations();
        private final List<Path> moves = new CopyOnWriteArrayList<>();
        private Path changeOnSecondRead;
        private final List<Path> reads = new CopyOnWriteArrayList<>();
        private final List<String> tempDirectoryPrefixes = new CopyOnWriteArrayList<>();

        int snapshotSourceDirectories() {
            return (int) tempDirectoryPrefixes.stream()
                .filter(prefix -> prefix.equals("triumph-reload-snapshot-src-"))
                .count();
        }

        @Override
        public Path createTempDirectory(final String prefix) throws IOException {
            tempDirectoryPrefixes.add(prefix);
            return delegate.createTempDirectory(prefix);
        }

        @Override
        public Path createTempFile(final Path directory, final String prefix, final String suffix)
            throws IOException {
            return delegate.createTempFile(directory, prefix, suffix);
        }

        @Override
        public void createDirectories(final Path directory) throws IOException {
            delegate.createDirectories(directory);
        }

        @Override
        public void write(final Path path, final byte[] bytes) throws IOException {
            delegate.write(path, bytes);
        }

        @Override
        public boolean exists(final Path path) {
            return delegate.exists(path);
        }

        @Override
        public void move(final Path source, final Path target, final boolean replace) throws IOException {
            moves.add(source);
            moves.add(target);
            delegate.move(source, target, replace);
        }

        @Override
        public boolean deleteIfExists(final Path path) throws IOException {
            return delegate.deleteIfExists(path);
        }

        @Override
        public void deleteRecursively(final Path directory) throws IOException {
            delegate.deleteRecursively(directory);
        }

        @Override
        public byte[] readAllBytes(final Path path) throws IOException {
            if (path.equals(changeOnSecondRead) && reads.contains(path)) {
                Files.write(path, new byte[] { 42 });
            }
            reads.add(path);
            return delegate.readAllBytes(path);
        }
    }

    @Test
    void structuralReloadSkipsSourceRootThatWasAbsentAtEngineConstruction() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";", true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final Path output = temporaryDirectory.resolve("classes");
        final Path sourceRoot = fixture.source().getParent().getParent();
        final Path absentRoot = temporaryDirectory.resolve("optional-groovy");
        try (URLClassLoader loader = fixture.loader()) {
            final Class<?> loaded = Class.forName("example.Reloadable", true, loader);
            final EngineConfig config = new EngineConfig(
                List.of(sourceRoot, absentRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(
                config, fixture.listener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> name.equals("example.Reloadable") ? Optional.of(loaded) : Optional.empty())) {
                fixture.writeMethod("return \"two\"; } public int added() { return 2;");
                final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));
                assertTrue(outcome.applied(), outcome::detail);
            }
        }
    }

    @Test
    void structuralReloadFailsClosedWhenInitiallyPresentSourceRootDisappears() throws Exception {
        final Fixture fixture = createFixture(
            "return \"one\";", true, replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO));
        final Path output = temporaryDirectory.resolve("classes");
        final Path sourceRoot = fixture.source().getParent().getParent();
        final Path disappearedRoot = temporaryDirectory.resolve("disappearing-groovy");
        Files.createDirectory(disappearedRoot);
        final AtomicInteger mutations = new AtomicInteger();
        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(sourceRoot, disappearedRoot), output, Duration.ofMillis(10),
                Duration.ofMillis(10), getClass().getClassLoader()).withEnhancedRedefinitionPolicy(request -> true),
            fixture.listener(), Optional.empty(), Optional.empty(), Optional.empty(),
            () -> true, replacements -> {
                mutations.incrementAndGet();
                return RedefinitionResult.success(replacements.size(), Duration.ZERO);
            }, ReloadEngineTest::findLoadedClass)) {
            Files.delete(disappearedRoot);
            fixture.writeMethod("return \"two\"; } public int added() { return 2;");
            final ReloadOutcome outcome = engine.reloadNow(List.of(fixture.source()));
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("source root is unavailable"), outcome::detail);
            assertEquals(0, mutations.get());
        }
    }

    @Test
    void enhancedReloadResolvesLoadedClassesFromOneSnapshotAndRechecksLateLoadsFreshly() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("batch-lookup-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("batch-lookup-classes");
        Files.createDirectories(source.getParent());
        writeEnhancedBatchSource(source, false);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> reloadable = Class.forName("example.Reloadable", true, loader);
            final Class<?> secondary = Class.forName("example.Secondary", false, loader);
            final List<java.util.Set<String>> lookups = new CopyOnWriteArrayList<>();
            final AtomicReference<Map<Class<?>, byte[]>> redefined = new AtomicReference<>();
            final LoadedClassLookup lookup = LoadedClassLookup.batch((names, targetLoader) -> {
                lookups.add(java.util.Set.copyOf(names));
                assertSame(loader, targetLoader);
                final Map<String, Class<?>> found = new LinkedHashMap<>();
                if (names.contains("example.Reloadable")) {
                    found.put("example.Reloadable", reloadable);
                }
                if (lookups.size() > 1 && names.contains("example.Secondary")) {
                    found.put("example.Secondary", secondary);
                }
                return found;
            });
            try (ReloadEngine engine = new ReloadEngine(
                engineConfig(sourceRoot, output, loader).withEnhancedRedefinitionPolicy(request -> {
                    assertEquals(1, lookups.size());
                    return true;
                }),
                new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true,
                replacements -> {
                    redefined.set(Map.copyOf(replacements));
                    return RedefinitionResult.success(replacements.size(), Duration.ZERO);
                },
                lookup,
                ReloadEngine.defaultFileOperations())) {
                writeEnhancedBatchSource(source, true);

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier());
                assertEquals(2, lookups.size(), lookups::toString);
                assertEquals(java.util.Set.of("example.Reloadable", "example.Reloadable$Nested", "example.Secondary"),
                    lookups.get(0));
                assertEquals(java.util.Set.of("example.Reloadable$Nested", "example.Secondary"), lookups.get(1));
                assertEquals(java.util.Set.of(reloadable, secondary), redefined.get().keySet());
            }
        }
    }

    @Test
    void perNameFinderIsQueriedOncePerNameForEachPreparationPhase() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("per-name-lookup-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("per-name-lookup-classes");
        Files.createDirectories(source.getParent());
        writeEnhancedBatchSource(source, false);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> reloadable = Class.forName("example.Reloadable", true, loader);
            final Map<String, AtomicInteger> calls = new java.util.concurrent.ConcurrentHashMap<>();
            try (ReloadEngine engine = new ReloadEngine(
                engineConfig(sourceRoot, output, loader).withEnhancedRedefinitionPolicy(request -> true),
                new RecordingListener(), Optional.empty(), Optional.empty(), Optional.empty(),
                () -> true,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, targetLoader) -> {
                    calls.computeIfAbsent(name, ignored -> new AtomicInteger()).incrementAndGet();
                    return name.equals("example.Reloadable") ? Optional.of(reloadable) : Optional.empty();
                })) {
                writeEnhancedBatchSource(source, true);

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(1, calls.get("example.Reloadable").get());
                assertEquals(2, calls.get("example.Reloadable$Nested").get());
                assertEquals(2, calls.get("example.Secondary").get());
            }
        }
    }

    private EngineConfig engineConfig(
        final Path sourceRoot,
        final Path output,
        final ClassLoader loader
    ) {
        return new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
    }

    private static ReloadEngine testEngine(
        final EngineConfig config,
        final RecordingListener listener,
        final ContextRebuildHandler rebuildHandler,
        final ReloadEngine.FileOperations fileOperations
    ) {
        return new ReloadEngine(
            config,
            listener,
            Optional.of(rebuildHandler),
            Optional.empty(),
            Optional.empty(),
            () -> false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
            ReloadEngineTest::findLoadedClass,
            fileOperations);
    }

    private PublicationFixture publicationFixture(final String directoryName) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve(directoryName + "-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve(directoryName + "-classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, publicationSource(false), StandardCharsets.UTF_8);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compilation = compiler.compile(List.of(source), output);
            assertTrue(compilation.success(), () -> compilation.diagnostics().toString());
        }
        return new PublicationFixture(
            source,
            output,
            engineConfig(sourceRoot, output, getClass().getClassLoader()));
    }

    private LegacyContextFixture legacyContextFixture(final ContextRebuildHandler handler) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("legacy-context-src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("legacy-context-classes");
        Files.createDirectories(source.getParent());
        writeRollbackSource(source, "one", "Removed");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final Map<Path, byte[]> originalOutput = snapshotClassOutput(output);
        final ReloadEngine engine = testEngine(
            engineConfig(sourceRoot, output, getClass().getClassLoader()),
            new RecordingListener(), handler, ReloadEngine.defaultFileOperations());
        writeRollbackSource(source, "two", "Created");
        return new LegacyContextFixture(source, output, originalOutput, engine);
    }

    private static String publicationSource(final boolean structural) {
        final String field = structural ? "int added;" : "";
        return """
            package example;
            public class Reloadable { %s public String message() { return "changed"; } }
            class Companion { %s int value() { return 2; } }
            """.formatted(field, field);
    }

    private static void writeRollbackSource(
        final Path source,
        final String message,
        final String nestedName
    ) throws IOException {
        Files.writeString(source, """
            package example;
            public class Reloadable {
                public String message() { return "%s"; }
                static class %s {}
            }
            """.formatted(message, nestedName), StandardCharsets.UTF_8);
    }

    private static void writeTwoClassSource(final Path source, final String message) throws IOException {
        Files.writeString(source, """
            package example;
            public class Reloadable { public String message() { return "%s"; } }
            class Sibling { String message() { return "%s"; } }
            """.formatted(message, message), StandardCharsets.UTF_8);
    }

    private static void writeEnhancedBatchSource(final Path source, final boolean changed) throws IOException {
        final String added = changed ? "public int added() { return 2; }" : "";
        final String value = changed ? "two" : "one";
        Files.writeString(source, """
            package example;
            public class Reloadable {
                public String message() { return "%s"; }
                %s
                static class Nested { String value() { return "%s"; } }
            }
            class Secondary { String value() { return "%s"; } }
            """.formatted(value, added, value, value), StandardCharsets.UTF_8);
    }

    private static void writeStructuralSiblingSource(final Path source, final boolean changed) throws IOException {
        final String added = changed ? "int added;" : "";
        Files.writeString(source, """
            package example;
            public class Reloadable { %s public String message() { return "value"; } }
            class Sibling { %s String message() { return "value"; } }
            """.formatted(added, added), StandardCharsets.UTF_8);
    }

    private static Map<Path, byte[]> snapshotClassOutput(final Path output) throws IOException {
        final Map<Path, byte[]> snapshot = new LinkedHashMap<>();
        if (!Files.isDirectory(output)) {
            return snapshot;
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(output)) {
            for (final Path path : paths.filter(Files::isRegularFile).toList()) {
                snapshot.put(output.relativize(path), Files.readAllBytes(path));
            }
        }
        return snapshot;
    }

    private static void assertClassOutputEquals(
        final Map<Path, byte[]> expected,
        final Path output
    ) throws IOException {
        final Map<Path, byte[]> actual = snapshotClassOutput(output);
        assertEquals(expected.keySet(), actual.keySet(), "class-output path set changed");
        for (final Map.Entry<Path, byte[]> entry : expected.entrySet()) {
            assertArrayEquals(entry.getValue(), actual.get(entry.getKey()),
                () -> "class bytes changed for " + entry.getKey());
        }
    }

    private static List<Path> classNamedTransactionArtifacts(final Path output) throws IOException {
        if (!Files.isDirectory(output)) {
            return List.of();
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(output)) {
            return paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().startsWith(".triumph-reload-"))
                .filter(path -> path.getFileName().toString().endsWith(".class"))
                .toList();
        }
    }

    private static void assertFreshNonEnhancedDecision(
        final ReloadDecision decision,
        final boolean applied
    ) {
        assertEquals(ReloadTier.CONTEXT_REBUILD, decision.classifiedTier());
        assertEquals(ReloadTier.CONTEXT_REBUILD, decision.selectedTier());
        assertFalse(decision.enhancedCandidate());
        assertTrue(decision.enhancedSupported());
        assertFalse(decision.policyAllowed());
        assertFalse(decision.mutationAttempted());
        assertEquals(ReloadDecision.DENY_NONE, decision.denyReason());
        assertEquals(applied, decision.applied());
    }

    private Fixture createFixture(final String methodBody) throws Exception {
        return createFixture(methodBody, null);
    }

    private Fixture createFixture(
        final String methodBody,
        final boolean enhancedCapability,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner
    ) throws Exception {
        return createFixture(methodBody, null, null, enhancedCapability, redefiner);
    }

    private Fixture createFixture(
        final String methodBody,
        final ContextRebuildHandler contextRebuildHandler
    ) throws Exception {
        return createFixture(methodBody, contextRebuildHandler, null, null, null);
    }

    private Fixture createFixture(
        final String methodBody,
        final ContextRebuildHandler contextRebuildHandler,
        final ResourceEvictionHandler resourceEvictionHandler
    ) throws Exception {
        return createFixture(methodBody, contextRebuildHandler, resourceEvictionHandler, null, null);
    }

    private Fixture createFixture(
        final String methodBody,
        final ContextRebuildHandler contextRebuildHandler,
        final ResourceEvictionHandler resourceEvictionHandler,
        final Boolean enhancedCapability,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner
    ) throws Exception {
        return createFixture(
            methodBody, contextRebuildHandler, resourceEvictionHandler, null, enhancedCapability, redefiner);
    }

    private Fixture createFixture(
        final String methodBody,
        final ContextRebuildHandler contextRebuildHandler,
        final ResourceEvictionHandler resourceEvictionHandler,
        final PostRedefinitionHandler postRedefinitionHandler,
        final Boolean enhancedCapability,
        final Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner
    ) throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(source.getParent());
        writeSource(source, methodBody);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(source), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final URLClassLoader loader = new URLClassLoader(
            new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        final RecordingListener listener = new RecordingListener();
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot),
            output,
            java.time.Duration.ofMillis(10),
            java.time.Duration.ofMillis(10),
            loader);
        final ReloadEngine engine;
        if (enhancedCapability != null) {
            engine = new ReloadEngine(
                config,
                listener,
                Optional.ofNullable(contextRebuildHandler),
                Optional.ofNullable(resourceEvictionHandler),
                Optional.ofNullable(postRedefinitionHandler),
                enhancedCapability::booleanValue,
                redefiner,
                ReloadEngineTest::findLoadedClass);
        } else if (contextRebuildHandler == null && resourceEvictionHandler == null) {
            engine = new ReloadEngine(config, listener);
        } else if (contextRebuildHandler == null) {
            engine = new ReloadEngine(
                config,
                listener,
                changedSources -> RebuildOutcome.failure(Duration.ZERO, "unexpected context rebuild"),
                resourceEvictionHandler);
        } else if (resourceEvictionHandler == null) {
            engine = new ReloadEngine(config, listener, contextRebuildHandler);
        } else {
            engine = new ReloadEngine(config, listener, contextRebuildHandler, resourceEvictionHandler);
        }
        return new Fixture(
            source,
            loader,
            listener,
            engine,
            contextRebuildHandler,
            resourceEvictionHandler,
            postRedefinitionHandler,
            enhancedCapability,
            redefiner);
    }

    private static Optional<Class<?>> findLoadedClass(final String name, final ClassLoader loader) {
        try {
            return Optional.of(Class.forName(name, false, loader));
        } catch (final ClassNotFoundException exception) {
            return Optional.empty();
        }
    }

    private static void writeSource(final Path source, final String methodBody) throws Exception {
        Files.writeString(source, """
            package example;
            public class Reloadable {
                public String message() { %s }
            }
            """.formatted(methodBody), StandardCharsets.UTF_8);
    }

    private static void writeGroovySource(final Path source, final String message) throws Exception {
        Files.writeString(source, """
            package example
            class GroovyReloadable {
                String message() { '%s' }
            }
            """.formatted(message), StandardCharsets.UTF_8);
    }

    private static void await(final BooleanSupplier condition) throws InterruptedException {
        final java.time.Instant deadline = java.time.Instant.now().plus(AWAIT_TIMEOUT);
        while (java.time.Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "condition did not become true before the deadline");
    }

    private record Fixture(
        Path source,
        URLClassLoader loader,
        RecordingListener listener,
        ReloadEngine engine,
        ContextRebuildHandler contextRebuildHandler,
        ResourceEvictionHandler resourceEvictionHandler,
        PostRedefinitionHandler postRedefinitionHandler,
        Boolean enhancedCapability,
        Function<Map<Class<?>, byte[]>, RedefinitionResult> redefiner
    ) {
        void writeMethod(final String methodBody) throws Exception {
            writeSource(source, methodBody);
        }

        ReloadEngine engineWithPolicy(final EnhancedRedefinitionPolicy policy) {
            engine.close();
            final EngineConfig config = new EngineConfig(
                List.of(source.getParent().getParent()),
                source.getParent().getParent().getParent().resolve("classes"),
                Duration.ofMillis(10),
                Duration.ofMillis(10),
                loader).withEnhancedRedefinitionPolicy(policy);
            return new ReloadEngine(
                config,
                listener,
                Optional.ofNullable(contextRebuildHandler),
                Optional.ofNullable(resourceEvictionHandler),
                Optional.ofNullable(postRedefinitionHandler),
                enhancedCapability::booleanValue,
                redefiner,
                ReloadEngineTest::findLoadedClass);
        }

    }

    private record PublicationFixture(Path source, Path output, EngineConfig config) {
        void writeStructuralChange() throws IOException {
            Files.writeString(source, publicationSource(true), StandardCharsets.UTF_8);
        }
    }

    private record LegacyContextFixture(Path source, Path output, Map<Path, byte[]> originalOutput, ReloadEngine engine) {
    }

    private static final class FaultingFileOperations implements ReloadEngine.FileOperations {
        private final ReloadEngine.FileOperations delegate = ReloadEngine.defaultFileOperations();
        private boolean failStagingCleanup;
        private int preparedMoveFailure;
        private boolean failBackupRestore;
        private boolean failPublishedBackupRestore;
        private boolean failBackupCleanup;
        private boolean failBackupRestoreWithSecurityException;
        private boolean failBackupCleanupWithSecurityException;
        private Error fatalBackupCleanup;
        private int lockedMoves;
        private int lockedPreparedMoves;
        private int lockedBackupDeletions;
        private int lockedPlaceholderDeletions;
        private int preparedMoves;
        private boolean publicationFailed;
        private int afterPreparedMoves;
        private Runnable afterPublication;

        @Override
        public Path createTempDirectory(final String prefix) throws IOException {
            return delegate.createTempDirectory(prefix);
        }

        @Override
        public Path createTempFile(
            final Path directory,
            final String prefix,
            final String suffix
        ) throws IOException {
            return delegate.createTempFile(directory, prefix, suffix);
        }

        @Override
        public void createDirectories(final Path directory) throws IOException {
            delegate.createDirectories(directory);
        }

        @Override
        public void write(final Path path, final byte[] bytes) throws IOException {
            delegate.write(path, bytes);
        }

        @Override
        public boolean exists(final Path path) {
            return delegate.exists(path);
        }

        @Override
        public void move(final Path source, final Path target, final boolean replace) throws IOException {
            final String sourceName = source.getFileName().toString();
            if (lockedMoves > 0) {
                lockedMoves--;
                throw new java.nio.file.FileSystemException(target.toString(), null, "injected: used by another process");
            }
            if (lockedPreparedMoves > 0 && sourceName.startsWith(".triumph-reload-prepared-")) {
                lockedPreparedMoves--;
                throw new java.nio.file.AccessDeniedException(target.toString());
            }
            if (sourceName.startsWith(".triumph-reload-prepared-")
                && ++preparedMoves == preparedMoveFailure) {
                publicationFailed = true;
                throw new IOException("injected publication failure");
            }
            if (publicationFailed && failBackupRestore
                && sourceName.startsWith(".triumph-reload-backup-")) {
                throw new IOException("injected rollback failure");
            }
            if (failPublishedBackupRestore && sourceName.startsWith(".triumph-reload-backup-")) {
                throw new IOException("injected published rollback failure");
            }
            if (sourceName.startsWith(".triumph-reload-backup-") && failBackupRestoreWithSecurityException) {
                throw new SecurityException("injected unchecked rollback failure");
            }
            delegate.move(source, target, replace);
            if (sourceName.startsWith(".triumph-reload-prepared-")
                && preparedMoves == afterPreparedMoves
                && afterPublication != null) {
                final Runnable callback = afterPublication;
                afterPublication = null;
                callback.run();
            }
        }

        @Override
        public boolean deleteIfExists(final Path path) throws IOException {
            final boolean committedBackup = preparedMoves > 0
                && path.getFileName().toString().startsWith(".triumph-reload-backup-");
            if (preparedMoves == 0 && lockedPlaceholderDeletions > 0
                && path.getFileName().toString().startsWith(".triumph-reload-backup-")) {
                lockedPlaceholderDeletions--;
                throw new java.nio.file.AccessDeniedException(path.toString());
            }
            if (committedBackup && fatalBackupCleanup != null) {
                throw fatalBackupCleanup;
            }
            if (committedBackup && lockedBackupDeletions > 0) {
                lockedBackupDeletions--;
                throw new java.nio.file.AccessDeniedException(path.toString());
            }
            if (failBackupCleanup && preparedMoves > 0
                && path.getFileName().toString().startsWith(".triumph-reload-backup-")) {
                throw new IOException("injected backup cleanup failure");
            }
            if (failBackupCleanupWithSecurityException && preparedMoves > 0
                && path.getFileName().toString().startsWith(".triumph-reload-backup-")) {
                throw new SecurityException("injected unchecked backup cleanup failure");
            }
            return delegate.deleteIfExists(path);
        }

        @Override
        public void deleteRecursively(final Path directory) throws IOException {
            if (failStagingCleanup && directory.getFileName().toString().startsWith("triumph-reload-classes-")) {
                throw new IOException("injected staging cleanup failure");
            }
            delegate.deleteRecursively(directory);
        }
    }

    private static final class TrackingClassLoader extends URLClassLoader {
        private final Path output;
        private final String trackedName;
        private byte[] trackedBytes;
        private int trackedDefinitions;

        private TrackingClassLoader(final Path output, final String trackedName) throws IOException {
            super(new java.net.URL[] {output.toUri().toURL()}, ReloadEngineTest.class.getClassLoader());
            this.output = output;
            this.trackedName = trackedName;
        }

        @Override
        protected Class<?> findClass(final String name) throws ClassNotFoundException {
            if (name.equals(trackedName)) {
                try {
                    trackedBytes = Files.readAllBytes(output.resolve(name.replace('.', '/') + ".class"));
                    trackedDefinitions++;
                } catch (final IOException exception) {
                    throw new ClassNotFoundException(name, exception);
                }
            }
            return super.findClass(name);
        }

        private byte[] trackedBytes() {
            return trackedBytes.clone();
        }

        private int trackedDefinitions() {
            return trackedDefinitions;
        }
    }

    private static final class RecordingListener implements ReloadListener {
        private final List<ReloadTier> classifiedTiers = new CopyOnWriteArrayList<>();
        private final List<com.triumphinteractive.reload.core.ReloadDecision> decisions = new CopyOnWriteArrayList<>();
        private final AtomicInteger completedReloads = new AtomicInteger();
        private final AtomicInteger failedReloads = new AtomicInteger();
        private volatile Boolean completedApplied;
        private volatile String completedDetail;

        @Override
        public void onClassified(final ChangeSet set, final ReloadTier tier) {
            classifiedTiers.add(tier);
        }

        @Override
        public void onReloadDecided(final com.triumphinteractive.reload.core.ReloadDecision decision) {
            decisions.add(decision);
        }

        @Override
        public void onReloadCompleted(final ReloadTier tier, final Duration duration) {
            completedReloads.incrementAndGet();
        }

        @Override
        public void onReloadCompleted(
            final ReloadTier tier,
            final boolean applied,
            final String detail,
            final Duration duration
        ) {
            completedApplied = applied;
            completedDetail = detail;
            ReloadListener.super.onReloadCompleted(tier, applied, detail, duration);
        }

        @Override
        public void onReloadFailed(final ReloadTier tier, final Throwable error) {
            failedReloads.incrementAndGet();
        }
    }
}

