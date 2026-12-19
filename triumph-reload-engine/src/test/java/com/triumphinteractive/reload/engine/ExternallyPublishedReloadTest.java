package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.triumphinteractive.reload.watch.WatchBatch;
import com.triumphinteractive.reload.watch.WatchEventKind;
import com.triumphinteractive.reload.watch.WatchedFile;

final class ExternallyPublishedReloadTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"dynamic-retransform", "rewritten-forward", "rewritten-rollback", "normal-body"})
    void baseSurvivesLaterTransformersAndRollback(final String scenario) throws Exception {
        runProbe(scenario);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externallyPublishedBytesStillRedefineTheLiveClass(final boolean overflow) throws Exception {
        runProbe(Boolean.toString(overflow));
    }

    @org.junit.jupiter.api.Test
    void anotherHotSwapCannotMakeTheLastAppliedBytesProofOfLiveEquality() throws Exception {
        runProbe("external");
    }

    @org.junit.jupiter.api.Test
    void jdwpStyleRedefinitionMarksBaseAmbiguous() throws Exception {
        runProbe("jdwp");
    }

    @org.junit.jupiter.api.Test
    void rejectedRedefinitionCannotPoisonRuntimeRollbackBytes() throws Exception {
        runProbe("rollback");
    }

    @org.junit.jupiter.api.Test
    void lateLoadedClassKeepsItsActualDefinitionAfterSuccessfulRollback() throws Exception {
        runProbe("late");
    }

    @ParameterizedTest
    @ValueSource(strings = {"restore-refresh", "restore-resource", "restore-thrown", "restore-failed"})
    void rollbackRestoresEvidenceOnlyAfterSuccessfulRuntimeRestoration(final String scenario) throws Exception {
        runProbe(scenario);
    }

    @ParameterizedTest
    @ValueSource(strings = {"framework-trusted", "framework-unknown"})
    void publicationBeforeEngineBaselineStillDispatchesFrameworkRebuild(final String scenario) throws Exception {
        runProbe(scenario);
    }

    @ParameterizedTest
    @ValueSource(strings = {"companion-allow", "companion-deny", "overload-allow", "overload-deny"})
    void externallyPublishedStructuralChangesUseLiveShapesAndPolicy(final String scenario) throws Exception {
        runProbe(scenario);
    }

    private void runProbe(final String scenario) throws Exception {
        final Path log = directory.resolve("probe.log");
        final Process probe = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-javaagent:" + System.getProperty("triumph.testAgentJar"),
            "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0",
            "-cp", System.getProperty("triumph.testClasspath"), getClass().getName(),
            directory.toString(), scenario).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(probe.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "Live reload probe timed out");
            assertEquals(0, probe.exitValue(), () -> readLog(log));
        } finally {
            probe.destroyForcibly();
        }
    }

    private static String readLog(final Path log) {
        try {
            return Files.readString(log);
        } catch (final java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    public static void main(final String[] arguments) throws Exception {
        final Path directory = Path.of(arguments[0]);
        if (List.of("dynamic-retransform", "rewritten-forward", "rewritten-rollback", "normal-body")
            .contains(arguments[1])) {
            transformerProbe(directory, arguments[1]);
            return;
        }
        if (arguments[1].startsWith("restore-")) {
            rollbackProbe(directory, arguments[1]);
            return;
        }
        if (arguments[1].startsWith("framework-")) {
            frameworkProbe(directory, arguments[1].equals("framework-unknown"));
            return;
        }
        if (arguments[1].startsWith("companion-") || arguments[1].startsWith("overload-")) {
            structuralProbe(directory, arguments[1]);
            return;
        }
        if (arguments[1].equals("late")) {
            lateLoadProbe(directory);
            return;
        }
        final boolean overflow = Boolean.parseBoolean(arguments[1]);
        final java.util.concurrent.atomic.AtomicBoolean failRefresh = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean reject = new java.util.concurrent.atomic.AtomicBoolean();
        com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
            .addTransformer(new java.lang.instrument.ClassFileTransformer() {
                @Override
                public byte[] transform(final ClassLoader loader, final String name, final Class<?> type,
                    final java.security.ProtectionDomain domain, final byte[] bytes) {
                    if ("Live".equals(name) && type != null && reject.compareAndSet(true, false)) {
                        final byte[] invalid = bytes.clone();
                        invalid[6] = 3;
                        invalid[7] = (byte) 232;
                        return invalid;
                    }
                    return null;
                }
            }, false);
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("Live.java");
        final Path output = directory.resolve("classes");
        Files.writeString(source, "public class Live { public String value() { return \"v1\"; } }");
        final Path snapshot = directory.resolve("provenance-snapshot");
        CompilationProvenance.capture(List.of(root), output, snapshot);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        CompilationProvenance.publish(List.of(root), output, snapshot);
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> live = Class.forName("Live", true, loader);
            final Object instance = live.getConstructor().newInstance();
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {},
                sources -> RebuildOutcome.failure(Duration.ZERO, "unexpected rebuild"),
                resources -> EvictionOutcome.success(0, Duration.ZERO, "unused"),
                sources -> failRefresh.get()
                    ? PostRedefinitionOutcome.failure(Duration.ZERO, "injected failure")
                    : PostRedefinitionOutcome.success(Duration.ZERO, "refreshed"))) {
                assertEquals("v1", live.getMethod("value").invoke(instance));
                Files.writeString(source, "public class Live { public String value() { return \"v2\"; } }");
                try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                    assertTrue(compiler.compile(List.of(source), output).success());
                }
                assertEquals("v1", live.getMethod("value").invoke(instance));
                if (overflow) {
                    engine.handleWatchBatch(new WatchBatch(List.of(new WatchedFile(root,
                        WatchEventKind.MODIFIED, Instant.now())), Instant.now()));
                } else {
                    final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                    assertTrue(outcome.applied(), outcome::detail);
                    assertFalse(outcome.detail().contains("no affected classes"), outcome::detail);
                }
                assertEquals("v2", live.getMethod("value").invoke(instance));
                if (arguments[1].equals("external") || arguments[1].equals("jdwp")) {
                    Files.writeString(source, "public class Live { public String value() { return \"v3\"; } }");
                    try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                        final byte[] third = compiler.compile(List.of(source), output).classBytes().get("Live");
                        if (arguments[1].equals("jdwp")) {
                            com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow()
                                .redefineClasses(new java.lang.instrument.ClassDefinition(live, third));
                        } else {
                            assertTrue(new com.triumphinteractive.reload.agent.RedefinitionService()
                                .redefine(java.util.Map.of(live, third)).success());
                        }
                    }
                    assertEquals("v3", live.getMethod("value").invoke(instance));
                    Files.writeString(source, "public class Live { public String value() { return \"v2\"; } }");
                    final ReloadOutcome external = engine.reloadNow(List.of(source));
                    assertFalse(external.applied(), external::detail);
                    assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, external.tier());
                    assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).isEmpty());
                    assertEquals("v3", live.getMethod("value").invoke(instance));
                } else if (arguments[1].equals("rollback")) {
                    reject.set(true);
                    Files.writeString(source, "public class Live { public String value() { return \"v3\"; } }");
                    assertFalse(engine.reloadNow(List.of(source)).applied());
                    assertEquals("v2", live.getMethod("value").invoke(instance));
                    failRefresh.set(true);
                    Files.writeString(source, "public class Live { public String value() { return \"v4\"; } }");
                    assertFalse(engine.reloadNow(List.of(source)).applied());
                    assertEquals("v2", live.getMethod("value").invoke(instance));
                    try (URLClassLoader disk = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                        final Class<?> published = Class.forName("Live", true, disk);
                        assertEquals("v2", published.getMethod("value").invoke(published.getConstructor().newInstance()));
                    }
                }
            }
        }
    }

    private static void transformerProbe(final Path directory, final String scenario) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("Live.java");
        final Path output = directory.resolve("classes");
        Files.writeString(source, "public class Live { public static int value() { return 1; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> live = Class.forName("Live", true, loader);
            assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).isPresent());
            Files.writeString(source, "public class Live { public static int value() { return 2; } }");
            final byte[] second;
            try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                second = compiler.compile(List.of(source), directory.resolve("second")).classBytes().get("Live");
            }
            final var instrumentation = com.triumphinteractive.reload.agent.InstrumentationHolder.get().orElseThrow();
            final java.lang.instrument.ClassFileTransformer transformer = new java.lang.instrument.ClassFileTransformer() {
                @Override
                public byte[] transform(final ClassLoader definingLoader, final String name, final Class<?> redefined,
                    final java.security.ProtectionDomain domain, final byte[] bytes) {
                    return redefined == live ? second.clone() : null;
                }
            };
            if (!scenario.equals("normal-body")) { instrumentation.addTransformer(transformer, true); }
            final var failRefresh = new java.util.concurrent.atomic.AtomicBoolean(scenario.equals("rewritten-rollback"));
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {},
                sources -> RebuildOutcome.failure(Duration.ZERO, "unknown evidence rebuild"),
                resources -> EvictionOutcome.success(0, Duration.ZERO, "unused"),
                sources -> failRefresh.get() ? PostRedefinitionOutcome.failure(Duration.ZERO, "injected failure")
                    : PostRedefinitionOutcome.success(Duration.ZERO, "refreshed"))) {
                if (scenario.equals("dynamic-retransform")) {
                    instrumentation.retransformClasses(live);
                } else {
                    Files.writeString(source, "public class Live { public static int value() { return 3; } }");
                    final ReloadOutcome first = engine.reloadNow(List.of(source));
                    assertEquals(!failRefresh.get(), first.applied(), first::detail);
                    if (first.applied()) {
                        assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE, first.tier());
                    }
                }
                assertEquals(scenario.equals("normal-body") ? 3 : 2, live.getMethod("value").invoke(null));
                final byte[] base = com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).orElseThrow();
                final int baseValue = scenario.equals("dynamic-retransform") || scenario.equals("rewritten-rollback") ? 1 : 3;
                try (var check = new URLClassLoader(new java.net.URL[0], null) {
                    Class<?> define() { return defineClass("Live", base, 0, base.length); }
                }) {
                    assertEquals(baseValue, check.define().getMethod("value").invoke(null));
                }
                failRefresh.set(true);
                Files.writeString(source, "public class Live { public static int value() { return 4; } }");
                final ReloadOutcome next = engine.reloadNow(List.of(source));
                assertFalse(next.applied(), next::detail);
                assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, next.tier());
                assertEquals(scenario.equals("normal-body") ? 3 : 2, live.getMethod("value").invoke(null));
                org.junit.jupiter.api.Assertions.assertArrayEquals(base,
                    com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).orElseThrow());
                if (scenario.equals("normal-body")) {
                    failRefresh.set(false);
                    for (int value = 5; value <= 7; value++) {
                        Files.writeString(source, "public class Live { public static int value() { return " + value + "; } }");
                        final ReloadOutcome repeated = engine.reloadNow(List.of(source));
                        assertTrue(repeated.applied(), repeated::detail);
                        assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE, repeated.tier());
                        assertEquals(value, live.getMethod("value").invoke(null));
                    }
                }
            } finally {
                if (!scenario.equals("normal-body")) { instrumentation.removeTransformer(transformer); }
            }
        }
    }

    private static void rollbackProbe(final Path directory, final String scenario) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("Live.java");
        final Path resource = root.resolve("view.html");
        final Path output = directory.resolve("classes");
        Files.writeString(source, "public class Live { public static int value() { return 1; } }");
        Files.writeString(resource, "before");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final var failing = new java.util.concurrent.atomic.AtomicBoolean(true);
        final var calls = new java.util.concurrent.atomic.AtomicInteger();
        final var service = new com.triumphinteractive.reload.agent.RedefinitionService();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> live = Class.forName("Live", true, loader);
            assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).isPresent());
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, java.util.Optional.empty(),
                java.util.Optional.of(resources -> failing.get()
                    ? EvictionOutcome.failure(0, Duration.ZERO, "injected eviction failure")
                    : EvictionOutcome.success(0, Duration.ZERO, "evicted")),
                java.util.Optional.of(sources -> failing.get() && !scenario.equals("restore-resource")
                    ? PostRedefinitionOutcome.failure(Duration.ZERO, "injected refresh failure")
                    : PostRedefinitionOutcome.success(Duration.ZERO, "refreshed")), () -> false,
                replacements -> {
                    final int attempt = calls.incrementAndGet();
                    if (attempt == 2 && scenario.equals("restore-failed")) {
                        return com.triumphinteractive.reload.agent.RedefinitionResult.failure("rollback rejected");
                    }
                    final var result = service.redefine(replacements);
                    if (attempt == 1 && scenario.equals("restore-thrown")) {
                        throw new IllegalStateException("failure after forward mutation");
                    }
                    return result;
                }, service::findLoadedClass)) {
                Files.writeString(source, "public class Live { public static int value() { return 2; } }");
                Files.writeString(resource, "after");
                if (scenario.equals("restore-failed")) {
                    org.junit.jupiter.api.Assertions.assertThrows(ReloadEngine.UnrecoverableOutputException.class,
                        () -> engine.reloadNow(List.of(source)));
                    assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).isEmpty());
                    return;
                }
                final ReloadOutcome rejected = engine.reloadNow(scenario.equals("restore-resource")
                    ? List.of(source, resource) : List.of(source));
                assertFalse(rejected.applied(), rejected::detail);
                assertEquals(2, calls.get(), "Forward mutation and successful rollback must both run");
                assertEquals(1, live.getMethod("value").invoke(null));
                assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).isPresent(),
                    "Successful rollback must restore previous live evidence");
                failing.set(false);
                Files.writeString(source, "public class Live { public static int value() { return 3; } }");
                final ReloadOutcome next = engine.reloadNow(List.of(source));
                assertTrue(next.applied(), next::detail);
                assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE, next.tier());
                assertTrue(next.detail().contains("compiled 1 of 1 sources"), next::detail);
                assertEquals(3, live.getMethod("value").invoke(null));
            }
        }
    }

    private static void frameworkProbe(final Path directory, final boolean unknown) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("Live.java");
        final Path output = directory.resolve("classes");
        Files.writeString(source, "public class Live { public static int value() { return 1; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> live = Class.forName("Live", true, loader);
            if (unknown) {
                final var recorder = com.triumphinteractive.reload.agent.ClassBytesCache.agentCache().transformer();
                recorder.transform(loader, "Live", live, null, Files.readAllBytes(output.resolve("Live.class")));
            }
            Files.writeString(source, "public class Live { public static int value() { return 2; } }");
            try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                assertTrue(compiler.compile(List.of(source), output).success());
            }
            final var rebuilds = new java.util.concurrent.atomic.AtomicInteger();
            final var mutations = new java.util.concurrent.atomic.AtomicInteger();
            final ContextRebuildHandler handler = new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> sources) { return sources.contains(source); }

                @Override
                public RebuildOutcome rebuild(final List<Path> sources) {
                    assertTrue(sources.contains(source), "Framework must receive the externally published source");
                    rebuilds.incrementAndGet();
                    try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                        assertEquals(2, Class.forName("Live", true, replacement).getMethod("value").invoke(null));
                    } catch (final ReflectiveOperationException | java.io.IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                    return RebuildOutcome.success(Duration.ZERO, "framework rebuilt");
                }
            };
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, java.util.Optional.of(handler),
                java.util.Optional.empty(), java.util.Optional.empty(), () -> true, replacements -> {
                    mutations.incrementAndGet();
                    return com.triumphinteractive.reload.agent.RedefinitionResult.failure("must not mutate");
                }, new com.triumphinteractive.reload.agent.RedefinitionService()::findLoadedClass)) {
                final ReloadOutcome result = engine.reloadNow(List.of(source));
                assertTrue(result.applied(), result::detail);
                assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, result.tier());
                assertEquals(1, rebuilds.get());
                assertEquals(0, mutations.get());
                assertEquals(1, live.getMethod("value").invoke(null));
            }
        }
    }

    private static void structuralProbe(final Path directory, final String scenario) throws Exception {
        final boolean companion = scenario.startsWith("companion-");
        final boolean allow = scenario.endsWith("-allow");
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path source = root.resolve(companion ? "Outer.java" : "Target.java");
        final Path caller = root.resolve("Caller.java");
        final String before = companion
            ? "public class Outer { public static int value() { return 1; } public static class Inner { } }"
            : "public class Target { public static String foo(Object value) { return \"object\"; } }";
        final String after = companion
            ? "public class Outer { public static int value() { return 1; } public static class Inner { public int added; } }"
            : "public class Target { public static String foo(Object value) { return \"object\"; } "
                + "public static String foo(String value) { return \"string\"; } }";
        Files.writeString(source, before);
        Files.writeString(caller, "public class Caller { public static String call() { return "
            + (companion ? "\"unused\"" : "Target.foo(\"text\")") + "; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source, caller), output).success());
        }
        final java.util.concurrent.atomic.AtomicInteger policyCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger mutations = new java.util.concurrent.atomic.AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> target = Class.forName(companion ? "Outer$Inner" : "Target", true, loader);
            Class.forName(companion ? "Outer" : "Caller", true, loader);
            final Class<?> loadedCaller = Class.forName("Caller", true, loader);
            final Object instance = target.getConstructor().newInstance();
            final EngineConfig config = new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader).withEnhancedRedefinitionPolicy(request -> {
                    policyCalls.incrementAndGet();
                    assertTrue(request.classChanges().stream().anyMatch(change -> change.binaryName().equals(target.getName())
                        && change.delta().structural()));
                    return allow;
                });
            try (ReloadEngine engine = new ReloadEngine(config,
                new com.triumphinteractive.reload.core.ReloadListener() {}, java.util.Optional.empty(),
                java.util.Optional.empty(), java.util.Optional.empty(), () -> true, replacements -> {
                    mutations.incrementAndGet();
                    if (!companion) {
                        assertTrue(replacements.containsKey(loadedCaller), "Unchanged caller must be rebound");
                        try (URLClassLoader disk = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                            assertEquals("string", Class.forName("Caller", true, disk).getMethod("call").invoke(null));
                        } catch (final ReflectiveOperationException | java.io.IOException failure) {
                            throw new IllegalStateException(failure);
                        }
                    }
                    return com.triumphinteractive.reload.agent.RedefinitionResult.failure("deliberately refused on stock JVM");
                }, new com.triumphinteractive.reload.agent.RedefinitionService()::findLoadedClass)) {
                Files.writeString(source, after);
                try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                    assertTrue(compiler.compile(List.of(source), output).success());
                }
                if (companion) { Files.writeString(source, after.replace("return 1", "return 2")); }
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertEquals(1, policyCalls.get(), outcome::detail);
                assertFalse(outcome.applied(), "A refused structural redefine must never report stale success");
                assertEquals(allow ? 1 : 0, mutations.get(), "Deny policy must prevent mutation");
                assertTrue(outcome.tier() != com.triumphinteractive.reload.core.ReloadTier.IN_PLACE);
                if (!companion) { assertEquals("object", loadedCaller.getMethod("call").invoke(null)); }
                assertTrue(instance != null);
            }
        }
    }

    private static void lateLoadProbe(final Path directory) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path source = root.resolve("Late.java");
        final Path output = directory.resolve("classes");
        Files.writeString(source, "public class Late { public int value() { return 1; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        final java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicReference<Class<?>> late = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean failRefresh = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null);
             ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                 Duration.ofMillis(10), Duration.ofMillis(10), loader),
                 new com.triumphinteractive.reload.core.ReloadListener() {}, java.util.Optional.empty(),
                 java.util.Optional.empty(), java.util.Optional.of(sources -> failRefresh.get()
                     ? PostRedefinitionOutcome.failure(Duration.ZERO, "injected failure")
                     : PostRedefinitionOutcome.success(Duration.ZERO, "refreshed")), () -> false,
                 new com.triumphinteractive.reload.agent.RedefinitionService()::redefine,
                 (name, target) -> {
                     if (!name.equals("Late") || lookups.incrementAndGet() == 1) {
                         return java.util.Optional.empty();
                     }
                     try {
                         late.set(Class.forName(name, true, target));
                         return java.util.Optional.of(late.get());
                     } catch (final ClassNotFoundException failure) {
                         throw new IllegalStateException(failure);
                     }
                 })) {
            Files.writeString(source, "public class Late { public int value() { return 2; } }");
            assertFalse(engine.reloadNow(List.of(source)).applied());
            final Class<?> type = late.get();
            assertTrue(type != null, "Class must load during publication");
            final Object instance = type.getConstructor().newInstance();
            assertEquals(2, type.getMethod("value").invoke(instance));
            Files.writeString(source, "public class Late { public int value() { return 3; } }");
            assertFalse(engine.reloadNow(List.of(source)).applied());
            assertEquals(2, type.getMethod("value").invoke(instance));
            failRefresh.set(false);
            Files.writeString(source, "public class Late { public int value() { return 4; } }");
            final ReloadOutcome restored = engine.reloadNow(List.of(source));
            assertTrue(restored.applied(), restored::detail);
            assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE, restored.tier());
            assertEquals(4, type.getMethod("value").invoke(instance));
        }
    }
}
