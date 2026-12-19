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

final class HierarchyCompilationSafetyTest {
    @TempDir Path directory;

    @Test
    void compileStaticInheritedMethodOwnerDoesNotHideSuperclassRebinding() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path a = Files.writeString(root.resolve("A.groovy"),
            "class A { static String value() { 'A' } }");
        final Path b = Files.writeString(root.resolve("B.groovy"),
            "class B { static String value() { 'B' } }");
        final Path changed = Files.writeString(root.resolve("Changed.groovy"), "class Changed extends A {}");
        final Path caller = Files.writeString(root.resolve("Caller.groovy"),
            "@groovy.transform.CompileStatic class Caller { static String call() { Changed.value() } }");
        compile(List.of(a, b, changed, caller), output);
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        assertFalse(index.dependentsOf("Changed").contains("Caller"),
            "CompileStatic binds the call to A rather than its source qualifier Changed");
        assertTrue(index.dependentsOf("A").contains("Caller"));
        assertEquals("A", call(output));

        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(changed, "class Changed extends B {}");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("B", call(output), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
        }
    }

    @Test
    void startupTextCannotHideLiveSuperclassRebindingOnBodyEdit() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path a = Files.writeString(root.resolve("A.groovy"),
            "class A { static String value() { 'A' } }");
        final Path b = Files.writeString(root.resolve("B.groovy"),
            "class B { static String value() { 'B' } }");
        final String original = "class Changed extends A { String body() { 'before' } }";
        final Path changed = Files.writeString(root.resolve("Changed.groovy"), original);
        final Path caller = Files.writeString(root.resolve("Caller.groovy"),
            "@groovy.transform.CompileStatic class Caller { static String call() { Changed.value() } }");
        compile(List.of(a, b, changed, caller), output);
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        assertFalse(index.dependentsOf("Changed").contains("Caller"));
        assertTrue(index.dependentsOf("A").contains("Caller"));

        final String startupText = original.replace("extends A", "extends B");
        Files.writeString(changed, startupText);
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
            getClass().getClassLoader())) {
            final Class<?> loaded = Class.forName("Changed", true, loader);
            assertEquals("A", loaded.getSuperclass().getName());
            assertEquals("A", loader.loadClass("Caller").getMethod("call").invoke(null));
            final ContextRebuildHandler handler = sources -> RebuildOutcome.success(Duration.ZERO, "rebuilt");
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, handler)) {
                Files.writeString(changed, startupText.replace("'before'", "'after'"));

                final ReloadOutcome outcome = engine.reloadNow(List.of(changed));

                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
                assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
                try (URLClassLoader replacement = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
                    getClass().getClassLoader())) {
                    final Class<?> type = replacement.loadClass("Changed");
                    assertEquals("B", type.getSuperclass().getName());
                    assertEquals("after", type.getMethod("body").invoke(type.getConstructor().newInstance()));
                    assertEquals("B", replacement.loadClass("Caller").getMethod("call").invoke(null));
                }
            }
        }
    }

    @Test
    void inheritedMemberTypeConstantRebindsAnnotationOnSuperclassChange() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path a = Files.writeString(root.resolve("A.java"),
            "public class A { public static class Flags { public static final String VALUE = \"A\"; } }");
        final Path b = Files.writeString(root.resolve("B.java"),
            "public class B { public static class Flags { public static final String VALUE = \"B\"; } }");
        final Path changed = Files.writeString(root.resolve("Changed.java"), "public class Changed extends A {}");
        final Path route = Files.writeString(root.resolve("Route.java"),
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                + "public @interface Route { String value(); }");
        final Path consumer = Files.writeString(root.resolve("Consumer.java"),
            "@Route(Changed.Flags.VALUE) public class Consumer {}");
        compile(List.of(a, b, changed, route, consumer), output);
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Consumer"));
        assertEquals("A", annotationValue(output));

        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(changed, "public class Changed extends B {}");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("B", annotationValue(output), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 5 of 5 sources"), outcome::detail);
        }
    }

    @Test
    void staticPropertyAdditionRecompilesInheritedAccessorCaller() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path a = Files.writeString(root.resolve("A.groovy"),
            "class A { static String getValue() { 'A' } }");
        final Path changed = Files.writeString(root.resolve("Changed.groovy"), "class Changed extends A {}");
        final Path caller = Files.writeString(root.resolve("Caller.groovy"),
            "@groovy.transform.CompileStatic class Caller { static String call() { Changed.value } }");
        final Path unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}");
        compile(List.of(a, changed, caller, unrelated), output);
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Caller"));
        assertEquals("A", call(output));

        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(changed,
                "class Changed extends A { static String value = 'B'; static String getValue() { 'B' } }");
            final Path fresh = directory.resolve("fresh-classes");
            compile(List.of(a, changed, caller, unrelated), fresh);
            assertEquals("B", call(fresh), "clean full compilation");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("B", call(output), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
        }
    }

    @Test
    void fieldShadowingInheritedMemberTypeVetoesInvalidAnnotation() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path a = Files.writeString(root.resolve("A.java"),
            "public class A { public static class Flags { public static final String VALUE = \"A\"; } }");
        final Path changed = Files.writeString(root.resolve("Changed.java"), "public class Changed extends A {}");
        final Path route = Files.writeString(root.resolve("Route.java"),
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                + "public @interface Route { String value(); }");
        final Path consumer = Files.writeString(root.resolve("Consumer.java"),
            "@Route(Changed.Flags.VALUE) public class Consumer {}");
        final List<Path> sources = List.of(a, changed, route, consumer);
        compile(sources, output);
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Consumer"));
        final byte[] before = Files.readAllBytes(output.resolve("Changed.class"));

        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(changed,
                "public class Changed extends A { public static A.Flags Flags = new A.Flags(); }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("Complete application compilation failed"), outcome::detail);
            org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(output.resolve("Changed.class")));
            assertEquals("A", annotationValue(output));
        }
    }

    private void compile(final List<Path> sources, final Path output) throws Exception {
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(sources, output, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
        }
    }

    @Test
    void methodOnlyAdditionRebindsInheritedCompileStaticCall() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path a = Files.writeString(root.resolve("A.groovy"),
            "class A { static String value() { 'A' } }");
        final Path changed = Files.writeString(root.resolve("Changed.groovy"), "class Changed extends A {}");
        final Path caller = Files.writeString(root.resolve("Caller.groovy"),
            "@groovy.transform.CompileStatic class Caller { static String call() { Changed.value() } }");
        final Path unrelated = Files.writeString(root.resolve("Unrelated.groovy"),
            "import static java.lang.Math.PI\nclass Unrelated { double pi() { PI } }");
        compile(List.of(a, changed, caller, unrelated), output);
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Caller"));
        assertEquals("A", call(output));
        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(changed, "class Changed extends A { static String value() { 'B' } }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("B", call(output), outcome::detail);
            assertTrue(outcome.detail().contains("compiled 4 of 4 sources"), outcome::detail);
        }
    }

    @Test
    void baseFieldCollidingWithSubclassMemberTypeVetoesInvalidAnnotation() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path base = Files.writeString(root.resolve("Base.java"), "public class Base {}");
        final Path sub = Files.writeString(root.resolve("Sub.java"),
            "public class Sub extends Base { public static class Flags { public static final String VALUE = \"A\"; } }");
        final Path route = Files.writeString(root.resolve("Route.java"),
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                + "public @interface Route { String value(); }");
        final Path consumer = Files.writeString(root.resolve("Consumer.java"),
            "@Route(Sub.Flags.VALUE) public class Consumer {}");
        final Path unrelated = Files.writeString(root.resolve("Unrelated.java"),
            "import static java.lang.Math.PI; public class Unrelated { double pi() { return PI; } }");
        compile(List.of(base, sub, route, consumer, unrelated), output);
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Sub").contains("Consumer"));
        final byte[] before = Files.readAllBytes(output.resolve("Base.class"));
        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(base, "public class Base { public Sub.Flags Flags; }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(base));
            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("Complete application compilation failed"), outcome::detail);
            org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(output.resolve("Base.class")));
            assertEquals("A", annotationValue(output));
        }
    }

    @Test
    void fieldShadowingOwnMemberTypeVetoesInvalidAnnotation() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final String declaration = "public class Changed { public static class Flags { "
            + "public static final String VALUE = \"A\"; } ";
        final Path changed = Files.writeString(root.resolve("Changed.java"), declaration + "}");
        final Path route = Files.writeString(root.resolve("Route.java"),
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                + "public @interface Route { String value(); }");
        final Path consumer = Files.writeString(root.resolve("Consumer.java"),
            "@Route(Changed.Flags.VALUE) public class Consumer {}");
        final Path unrelated = Files.writeString(root.resolve("Unrelated.java"),
            "import static java.lang.Math.PI; public class Unrelated { double pi() { return PI; } }");
        compile(List.of(changed, route, consumer, unrelated), output);
        assertFalse(PublishedReferenceIndex.scan(output).dependentsOf("Changed").contains("Consumer"));
        final byte[] before = Files.readAllBytes(output.resolve("Changed.class"));
        try (ReloadEngine engine = engine(root, output)) {
            Files.writeString(changed, declaration + "public Flags Flags; }");
            final ReloadOutcome outcome = engine.reloadNow(List.of(changed));
            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("Complete application compilation failed"), outcome::detail);
            org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(output.resolve("Changed.class")));
            assertEquals("A", annotationValue(output));
        }
    }

    private ReloadEngine engine(final Path root, final Path output) {
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> sources) { return true; }

            @Override
            public RebuildOutcome rebuild(final List<Path> sources) {
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        return new ReloadEngine(new EngineConfig(List.of(root), output,
            Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader()),
            new com.triumphinteractive.reload.core.ReloadListener() {}, handler);
    }

    private static Object call(final Path output) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
            HierarchyCompilationSafetyTest.class.getClassLoader())) {
            return loader.loadClass("Caller").getMethod("call").invoke(null);
        }
    }

    private static Object annotationValue(final Path output) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final var annotation = loader.loadClass("Consumer").getAnnotations()[0];
            return annotation.annotationType().getMethod("value").invoke(annotation);
        }
    }
}
