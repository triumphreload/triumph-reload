package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class MissingEvidenceRebuildTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingEvidenceUsesTheContextTransaction(final boolean referencer) throws Exception {
        probe(Boolean.toString(referencer));
    }

    @org.junit.jupiter.api.Test
    void missingEvidenceOverloadRecompilesTheCallerBeforeRebuild() throws Exception {
        probe("overload");
    }

    @org.junit.jupiter.api.Test
    void unknownLiveConstantOwnerPublishedBeforeEngineRecompilesAnnotationConsumer() throws Exception {
        probe("constant");
    }

    @org.junit.jupiter.api.Test
    void failedFullCompilationVetoesRebuildWithUnknownEvidence() throws Exception {
        probe("constant-invalid");
    }

    @ParameterizedTest
    @ValueSource(strings = {"constant-unloaded", "constant-unloaded-invalid",
        "constant-unloaded-committed", "constant-unloaded-committed-invalid",
        "constant-unloaded-unavailable", "constant-unloaded-body",
        "constant-unloaded-committed-missing", "constant-unloaded-committed-missing-invalid"})
    void unloadedOwnerRequiresProvenDependencyBaseline(final String scenario) throws Exception {
        probe(scenario);
    }

    private void probe(final String scenario) throws Exception {
        final Path log = directory.resolve("probe.log");
        final Process process = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("triumph.testClasspath"), getClass().getName(),
            directory.toString(), scenario)
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (final java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            });
        } finally {
            process.destroyForcibly();
        }
    }

    public static void main(final String[] arguments) throws Exception {
        if (arguments[1].startsWith("constant")) {
            constantProbe(Path.of(arguments[0]), arguments[1]);
            return;
        }
        final Path root = Files.createDirectories(Path.of(arguments[0]).resolve("src"));
        final Path output = root.resolveSibling("classes");
        final Path target = root.resolve("Target.java");
        final Path caller = root.resolve("Caller.java");
        final Path unrelated = root.resolve("Unrelated.java");
        final boolean referencer = Boolean.parseBoolean(arguments[1]);
        final boolean overload = arguments[1].equals("overload");
        Files.writeString(target, "public class Target { public static int value() { return 1; } "
            + (overload ? "public int foo(Object value) { return 1; }" : "") + " }");
        Files.writeString(caller, "public class Caller { public static int value() { return "
            + (overload ? "new Target().foo(\"text\")" : "Target.value()") + "; } }");
        Files.writeString(unrelated, "public class Unrelated { }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, caller, unrelated), output).success());
        }
        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicInteger redefinitions = new AtomicInteger();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loaded = Class.forName(referencer ? "Caller" : "Target", true, loader);
            final ContextRebuildHandler handler = new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> sources) { return true; }

                @Override
                public RebuildOutcome rebuild(final List<Path> sources) {
                    rebuilds.incrementAndGet();
                    try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                        assertEquals(2, Class.forName("Target", true, replacement).getMethod("value").invoke(null));
                        if (overload) {
                            assertEquals(2, Class.forName("Caller", true, replacement).getMethod("value").invoke(null),
                                "The unchanged caller must bind to the newly added String overload");
                        }
                    } catch (final ReflectiveOperationException | java.io.IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            };
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, Optional.of(handler), Optional.empty(),
                Optional.empty(), () -> true, replacements -> {
                    redefinitions.incrementAndGet();
                    return com.triumphinteractive.reload.agent.RedefinitionResult.success(replacements.size(), Duration.ZERO);
                }, (name, definingLoader) -> name.equals(loaded.getName()) ? Optional.of(loaded) : Optional.empty())) {
                Files.writeString(target, "public class Target { public static int value() { return 2; } "
                    + (referencer ? "public static int added() { return 3; }" : "")
                    + (overload ? "public int foo(Object value) { return 1; } public int foo(String value) { return 2; }" : "") + " }");
                final ReloadOutcome result = engine.reloadNow(List.of(target));
                assertTrue(result.applied(), result::detail);
                assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, result.tier());
                assertEquals(1, rebuilds.get());
                assertEquals(0, redefinitions.get());
            }
        }
    }

    private static void constantProbe(final Path directory, final String scenario) throws Exception {
        final boolean invalid = scenario.endsWith("invalid");
        final boolean unloaded = scenario.contains("unloaded");
        final boolean committed = scenario.contains("committed");
        final boolean body = scenario.endsWith("body");
        final boolean unavailable = scenario.endsWith("unavailable");
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path target = root.resolve("Target.java");
        final Path annotation = root.resolve("Route.java");
        final Path consumer = root.resolve("Consumer.java");
        final Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(target, "public class Target { public static final String PATH = \"/v1\"; "
            + "public static int value() { return 1; } }");
        Files.writeString(annotation, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
            + "public @interface Route { String value(); }");
        Files.writeString(consumer, "@Route(Target.PATH) public class Consumer {}");
        Files.writeString(unrelated, "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, annotation, consumer, unrelated), output).success());
        }
        final AtomicInteger mutations = new AtomicInteger();
        final AtomicInteger rebuilds = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean rebuildRequired =
            new java.util.concurrent.atomic.AtomicBoolean(!committed && !body);
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> live = Class.forName(unloaded ? "Consumer" : "Target", true, loader);
            assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(live).isEmpty());
            assertEquals("/v1", route(loader));
            final String edited = "public class Target { public static final String PATH = \""
                + (body ? "/v1" : "/v2") + "\"; public static int value() { return 2; } }";
            if (!committed && !body) {
                Files.writeString(target, edited);
                try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                    assertTrue(compiler.compile(List.of(target), output).success());
                }
            }
            org.junit.jupiter.api.Assertions.assertFalse(
                PublishedReferenceIndex.scan(output).dependentsOf("Target").contains("Consumer"));
            final ContextRebuildHandler handler = new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> sources) { return rebuildRequired.get(); }

                @Override
                public RebuildOutcome rebuild(final List<Path> sources) {
                    rebuilds.incrementAndGet();
                    try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                        if (!invalid) {
                            assertEquals("/v2", route(replacement), "Inlined annotations must match the replacement constant");
                        }
                    } catch (final ReflectiveOperationException | java.io.IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            };
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, unavailable ? Optional.empty() : Optional.of(handler), Optional.empty(),
                Optional.empty(), () -> true, replacements -> {
                    mutations.incrementAndGet();
                    return com.triumphinteractive.reload.agent.RedefinitionResult.failure("must not mutate");
                 }, (name, definingLoader) -> name.equals(live.getName()) ? Optional.of(live) : Optional.empty())) {
                if (committed || body) {
                    final ReloadOutcome baseline = engine.reloadNow(List.of(target));
                    assertTrue(baseline.applied(), baseline::detail);
                    assertTrue(baseline.detail().contains("compiled 1 of 4 sources"), baseline::detail);
                    rebuilds.set(0);
                    mutations.set(0);
                    Files.writeString(target, edited);
                    if (committed) {
                        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                            assertTrue(compiler.compile(List.of(target), output).success());
                        }
                    }
                }
                final byte[] published = Files.readAllBytes(output.resolve("Target.class"));
                final byte[] publishedConsumer = Files.readAllBytes(output.resolve("Consumer.class"));
                rebuildRequired.set(!body);
                if (invalid) { Files.writeString(unrelated, "public class Unrelated { invalid syntax }"); }
                if (scenario.contains("missing")) { Files.delete(output.resolve("Target.class")); }
                final ReloadOutcome result = engine.reloadNow(List.of(target));
                if (invalid) {
                    org.junit.jupiter.api.Assertions.assertFalse(result.applied(), result::detail);
                    assertTrue(result.detail().contains("Complete application compilation failed"), result::detail);
                    assertEquals(0, rebuilds.get());
                    assertEquals(0, mutations.get());
                    if (scenario.contains("missing")) {
                        org.junit.jupiter.api.Assertions.assertFalse(Files.exists(output.resolve("Target.class")));
                    } else {
                        org.junit.jupiter.api.Assertions.assertArrayEquals(published,
                            Files.readAllBytes(output.resolve("Target.class")));
                    }
                    org.junit.jupiter.api.Assertions.assertArrayEquals(publishedConsumer,
                        Files.readAllBytes(output.resolve("Consumer.class")));
                    assertEquals("/v1", route(loader));
                    return;
                }
                if (body) {
                    assertTrue(result.applied(), result::detail);
                    assertTrue(result.detail().contains("compiled 1 of 4 sources"), result::detail);
                    assertEquals(com.triumphinteractive.reload.core.ReloadTier.IN_PLACE, result.tier());
                    assertEquals(0, rebuilds.get());
                    assertEquals(0, mutations.get());
                    try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                        assertEquals(2, Class.forName("Target", true, replacement).getMethod("value").invoke(null));
                    }
                    return;
                }
                if (unavailable) {
                    org.junit.jupiter.api.Assertions.assertFalse(result.applied(), result::detail);
                    assertTrue(result.detail().contains("compiled 4 of 4 sources"), result::detail);
                    assertEquals(0, mutations.get());
                    org.junit.jupiter.api.Assertions.assertArrayEquals(publishedConsumer,
                        Files.readAllBytes(output.resolve("Consumer.class")));
                    return;
                }
                assertTrue(result.applied(), result::detail);
                assertTrue(result.detail().contains("compiled 4 of 4 sources"), result::detail);
                assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, result.tier());
                assertEquals(1, rebuilds.get());
                assertEquals(0, mutations.get());
                assertEquals("/v1", route(loader));
                if (!unloaded) { assertEquals("/v1", live.getField("PATH").get(null)); }
            }
        }
    }

    private static Object route(final ClassLoader loader) throws ReflectiveOperationException {
        final var route = Class.forName("Consumer", true, loader).getAnnotations()[0];
        return route.annotationType().getMethod("value").invoke(route);
    }
}
