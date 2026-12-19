package com.triumphinteractive.reload.verification.proof;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProofGroovyCompilerTest {
    @Test
    void publicationErrorsCannotBecomeUnsupportedEdits() throws Exception {
        assertEquals("compiled", ProofGroovyCompiler.requirePublished("compiled", true));
        assertEquals("resource-copied", ProofGroovyCompiler.requirePublished("resource-copied", false));
        for (final String status : java.util.List.of("compile-timeout", "compile-failed:OOM", "resource-copied", "")) {
            assertThrows(java.io.IOException.class, () -> ProofGroovyCompiler.requirePublished(status, true));
        }
    }

    @Test
    void missingDaemonReportsTreeAndRetainedClientOutputOnlyOnFailure(@TempDir final Path repo) throws Exception {
        final boolean windows = System.getProperty("os.name").startsWith("Windows");
        final Path wrapper = Files.writeString(repo.resolve(windows ? "gradlew.bat" : "gradlew"),
            (windows ? "@echo off\r\n" : "#!/bin/sh\n") + "echo diagnostic-client-marker\n"
                + "echo password=must-not-appear\n");
        if (!windows) {
            assertTrue(wrapper.toFile().setExecutable(true));
        }
        final var captured = new java.io.ByteArrayOutputStream();
        final java.io.PrintStream originalError = System.err;
        try (var error = new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8);
            ProofGroovyCompiler compiler = new ProofGroovyCompiler(repo, repo.resolve("classes"),
                repo.resolve("resources"), directory -> true)) {
            System.setErr(error);
            assertEquals("compiled", compiler.gradle(java.util.List.of(":help")));
            assertEquals("", captured.toString(java.nio.charset.StandardCharsets.UTF_8));
            final Path cache = repo.resolve("verification-runner/build/comparison-gradle-cache");
            final Path registry;
            try (var directories = Files.list(cache)) {
                registry = directories.filter(Files::isDirectory).findFirst().orElseThrow();
            }
            Files.createDirectories(registry.resolve("unexpected-location"));
            Files.writeString(registry.resolve("unexpected-location/custom.out.log"), "not printed");
            final var failure = assertThrows(java.io.IOException.class, compiler::daemonPid);
            final String diagnostics = failure.getMessage();
            assertTrue(diagnostics.startsWith("Expected one live comparison-owned Gradle daemon, found 0\n"
                + "Proof compiler daemon discovery diagnostics\n"));
            assertEquals("", captured.toString(java.nio.charset.StandardCharsets.UTF_8));
            assertTrue(diagnostics.contains("diagnostic-client-marker"));
            assertTrue(diagnostics.contains("custom.out.log"));
            assertTrue(diagnostics.contains("birth="));
            assertTrue(diagnostics.contains("mtime="));
            assertTrue(diagnostics.contains("size="));
            assertTrue(diagnostics.contains("related Java processes"));
            assertFalse(diagnostics.contains("must-not-appear"));
            assertFalse(diagnostics.contains(repo.toString()));
        } finally {
            System.setErr(originalError);
        }
    }

    @Test
    void diagnosticSanitizerRemovesPathsPropertiesUrlsAndCredentials() {
        final String diagnostics = ProofGroovyCompiler.sanitizeDiagnostic(
            "java -Dcustom=private-value -cp \"C:\\Users\\someone\\private folder\\classes\" GradleDaemon\n"
                + "log /Users/someone/.gradle/daemon/9.8.0/daemon-123.out.log\n"
                + "https://user:private-value@example.org\nAuthorization: bearer private-value");
        assertTrue(diagnostics.contains("GradleDaemon"));
        assertFalse(diagnostics.contains("someone"));
        assertFalse(diagnostics.contains("private-value"));
        assertFalse(diagnostics.contains("example.org"));
    }

    @Test
    void launchWindowKeepsWholeSecondProcessStartAfterRegistryBirth() throws Exception {
        final Instant created = Instant.now().plusMillis(100);

        ProofGroovyCompiler.DaemonRegistry.awaitLaunchWindow(created);

        final Instant wholeSecondStart = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        assertTrue(wholeSecondStart.isAfter(created),
            "Even a whole-second process start must not appear to predate registry birth");
    }

    @Test
    void diagnosticSanitizerRemovesUncAndExtendedLengthPaths() {
        for (final String path : java.util.List.of("\\\\private-host\\private-share\\folder\\file.log",
            "\\\\?\\C:\\private-folder\\file.log", "\\\\?\\UNC\\private-host\\private-share\\file.log")) {
            assertEquals("log <path> done", ProofGroovyCompiler.sanitizeDiagnostic("log " + path + " done"));
            assertEquals("log \"<path>\" done", ProofGroovyCompiler.sanitizeDiagnostic("log \"" + path + "\" done"));
            assertEquals("log '<path>' done", ProofGroovyCompiler.sanitizeDiagnostic("log '" + path + "' done"));
            assertEquals("log \"<path>\" done",
                ProofGroovyCompiler.sanitizeDiagnostic("log \"" + path + " with spaces\" done"));
        }
    }

    @Test
    void unreliableCreationTimeRefusesDaemonLaunch(@TempDir final Path repo) throws Exception {
        final boolean windows = System.getProperty("os.name").startsWith("Windows");
        final Path wrapper = Files.writeString(repo.resolve(windows ? "gradlew.bat" : "gradlew"),
            (windows ? "@echo off\r\n" : "#!/bin/sh\n") + "echo launched > daemon-launched\n");
        if (!windows) {
            assertTrue(wrapper.toFile().setExecutable(true));
        }
        final var probes = new java.util.concurrent.atomic.AtomicInteger();
        try (ProofGroovyCompiler compiler = new ProofGroovyCompiler(repo, repo.resolve("classes"),
            repo.resolve("resources"), directory -> {
                assertTrue(Files.isDirectory(directory));
                probes.incrementAndGet();
                return false;
            })) {
            assertEquals("resource-copied", compiler.publishMatchingBaseline(false, false));
            assertEquals(0, probes.get());
            for (int attempt = 0; attempt < 2; attempt++) {
                final var failure = assertThrows(java.io.IOException.class,
                    () -> compiler.gradle(java.util.List.of(":help")));
                assertEquals("Cannot launch comparison Gradle daemon: reliable filesystem creation times are unavailable",
                    failure.getMessage());
                assertNull(compiler.daemonPid());
                assertFalse(Files.exists(repo.resolve("daemon-launched")), "The Gradle wrapper must never launch");
            }
            assertEquals(2, probes.get());
        }
        assertFalse(Files.exists(repo.resolve("daemon-launched")), "Closing a refused compiler must not launch Gradle");
    }

    @Test
    @Tag("real-gradle")
    void baselineAndMeasuredBuildsReuseOwnedDaemonAndCloseLeavesUnrelatedProcessAlive(@TempDir final Path output)
        throws Exception {
        assumeTrue(ProofGroovyCompiler.DaemonRegistry.creationTimeIsReliable(output),
            "Daemon adoption requires filesystem birth times independent of modification times");
        Path repo = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.exists(repo.resolve("gradlew"))) {
            repo = repo.getParent();
        }
        final Process shared = waitingProcess("-Dfixture=shared");
        final ProcessHandle daemon;
        try {
            try (ProofGroovyCompiler compiler = new ProofGroovyCompiler(repo, output.resolve("classes"),
                output.resolve("resources"))) {
                assertEquals("compiled", compiler.gradle(java.util.List.of(":help"), Duration.ofMinutes(10)));
                final long baselinePid = compiler.daemonPid();
                daemon = ProcessHandle.of(baselinePid).orElseThrow();
                assertEquals("compiled", compiler.gradle(java.util.List.of(":help"), Duration.ofMinutes(10)));
                assertEquals(baselinePid, compiler.daemonPid());
                assertTrue(daemon.isAlive());
            }
            assertFalse(daemon.isAlive(), "Mode cleanup must await the reusable owned daemon");
            assertTrue(shared.isAlive(), "Mode cleanup must not stop unrelated processes");
        } finally {
            shared.destroyForcibly();
            shared.waitFor();
        }
    }

    @Test
    void stopsOwnedDaemonOutsideClientTreeWithoutStoppingUnrelatedProcess(@TempDir final Path registry) throws Exception {
        final Instant registryCreated = Files.readAttributes(registry, BasicFileAttributes.class).creationTime().toInstant();
        final boolean reliableCreationTime = ProofGroovyCompiler.DaemonRegistry.creationTimeIsReliable(registry);
        final Process client = waitingProcess("-Dfixture=client");
        final Process daemon = waitingProcessAfter("-Dfixture=owned-daemon", registryCreated);
        final Process shared = waitingProcess("-Dfixture=shared");
        try {
            assertFalse(client.descendants().anyMatch(handle -> handle.pid() == daemon.pid()),
                "Owned daemon fixture must be outside the client tree");
            awaitClockAfter(daemon.info().startInstant().orElseThrow());
            final Path log = Files.createFile(registry.resolve("daemon-" + daemon.pid() + ".out.log"));
            if (reliableCreationTime) {
                assertFalse(Files.readAttributes(log, BasicFileAttributes.class).creationTime().toInstant()
                    .isBefore(daemon.info().startInstant().orElseThrow()));
            }
            assertTrue(daemon.isAlive());
            assertTrue(ProofGroovyCompiler.destroyCompiler(client, new ProofGroovyCompiler.DaemonRegistry(registry)));
            assertFalse(client.isAlive());
            assertEquals(!reliableCreationTime, daemon.isAlive(),
                "Only reliable birth times may authorize stopping a sibling daemon");
            assertTrue(shared.isAlive(), "Unrelated daemons must remain alive");
        } finally {
            for (final Process process : java.util.List.of(client, daemon, shared)) {
                process.destroyForcibly();
                process.waitFor();
            }
        }
    }

    @Test
    void staleLogCannotAdoptANewerUnrelatedProcess(@TempDir final Path registry) throws Exception {
        final Path placeholder = Files.createFile(registry.resolve("placeholder.log"));
        final var logCreated = Files.readAttributes(placeholder, java.nio.file.attribute.BasicFileAttributes.class)
            .creationTime();
        final boolean reliableCreationTime = ProofGroovyCompiler.DaemonRegistry.creationTimeIsReliable(registry);
        final Process unrelated = waitingProcessAfter("-Dfixture=newer-unrelated", logCreated.toInstant());
        try {
            assertTrue(unrelated.info().startInstant().orElseThrow().isAfter(logCreated.toInstant()),
                "Fixture process must start after the stale log exists");
            final Path stale = Files.move(placeholder, registry.resolve("daemon-" + unrelated.pid() + ".out.log"));
            assertEquals(logCreated, Files.readAttributes(stale, java.nio.file.attribute.BasicFileAttributes.class)
                .creationTime(), "Renaming the stale log must preserve its creation time");
            Files.setLastModifiedTime(stale, FileTime.from(unrelated.info().startInstant().orElseThrow().plusSeconds(60)));
            if (reliableCreationTime) {
                assertEquals(logCreated, Files.readAttributes(stale, BasicFileAttributes.class).creationTime(),
                    "Changing a stale log's modification time must not refresh its birth time");
            }
            final var ownership = new ProofGroovyCompiler.DaemonRegistry(registry);

            assertTrue(ProofGroovyCompiler.destroyCompiler(null, ownership));
            assertTrue(unrelated.isAlive(), "A process newer than the log cannot be its daemon");
            assertTrue(ProofGroovyCompiler.destroyCompiler(null, ownership));
            assertTrue(unrelated.isAlive(), "Repeated cleanup must retain the rejection");
        } finally {
            unrelated.destroyForcibly();
            unrelated.waitFor();
        }
    }

    @Test
    void unavailableRegistryBirthTimeCannotAuthorizeDaemon(@TempDir final Path directory) throws Exception {
        try (var fileSystem = java.nio.file.FileSystems.newFileSystem(directory.resolve("registry.zip"),
            java.util.Map.of("create", "true"))) {
            final Path registry = Files.createDirectory(fileSystem.getPath("/registry"));
            Files.getFileAttributeView(registry, java.nio.file.attribute.BasicFileAttributeView.class)
                .setTimes(null, null, FileTime.from(Instant.EPOCH));
            assertEquals(Instant.EPOCH, Files.readAttributes(registry, BasicFileAttributes.class).creationTime().toInstant());
            final Process unrelated = waitingProcess("-Dfixture=unavailable-birth-time");
            try {
                awaitClockAfter(unrelated.info().startInstant().orElseThrow());
                Files.createFile(registry.resolve("daemon-" + unrelated.pid() + ".out.log"));
                final var ownership = new ProofGroovyCompiler.DaemonRegistry(registry);
                assertTrue(ProofGroovyCompiler.destroyCompiler(null, ownership));
                assertTrue(unrelated.isAlive(), "An unavailable registry birth time must not authorize adoption");
            } finally {
                unrelated.destroyForcibly();
                unrelated.waitFor();
            }
        }
    }

    @Test
    void staleDaemonLogCannotAuthorizeStoppingAnOlderUnrelatedProcess(@TempDir final Path directory) throws Exception {
        final Process unrelated = waitingProcess("-Dfixture=older-unrelated");
        try {
            final var started = unrelated.info().startInstant().orElseThrow();
            awaitClockAfter(started);
            final Path registry = Files.createDirectory(directory.resolve("later-registry"));
            final var created = Files.readAttributes(registry, java.nio.file.attribute.BasicFileAttributes.class)
                .creationTime().toInstant();
            assertTrue(started.isBefore(created), "Fixture process must predate the registry");
            Files.createFile(registry.resolve("daemon-" + unrelated.pid() + ".out.log"));
            final var ownership = new ProofGroovyCompiler.DaemonRegistry(registry);

            assertTrue(ProofGroovyCompiler.destroyCompiler(null, ownership));
            assertTrue(unrelated.isAlive(), "A stale daemon log must not confer ownership of a reused PID");
            assertTrue(ProofGroovyCompiler.destroyCompiler(null, ownership));
            assertTrue(unrelated.isAlive(), "Repeated cleanup must retain the rejection, not re-resolve the PID");
        } finally {
            unrelated.destroyForcibly();
            unrelated.waitFor();
        }
    }

    private Process waitingProcess(final String marker) throws Exception {
        final Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        return new ProcessBuilder(java.toString(), marker, "-cp", System.getProperty("java.class.path"),
            ReloadProofServerCleanupTest.WaitingProcess.class.getName()).start();
    }

    private Process waitingProcessAfter(final String marker, final Instant timestamp) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            final Process process = waitingProcess(marker);
            if (process.info().startInstant().orElseThrow().isAfter(timestamp)) {
                return process;
            }
            process.destroyForcibly();
            process.waitFor();
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Process start clock did not advance past " + timestamp);
    }

    private void awaitClockAfter(final Instant timestamp) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Instant.now().minusSeconds(1).isAfter(timestamp)) {
            assertTrue(System.nanoTime() < deadline, "File clock did not advance past " + timestamp);
            Thread.sleep(100);
        }
    }
}
