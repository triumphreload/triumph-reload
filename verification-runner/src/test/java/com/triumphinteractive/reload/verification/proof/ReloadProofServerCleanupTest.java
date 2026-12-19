package com.triumphinteractive.reload.verification.proof;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.engine.CompilationProvenance;
import com.triumphinteractive.reload.verification.ProcessTreeFixture;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReloadProofServerCleanupTest {
    @Test
    void restoresPublishedOutputsAndProvenanceAfterStoppingProofProcess(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src"));
        final Path source = sourceRoot.resolve("Example.groovy");
        final Path output = Files.createDirectories(directory.resolve("build/classes"));
        final Path published = output.resolve("Example.class");
        Files.writeString(source, "class Example {}");
        Files.write(published, new byte[] {1, 2, 3});
        final Path snapshot = directory.resolve("capture");
        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot);
        CompilationProvenance.publish(List.of(sourceRoot), output, snapshot);
        final Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        final String classpath = output + System.getProperty("path.separator")
            + Path.of(WaitingProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final long pid;
        ReloadProofServer closedServer;
        Thread hook;
        final var snapshotField = ReloadProofServer.class.getDeclaredField("classpathSnapshot");
        snapshotField.setAccessible(true);
        final var hookField = ReloadProofServer.class.getDeclaredField("shutdownHook");
        hookField.setAccessible(true);
        try (ReloadProofServer server = ReloadProofServer.start(java, List.of("-cp", classpath),
            WaitingProcess.class.getName(), List.of("--server.port=1"), directory,
            candidate -> candidate.logs().contains("fixture-ready"), Duration.ofSeconds(10))) {
            pid = server.pid();
            closedServer = server;
            hook = (Thread) hookField.get(server);
            assertTrue(snapshotField.get(server) != null);
            assertTrue(hook != null);
            server.replaceSource(source, "class Example { int changed }");
            server.replaceSource(sourceRoot.resolve("./Example.groovy"), "class Example {}");
            server.replaceSource(source, "class Example { int repeated }");
            final var originals = ReloadProofServer.class.getDeclaredField("sources");
            originals.setAccessible(true);
            assertEquals(1, ((java.util.Map<?, ?>) originals.get(server)).size());
            Files.write(published, new byte[] {4, 5, 6});
            Files.write(output.resolve("Added.class"), new byte[] {7});
            server.restoreSources();
            assertFalse(CompilationProvenance.matches(List.of(sourceRoot), output),
                "Restoring source text alone must not bless engine-recompiled output");
            Files.delete(published);
            Files.writeString(output.resolve(CompilationProvenance.FILE_NAME), "invalid provenance");
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        assertNull(snapshotField.get(closedServer), "Closed servers must release the captured output bytes");
        assertNull(hookField.get(closedServer));
        assertFalse(Runtime.getRuntime().removeShutdownHook(hook), "close must already have removed the hook");
        assertTrue(CompilationProvenance.matches(List.of(sourceRoot), output),
            "The next fresh process needs the original class bytes and their original provenance");
        assertFalse(Files.exists(output.resolve("Added.class")));
    }

    public static final class WaitingProcess {
        private WaitingProcess() {
        }

        public static void main(final String[] arguments) throws InterruptedException {
            System.out.println("fixture-ready");
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }

    @Test
    void unreadableLogStillRestoresSourcesAndStopsTheProcess() throws Exception {
        final boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        final Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        final Process process = new ProcessBuilder(
            java.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            ProcessTreeFixture.class.getName(),
            "child")
            .redirectErrorStream(true)
            .start();
        final Path logDirectory = Files.createTempDirectory("proof-unreadable-log");
        final Path source = Files.createTempFile("proof-source", ".java");
        Files.writeString(source, "class Before {}", StandardCharsets.UTF_8);
        try {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!process.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertTrue(process.isAlive(), "portable proof process did not start");
            final ReloadProofServer server = new ReloadProofServer(process, logDirectory, logDirectory, 0);
            server.replaceSource(source, "class After {}");
            final IllegalStateException failure = assertThrows(IllegalStateException.class, server::close);
            assertTrue(failure.getMessage().contains("Could not read proof logs"), failure::getMessage);
            assertFalse(process.isAlive());
            assertEquals("class Before {}", Files.readString(source));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            Files.deleteIfExists(source);
            Files.deleteIfExists(logDirectory);
        }
    }
}
