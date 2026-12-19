package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;

final class UnchangedDependentOutputTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unchangedDependentNeverSubmitsExternallyStaleBytes(final boolean externalPublication) throws Exception {
        probe(directory, externalPublication, false);
    }

    static void probe(final Path directory, final boolean externalPublication, final boolean enhanced) throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path parent = Files.writeString(root.resolve("A.java"), "public class A { }");
        final Path child = Files.writeString(root.resolve("B.java"),
            "public class B extends A { public int own() { return 1; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(parent, child), output).success());
        }
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(Files.readAllBytes(output.resolve("B.class"))).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitSource(final String source, final String debug) {
                super.visitSource(source, "engine-owned-debug");
            }
        }, 0);
        final byte[] publishedChild = writer.toByteArray();
        Files.write(output.resolve("B.class"), publishedChild);
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedParent = Class.forName("A", true, loader);
            final Class<?> loadedChild = Class.forName("B", true, loader);
            final Object instance = loadedChild.getConstructor().newInstance();
            assertEquals(1, loadedChild.getMethod("own").invoke(instance));
            final Map<Class<?>, byte[]> submitted = new LinkedHashMap<>();
            final RedefinitionService service = new RedefinitionService();
            final EngineConfig config = new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader).withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() {}, Optional.empty(),
                Optional.empty(), Optional.empty(), () -> true, replacements -> {
                    submitted.putAll(replacements);
                    return enhanced ? service.redefine(replacements)
                        : RedefinitionResult.failure("Portable probe deliberately refuses structural mutation");
                }, service::findLoadedClass)) {
                if (externalPublication) {
                    final Path external = Files.createDirectories(directory.resolve("external"));
                    final Path stale = Files.writeString(external.resolve("B.java"),
                        "public class B extends A { public int own() { return 0; } }");
                    try (IncrementalCompiler compiler = new IncrementalCompiler()) {
                        final CompilationResult compilation = compiler.compile(List.of(parent, stale),
                            external.resolve("classes"));
                        assertTrue(compilation.success());
                        Files.write(output.resolve("B.class"), compilation.classBytes().get("B"));
                    }
                }
                Files.writeString(parent, "public class A { public int added() { return 2; } }");
                final ReloadOutcome outcome = engine.reloadNow(List.of(parent));
                if (enhanced) {
                    assertTrue(outcome.applied(), outcome::detail);
                    assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier(), outcome::detail);
                    assertEquals(2, loadedParent.getMethod("added").invoke(instance));
                } else {
                    assertFalse(outcome.applied(), outcome::detail);
                }
                assertEquals(1, loadedChild.getMethod("own").invoke(instance),
                    "An unchanged dependent must retain its source behavior in the JVM");
                assertTrue(submitted.containsKey(loadedChild), outcome::detail);
                if (!externalPublication) {
                    assertArrayEquals(publishedChild, submitted.get(loadedChild),
                        "Proven engine-owned output must still be reused without compiler metadata churn");
                }
                final Path candidate = Files.createDirectories(directory.resolve("candidate"));
                for (final var entry : submitted.entrySet()) {
                    Files.write(candidate.resolve(entry.getKey().getName() + ".class"), entry.getValue());
                }
                try (URLClassLoader check = new URLClassLoader(new java.net.URL[] {candidate.toUri().toURL()}, null)) {
                    final Class<?> candidateChild = Class.forName("B", true, check);
                    assertEquals(1, candidateChild.getMethod("own").invoke(candidateChild.getConstructor().newInstance()),
                        "Redefinition candidates must not contain externally stale dependent behavior");
                }
            }
        }
    }
}
