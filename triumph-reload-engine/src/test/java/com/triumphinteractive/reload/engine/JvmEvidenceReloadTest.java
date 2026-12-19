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

final class JvmEvidenceReloadTest {
    @TempDir Path directory;

    @Test
    void startupProvenanceCannotCertifyAnExternallyPublishedCompanion() throws Exception {
        probe("eager");
    }

    @Test
    void failedRebuildCannotPromoteStartupBytesForALateLoadedCompanion() throws Exception {
        probe("deferred");
    }

    @Test
    void unknownLiveBytesNeverRollBackToExternalPublishedBytes() throws Exception {
        probe("unknown");
    }

    @Test
    void sameBinaryNameInAnotherLoaderCannotInheritLiveOrRollbackEvidence() throws Exception {
        probe("loaders");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "premain", "agentmain", "ineligible-first", "eligible-failed-first", "race"})
    void rejectedDuplicateOfPreinstallationClassNeverBecomesLiveEvidence(final String entryPoint) throws Exception {
        probe(entryPoint);
    }

    private void probe(final String scenario) throws Exception {
        final Path log = directory.resolve("probe.log");
        String agent = System.getProperty("triumph.testAgentJar");
        if (helperScenario(scenario)) {
            final java.util.jar.Manifest manifest = new java.util.jar.Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Premain-Class", PreinstallationAgent.class.getName());
            manifest.getMainAttributes().putValue("Can-Retransform-Classes", "true");
            final Path helper = directory.resolve("preinstallation-agent.jar");
            try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(helper), manifest)) {
                jar.finish();
            }
            agent = helper + "=" + scenario + "," + directory;
        }
        final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-javaagent:" + agent, "-cp",
            System.getProperty("triumph.testClasspath"), getClass().getName(), directory.toString(), scenario)
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "JVM evidence probe timed out");
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (final java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            });
        } finally {
            process.destroyForcibly();
        }
    }

    public static void main(final String[] arguments) throws Exception {
        if (helperScenario(arguments[1])) { return; }
        final Path directory = Path.of(arguments[0]);
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path source = root.resolve("Outer.java");
        write(source, 1, 1, false);
        compile(root, source, output);
        if (arguments[1].equals("unknown") || arguments[1].equals("loaders")) {
            unknownProbe(root, source, output, arguments[1].equals("loaders"));
            return;
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final java.util.concurrent.atomic.AtomicReference<Class<?>> inner = new java.util.concurrent.atomic.AtomicReference<>();
            final boolean deferred = arguments[1].equals("deferred");
            if (!deferred) {
                inner.set(Class.forName("Outer$Inner", true, loader));
                assertEquals(1, value(inner.get()));
                write(source, 1, 2, false);
                compile(root, source, output);
            }
            try (ReloadEngine engine = new ReloadEngine(config(root, output, loader),
                new com.triumphinteractive.reload.core.ReloadListener() {}, paths -> {
                    try { inner.set(Class.forName("Outer$Inner", true, loader)); }
                    catch (final ClassNotFoundException failure) { throw new IllegalStateException(failure); }
                    return RebuildOutcome.failure(Duration.ZERO, "injected rebuild failure");
                })) {
                if (deferred) {
                    write(source, 1, 2, true);
                    assertFalse(engine.reloadNow(List.of(source)).applied());
                    assertEquals(2, value(inner.get()));
                }
                write(source, 3, deferred ? 1 : 2, false);
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(deferred ? 1 : 2, value(inner.get()));
            }
        }
    }

    private static void unknownProbe(final Path root, final Path source, final Path output,
        final boolean twoLoaders) throws Exception {
        final byte[] original = Files.readAllBytes(output.resolve("Outer.class"));
        try (URLClassLoader first = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> unknown = new UnobservedLoader().define(original);
            assertEquals(1, value(unknown));
            final Class<?> observed = twoLoaders ? Class.forName("Outer", true, first) : null;
            if (twoLoaders) {
                try (ReloadEngine engine = new ReloadEngine(config(root, output, first),
                    new com.triumphinteractive.reload.core.ReloadListener() {})) {
                    write(source, 2, 1, false);
                    assertTrue(engine.reloadNow(List.of(source)).applied());
                    assertEquals(2, value(observed));
                    final LiveClassBytes evidence = new LiveClassBytes();
                    org.junit.jupiter.api.Assertions.assertNotNull(evidence.rollbackBytes(observed));
                    org.junit.jupiter.api.Assertions.assertNull(evidence.rollbackBytes(unknown));
                }
            } else {
                write(source, 2, 1, false);
                compile(root, source, output);
            }
            try (ReloadEngine engine = new ReloadEngine(config(root, output, unknown.getClassLoader()),
                new com.triumphinteractive.reload.core.ReloadListener() {},
                paths -> RebuildOutcome.failure(Duration.ZERO, "unexpected rebuild"),
                paths -> EvictionOutcome.success(0, Duration.ZERO, "unused"),
                paths -> PostRedefinitionOutcome.failure(Duration.ZERO, "injected refresh failure"))) {
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                assertFalse(outcome.applied());
                assertTrue(outcome.detail().contains("unexpected rebuild"), outcome::detail);
                assertEquals(1, value(unknown));
                if (twoLoaders) { assertEquals(2, value(observed)); }
            }
        }
    }

    private static int value(final Class<?> type) throws Exception {
        return (Integer) type.getMethod("value").invoke(null);
    }

    private static boolean helperScenario(final String scenario) {
        return List.of("premain", "agentmain", "ineligible-first", "eligible-failed-first", "race").contains(scenario);
    }

    private static EngineConfig config(final Path root, final Path output, final ClassLoader loader) {
        return new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10), loader);
    }

    private static void write(final Path source, final int outer, final int inner, final boolean added) throws Exception {
        Files.writeString(source, "public class Outer { public static int value() { return " + outer + "; } "
            + (added ? "public void added() {} " : "")
            + "public static class Inner { public static int value() { return " + inner + "; } } }");
    }

    private static void compile(final Path root, final Path source, final Path output) throws Exception {
        final Path snapshot = root.resolveSibling("provenance-snapshot");
        CompilationProvenance.capture(List.of(root), output, snapshot);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        CompilationProvenance.publish(List.of(root), output, snapshot);
    }

    public static final class PreinstallationAgent {
        public static void premain(final String arguments, final java.lang.instrument.Instrumentation instrumentation)
            throws Exception {
            final String[] parts = arguments.split(",", 2);
            final Path directory = Path.of(parts[1]);
            final Path source = directory.resolve("Preloaded.java");
            Files.writeString(source, "public class Preloaded { public int value() { return 1; } }");
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", directory.toString(), source.toString()));
            final byte[] first = Files.readAllBytes(directory.resolve("Preloaded.class"));
            final java.security.ProtectionDomain domain = new java.security.ProtectionDomain(
                new java.security.CodeSource(directory.toUri().toURL(), (java.security.cert.Certificate[]) null), null);
            final PreloadedLoader loader = new PreloadedLoader(domain);
            final Class<?> type;
            if (parts[0].equals("race")) {
                final var entered = new java.util.concurrent.CountDownLatch(1);
                final var release = new java.util.concurrent.CountDownLatch(1);
                final java.lang.instrument.ClassFileTransformer predecessor = new java.lang.instrument.ClassFileTransformer() {
                    @Override
                    public byte[] transform(final ClassLoader definingLoader, final String name, final Class<?> redefined,
                        final java.security.ProtectionDomain protectionDomain, final byte[] bytes) {
                        if (definingLoader == loader && "Preloaded".equals(name)) {
                            entered.countDown();
                            try {
                                assertTrue(release.await(10, java.util.concurrent.TimeUnit.SECONDS));
                            } catch (final InterruptedException failure) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(failure);
                            }
                        }
                        return null;
                    }
                };
                instrumentation.addTransformer(predecessor, false);
                final var definition = java.util.concurrent.CompletableFuture.supplyAsync(() -> loader.define(first));
                try {
                    assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
                    com.triumphinteractive.reload.agent.TriumphAgent.premain(null, instrumentation);
                } finally {
                    release.countDown();
                }
                type = definition.get(10, java.util.concurrent.TimeUnit.SECONDS);
                instrumentation.removeTransformer(predecessor);
            } else if (parts[0].equals("ineligible-first") || parts[0].equals("eligible-failed-first")) {
                com.triumphinteractive.reload.agent.TriumphAgent.premain(null, instrumentation);
                if (parts[0].equals("eligible-failed-first")) {
                    final byte[] invalid = first.clone();
                    invalid[6] = 3;
                    invalid[7] = (byte) 232;
                    org.junit.jupiter.api.Assertions.assertThrows(LinkageError.class, () -> loader.define(invalid));
                    org.junit.jupiter.api.Assertions.assertArrayEquals(invalid,
                        com.triumphinteractive.reload.agent.ClassBytesCache.agentCache()
                            .get(loader, "Preloaded").orElseThrow());
                }
                type = loader.define(first, new java.security.ProtectionDomain(null, null));
                assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(type).isEmpty(),
                    "An eligible failed attempt followed by an ineligible success must not supply never-live bytes");
            } else {
                type = loader.define(first);
                if (parts[0].equals("premain")) {
                    com.triumphinteractive.reload.agent.TriumphAgent.premain(null, instrumentation);
                } else {
                    com.triumphinteractive.reload.agent.TriumphAgent.agentmain(null, instrumentation);
                }
            }
            Files.writeString(source, "public class Preloaded { public int value() { return 2; } }");
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", directory.toString(), source.toString()));
            final byte[] second = Files.readAllBytes(directory.resolve("Preloaded.class"));
            org.junit.jupiter.api.Assertions.assertThrows(LinkageError.class, () -> loader.define(second));
            assertEquals(1, type.getMethod("value").invoke(type.getConstructor().newInstance()));
            assertTrue(com.triumphinteractive.reload.agent.DefinedClassBytes.get(type).isEmpty(),
                "Rejected duplicate must not promote preinstallation classes to live evidence");
        }
    }

    private static final class PreloadedLoader extends ClassLoader {
        private final java.security.ProtectionDomain domain;
        private PreloadedLoader(final java.security.ProtectionDomain domain) { super(null); this.domain = domain; }
        private Class<?> define(final byte[] bytes) { return defineClass("Preloaded", bytes, 0, bytes.length, domain); }
        private Class<?> define(final byte[] bytes, final java.security.ProtectionDomain protectionDomain) {
            return defineClass("Preloaded", bytes, 0, bytes.length, protectionDomain);
        }
    }

    private static final class UnobservedLoader extends ClassLoader {
        private UnobservedLoader() { super(null); }
        private Class<?> define(final byte[] bytes) { return defineClass("Outer", bytes, 0, bytes.length); }
    }
}
