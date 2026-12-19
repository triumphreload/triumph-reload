package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.core.ReloadListener;

final class UnloadedReferencerProvenanceTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"committed", "committed-invalid", "unknown", "unknown-invalid",
        "missing", "missing-invalid"})
    void unloadedReferencerCannotHideAnInlinedConstantChange(final String scenario) throws Exception {
        final boolean invalid = scenario.endsWith("invalid");
        final boolean unknown = scenario.startsWith("unknown");
        final boolean missing = scenario.startsWith("missing");
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path target = Files.writeString(root.resolve("A.java"),
            "public class A { public static String value(Object input) { return \"object\"; } }");
        final Path referencer = Files.writeString(root.resolve("B.java"),
            referencerSource("/v1"));
        final Path consumer = Files.writeString(root.resolve("C.java"), "@Route(B.PATH) public class C {}");
        final Path annotation = Files.writeString(root.resolve("Route.java"),
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                + "public @interface Route { String value(); }");
        final Path unrelated = Files.writeString(root.resolve("Unrelated.java"), "public class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, referencer, consumer, annotation, unrelated), output).success());
        }
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("B").contains("C"));
        final byte[] previousConsumer = Files.readAllBytes(output.resolve("C.class"));
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedTarget = Class.forName("A", true, loader);
            assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(loadedTarget).isPresent());
            if (unknown) {
                Files.writeString(referencer, referencerSource("/v2"));
                try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                    assertTrue(compiler.compile(List.of(referencer), output).success());
                }
            }
            final AtomicInteger rebuilds = new AtomicInteger();
            final ContextRebuildHandler handler = new ContextRebuildHandler() {
                @Override
                public boolean requiresRebuild(final List<Path> sources) { return true; }

                @Override
                public RebuildOutcome rebuild(final List<Path> sources) {
                    rebuilds.incrementAndGet();
                    if (!invalid) {
                        try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
                            final var route = Class.forName("C", true, replacement).getAnnotations()[0];
                            assertEquals("/v2", route.annotationType().getMethod("value").invoke(route),
                                "A successful rebuild must not retain the consumer's old inlined constant");
                        } catch (final ReflectiveOperationException | java.io.IOException failure) {
                            throw new IllegalStateException(failure);
                        }
                    }
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            };
            final RedefinitionService redefinition = new RedefinitionService();
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader), new ReloadListener() {},
                Optional.of(handler), Optional.empty(), Optional.empty(), () -> false,
                replacements -> { throw new AssertionError("Context rebuild expected"); },
                redefinition::findLoadedClass)) {
                Files.writeString(target, "public class A { public static String value(Object input) { return \"object\"; } "
                    + "public static String value(String input) { return \"string\"; } }");
                Files.writeString(referencer, referencerSource("/v2"));
                try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                    assertTrue(compiler.compile(List.of(target, referencer), output).success());
                }
                if (missing) { Files.delete(output.resolve("B.class")); }
                final byte[] publishedTarget = Files.readAllBytes(output.resolve("A.class"));
                if (invalid) { Files.writeString(unrelated, "public class Unrelated { invalid syntax }"); }
                final ReloadOutcome result = engine.reloadNow(List.of(target));
                if (invalid) {
                    assertFalse(result.applied(), "Failed complete compilation must veto rebuild: " + result.detail());
                    assertTrue(result.detail().contains("Complete application compilation failed"), result::detail);
                    assertEquals(0, rebuilds.get());
                    assertArrayEquals(previousConsumer, Files.readAllBytes(output.resolve("C.class")));
                    assertArrayEquals(publishedTarget, Files.readAllBytes(output.resolve("A.class")));
                    if (missing) { assertFalse(Files.exists(output.resolve("B.class"))); }
                } else {
                    assertTrue(result.applied(), result::detail);
                    assertTrue(result.detail().contains("compiled 5 of 5 sources"), result::detail);
                    assertEquals(1, rebuilds.get());
                }
            }
        }
    }

    private static String referencerSource(final String path) {
        return "public class B { public static final String PATH = \"" + path
            + "\"; public static String call() { return A.value(\"text\"); } }";
    }
}
