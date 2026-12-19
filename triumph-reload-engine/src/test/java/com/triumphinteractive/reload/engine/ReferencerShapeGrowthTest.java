package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ReferencerShapeGrowthTest {
    @TempDir Path directory;

    @Test
    void loadedGroovyReferencerCacheFieldDoesNotExpandToUnrelatedSource() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("cache-src"));
        final Path output = directory.resolve("cache-classes");
        final Path target = root.resolve("Target.groovy");
        final Path caller = root.resolve("Caller.groovy");
        final Path unrelated = root.resolve("Unrelated.groovy");
        final String original = "@groovy.transform.CompileStatic class Target { String value() { 'one' } }";
        Files.writeString(target, original);
        Files.writeString(caller, "@groovy.transform.CompileStatic class Caller { String call() { new Target().value() } }");
        Files.writeString(unrelated, "class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, caller, unrelated), output, getClass().getClassLoader()).success());
        }
        final Path published = output.resolve("Caller.class");
        final var writer = new org.objectweb.asm.ClassWriter(0);
        new org.objectweb.asm.ClassReader(Files.readAllBytes(published)).accept(writer, 0);
        writer.visitField(org.objectweb.asm.Opcodes.ACC_PRIVATE | org.objectweb.asm.Opcodes.ACC_STATIC
            | org.objectweb.asm.Opcodes.ACC_SYNTHETIC, "$staticClassInfo$",
            "Lorg/codehaus/groovy/reflection/ClassInfo;", null, null).visitEnd();
        Files.write(published, writer.toByteArray());
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            final Class<?> loadedCaller = Class.forName("Caller", true, loader);
            final ContextRebuildHandler handler = new ContextRebuildHandler() {
                @Override public boolean requiresRebuild(final List<Path> changed) { return true; }
                @Override public RebuildOutcome rebuild(final List<Path> changed) {
                    return RebuildOutcome.success(Duration.ZERO, "rebuilt");
                }
            };
            try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, java.util.Optional.of(handler),
                java.util.Optional.empty(), java.util.Optional.empty(), () -> false,
                replacements -> { throw new AssertionError("Context rebuild expected"); },
                (name, targetLoader) -> java.util.Optional.ofNullable(name.equals("Caller") ? loadedCaller : null),
                ReloadEngine.defaultFileOperations())) {
                Files.writeString(target, original.replace("String value()", "String added() { 'added' }; String value()"));
                final ReloadOutcome result = engine.reloadNow(List.of(target));
                assertTrue(result.applied(), result::detail);
                assertTrue(result.detail().contains("compiled 2 of 3 sources"), result::detail);
            }
        }
    }

    @Test
    void structuralCompilationPrefetchesAllFortyReferencersInOneBatch() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("batch-src"));
        final Path output = directory.resolve("batch-classes");
        final Path target = root.resolve("Target.groovy");
        final String original = "@groovy.transform.CompileStatic class Target { String foo(Object value) { 'object' } }";
        Files.writeString(target, original);
        final var sources = new java.util.ArrayList<Path>();
        sources.add(target);
        for (int index = 0; index < 40; index++) {
            final Path wrapper = root.resolve("Wrapper" + index + ".groovy");
            Files.writeString(wrapper, "@groovy.transform.CompileStatic class Wrapper" + index
                + " { @Delegate Target target = new Target() }");
            sources.add(wrapper);
        }
        final Path unrelated = root.resolve("Unrelated.groovy");
        Files.writeString(unrelated, "class Unrelated {}");
        sources.add(unrelated);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final var result = compiler.compile(sources, output, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
        }
        final var batches = new java.util.ArrayList<java.util.Set<String>>();
        final var lookup = LoadedClassLookup.batch((names, loader) -> {
            batches.add(java.util.Set.copyOf(names));
            return java.util.Map.of();
        });
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> changed) { return true; }

            @Override
            public RebuildOutcome rebuild(final List<Path> changed) {
                return RebuildOutcome.success(Duration.ZERO, "rebuilt");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(new EngineConfig(List.of(root), output,
            Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader()),
            new com.triumphinteractive.reload.core.ReloadListener() {}, java.util.Optional.of(handler),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty(), () -> false,
            replacements -> { throw new AssertionError("No loaded classes may be mutated"); }, lookup,
            ReloadEngine.defaultFileOperations())) {
            Files.writeString(target, original.substring(0, original.length() - 1)
                + "\nString foo(String value) { 'string' } }");
            final var result = engine.reloadNow(List.of(target));
            assertTrue(result.applied(), result::detail);
            assertTrue(result.detail().contains("compiled 41 of 42 sources"), result::detail);
            assertEquals(2, batches.size(), batches::toString);
            assertEquals(40, batches.get(1).size(), batches::toString);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delegateGainingAnOverloadRecompilesItsUnchangedStaticCaller(final boolean includeUnchangedWrapper)
        throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path target = root.resolve("Target.groovy");
        final Path wrapper = root.resolve("Wrapper.groovy");
        final Path caller = root.resolve("Caller.groovy");
        final Path unrelated = root.resolve("Unrelated.groovy");
        final Path output = directory.resolve("classes");
        final String original = "@groovy.transform.CompileStatic class Target { "
            + "String foo(Object value) { 'object' } }";
        Files.writeString(target, original);
        Files.writeString(wrapper, "@groovy.transform.CompileStatic class Wrapper { "
            + "@Delegate Target target = new Target() }");
        Files.writeString(caller, "@groovy.transform.CompileStatic class Caller { "
            + "static String call() { new Wrapper().foo('text') } }");
        Files.writeString(unrelated, "class Unrelated {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(target, wrapper, caller, unrelated), output,
                getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        assertEquals("object", call(output));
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
            Files.writeString(target, original.substring(0, original.length() - 1)
                + "\nString foo(String value) { 'string' } }");
            final ReloadOutcome outcome = engine.reloadNow(includeUnchangedWrapper ? List.of(target, wrapper) : List.of(target));
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("string", call(output));
            assertTrue(outcome.detail().contains("compiled 3 of 4 sources"), outcome::detail);
        }
    }

    private Object call(final Path output) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()},
            getClass().getClassLoader())) {
            return Class.forName("Caller", true, loader).getMethod("call").invoke(null);
        }
    }
}
