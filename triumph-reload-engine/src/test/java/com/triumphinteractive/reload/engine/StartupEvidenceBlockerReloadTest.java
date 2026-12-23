package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An agent that starts before the Triumph agent turns every class edit into a context rebuild. The
 * result of each such reload must say why, because the agent says it only once, at startup.
 */
final class StartupEvidenceBlockerReloadTest {
    private static final String OFF = "In-place reloading is off for this JVM, so Target could not be reloaded in place: ";
    private static final String EARLIER = "another Java agent starts before the Triumph agent"
        + " (-javaagent:earlier-agent.jar=<hidden>). ";
    /** Stands for a credential in an agent option and in an argument of the application. */
    private static final String SECRET = "super-secret";

    @TempDir Path directory;

    @Test
    void triumphAgentAloneReloadsInPlaceWithoutABlocker() throws Exception {
        probe("trusted");
    }

    @Test
    void earlierCommandLineAgentIsNamedInEveryRebuildResult() throws Exception {
        probe("earlier");
    }

    @Test
    void agentFromJavaToolOptionsIsNamedInEveryRebuildResult() throws Exception {
        probe("tool-options");
    }

    @Test
    void aReloadWithEvidenceForEveryClassSaysNothing() {
        assertEquals("", ReloadEngine.startupEvidenceDetail(Set.of()));
    }

    private void probe(final String scenario) throws Exception {
        final Path log = directory.resolve("probe.log");
        final java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", EarlierAgent.class.getName());
        final Path other = directory.resolve("earlier-agent.jar");
        try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(other), manifest)) {
            jar.finish();
        }
        final List<String> command = new ArrayList<>(List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        // Agents often take a credential as an option, and applications as an argument. The reason that
        // each result repeats is shown in the browser, so it must hold neither.
        if (scenario.equals("earlier")) {
            command.add("-javaagent:" + other + "=token=" + SECRET);
        }
        command.addAll(List.of("-javaagent:" + System.getProperty("triumph.testAgentJar"), "-cp",
            System.getProperty("triumph.testClasspath"), getClass().getName(), directory.toString(), scenario,
            "--api-key=" + SECRET));
        final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        if (scenario.equals("tool-options")) {
            // The Triumph agent is the first and only agent of the command line, and still starts second.
            builder.environment().put("JAVA_TOOL_OPTIONS", "\"-javaagent:" + other + "=token=" + SECRET + "\"");
        }
        final Process process = builder.start();
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "Startup evidence probe timed out");
            final String output = Files.readString(log);
            assertEquals(0, process.exitValue(), output);
            assertTrue(output.contains("BLOCKER PASS " + scenario), output);
            // The JVM itself repeats JAVA_TOOL_OPTIONS. Only the lines of Triumph are judged here.
            for (final String line : output.lines().filter(line -> line.contains("Triumph")).toList()) {
                assertFalse(line.contains(SECRET), line);
                assertFalse(line.contains("token="), line);
            }
        } finally {
            process.destroyForcibly();
        }
    }

    public static void main(final String[] arguments) throws Exception {
        final Path directory = Path.of(arguments[0]);
        final boolean trusted = arguments[1].equals("trusted");
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path source = root.resolve("Target.java");
        write(source, 1);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
        }
        assertTrue(System.getProperty("sun.java.command").contains(SECRET),
            "the command of this JVM must hold the secret that no result may repeat");
        final AtomicInteger rebuilds = new AtomicInteger();
        // Everything a listener is told. The browser listener shows the detail of a failed reload as is.
        final List<String> reported = new java.util.concurrent.CopyOnWriteArrayList<>();
        final com.triumphinteractive.reload.core.ReloadListener listener =
            new com.triumphinteractive.reload.core.ReloadListener() {
                @Override
                public void onReloadCompleted(final com.triumphinteractive.reload.core.ReloadTier tier,
                    final boolean applied, final String detail, final Duration duration) {
                    reported.add(String.valueOf(detail));
                }

                @Override
                public void onReloadFailed(final com.triumphinteractive.reload.core.ReloadTier tier,
                    final Throwable error) {
                    reported.add(String.valueOf(error));
                }
            };
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {output.toUri().toURL()}, null)) {
            final Class<?> target = Class.forName("Target", true, loader);
            assertEquals(1, target.getMethod("value").invoke(null));
            try (ReloadEngine engine = new ReloadEngine(
                new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10), loader),
                listener, paths -> {
                    // The third rebuild fails, as the overlay of the browser shows the detail of a failure.
                    return rebuilds.incrementAndGet() < 3 ? RebuildOutcome.success(Duration.ZERO, "context rebuilt")
                        : RebuildOutcome.failure(Duration.ZERO, "context refused");
                })) {
                for (int value = 2; value <= 3; value++) {
                    write(source, value);
                    final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                    assertTrue(outcome.applied(), outcome::detail);
                    if (trusted) {
                        assertEquals(value, target.getMethod("value").invoke(null), outcome::detail);
                        assertFalse(outcome.detail().contains("In-place reloading is off"), outcome::detail);
                    } else {
                        // Each result repeats the reason, not only the first one.
                        assertEquals(com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, outcome.tier(),
                            outcome::detail);
                        assertTrue(outcome.detail().contains(OFF + EARLIER), outcome::detail);
                        assertTrue(outcome.detail().contains("JAVA_TOOL_OPTIONS"), outcome::detail);
                        assertEquals(value - 1, rebuilds.get(), outcome::detail);
                        assertNoSecret(outcome.detail(), directory);
                    }
                }
                if (!trusted) {
                    write(source, 4);
                    final ReloadOutcome failed = engine.reloadNow(List.of(source));
                    assertFalse(failed.applied(), failed::detail);
                    assertTrue(failed.detail().contains(OFF + EARLIER), failed::detail);
                    assertNoSecret(failed.detail(), directory);
                }
            }
        }
        assertEquals(trusted ? 0 : 3, rebuilds.get());
        if (!trusted) {
            assertEquals(3, reported.size(), reported::toString);
            assertTrue(reported.getLast().contains(OFF + EARLIER), reported::toString);
        }
        for (final String detail : reported) {
            assertNoSecret(detail, directory);
        }
        com.triumphinteractive.reload.agent.TriumphAgent.startupEvidenceBlocker()
            .ifPresent(reason -> assertNoSecret(reason, directory));
        assertEquals(trusted, com.triumphinteractive.reload.agent.TriumphAgent.startupEvidenceBlocker().isEmpty());
        System.out.println("BLOCKER PASS " + arguments[1]);
    }

    /** Neither the option of the earlier agent, nor the argument of the application, nor the path of the agent. */
    private static void assertNoSecret(final String text, final Path directory) {
        assertFalse(text.contains(SECRET), text);
        assertFalse(text.contains("token="), text);
        assertFalse(text.contains("api-key"), text);
        assertFalse(text.contains(directory.resolve("earlier-agent.jar").toString()), text);
    }

    private static void write(final Path source, final int value) throws Exception {
        Files.writeString(source, "public class Target { public static int value() { return " + value + "; } }");
    }

    /** Stands for the agent of an IDE, a profiler, or a tracer that the JVM starts first. */
    public static final class EarlierAgent {
        private EarlierAgent() {
        }

        public static void premain(final String arguments, final java.lang.instrument.Instrumentation instrumentation) {
            // Its presence is what matters: the Triumph agent can't know what an earlier agent did.
        }
    }
}
