package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class InheritedConstantReloadTest {
    @TempDir Path directory;

    @Test
    void addedConstantShadowingAnInheritedValueRecompilesAnnotationOnlyConsumer() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path parent = root.resolve("Parent.java");
        final Path changed = root.resolve("Changed.java");
        final Path annotation = root.resolve("Route.java");
        final Path consumer = root.resolve("Consumer.java");
        final Path output = directory.resolve("classes");
        Files.writeString(parent, "public class Parent { public static final String PATH = \"/v1\"; }");
        Files.writeString(changed, "public class Changed extends Parent {}");
        Files.writeString(annotation, "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
            + "public @interface Route { String value(); }");
        Files.writeString(consumer, "@Route(Changed.PATH) public class Consumer {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(parent, changed, annotation, consumer), output).success());
        }
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Consumer"));
        assertEquals("/v1", route(output));
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> sources) { return true; }

            @Override
            public RebuildOutcome rebuild(final List<Path> sources) {
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
            Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader()),
            new com.triumphinteractive.reload.core.ReloadListener() {}, handler)) {
            Files.writeString(changed,
                "public class Changed extends Parent { public static final String PATH = \"/v2\"; }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("/v2", route(output));
            assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
        }
    }

    private static Object route(final Path output) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final var annotation = Class.forName("Consumer", true, loader).getAnnotations()[0];
            return annotation.annotationType().getMethod("value").invoke(annotation);
        }
    }
}
