package com.triumphinteractive.reload.verification;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VerificationRunnerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void discoveryUsesExplicitThenEnvironmentThenCurrentThenInstalled() {
        JbrDiscoverer discoverer = new JbrDiscoverer(path -> path.toString().contains("compatible") && !path.toString().contains("incompatible"));
        assertEquals(Path.of("explicit-compatible"), discoverer.discover(Optional.of(Path.of("explicit-compatible")), List.of(Path.of("environment-compatible")), Path.of("current-compatible"), List.of(Path.of("installed-compatible"))).orElseThrow());
        assertEquals(Path.of("environment-compatible"), discoverer.discover(Optional.empty(), List.of(Path.of("environment-compatible")), Path.of("current-compatible"), List.of()).orElseThrow());
        assertEquals(Path.of("current-compatible"), discoverer.discover(Optional.empty(), List.of(Path.of("environment-incompatible")), Path.of("current-compatible"), List.of()).orElseThrow());
        assertEquals(Path.of("installed-compatible"), discoverer.discover(Optional.empty(), List.of(), Path.of("current-incompatible"), List.of(Path.of("installed-compatible"))).orElseThrow());
    }

    @Test
    void reportRequiresExplicitPermissionForSkippedJbr() {
        RunnerReport strict = new RunnerReport(List.of(new VerificationResult("JBR", ResultStatus.SKIP, "missing")), false);
        RunnerReport partial = new RunnerReport(List.of(new VerificationResult("JBR", ResultStatus.SKIP, "missing")), true);
        assertEquals(1, strict.exitCode());
        assertEquals(0, partial.exitCode());
    }

    @Test
    void privacyCheckerRejectsHomePathsAndBrokenManifestLinks() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "[missing](missing.md)\n");
        Files.writeString(temporaryDirectory.resolve("evidence.md"), "C:\\Users\\private\\recording\n");
        Files.writeString(temporaryDirectory.resolve("mac.md"), "/Users/private/recording\n");
        Files.writeString(temporaryDirectory.resolve("secret.md"), "API_TOKEN=private-value\n");
        Files.writeString(temporaryDirectory.resolve("generated.md"), "C:\\Users\\ignored\\generated\n");
        PublicationPrivacyChecker checker = new PublicationPrivacyChecker(root -> List.of(
            Path.of("verification/results/README.md"), Path.of("evidence.md"), Path.of("mac.md"), Path.of("secret.md")));
        List<String> findings = checker.findings(temporaryDirectory);
        assertEquals(4, findings.size());
    }

    @Test
    void privacyCheckerAllowsUrlsContainingProjectNameButRejectsDrivePaths() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "# Results\n");
        Files.writeString(temporaryDirectory.resolve("url.md"),
            "[Documentation](https://triumphinteractive.com/triumph-reload/docs/)\n");
        Files.writeString(temporaryDirectory.resolve("drive.md"), "D:\\work\\triumph-reload\\build\n");
        List<String> findings = new PublicationPrivacyChecker(root -> List.of(
            Path.of("verification/results/README.md"), Path.of("url.md"), Path.of("drive.md")))
            .findings(temporaryDirectory);
        assertEquals(List.of("drive.md:1 forbidden local publication data"), findings);
    }

    @Test
    void privacyCheckerRejectsUntrackedManifestTarget() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "[untracked](untracked.md)\n");
        Files.writeString(results.resolve("untracked.md"), "safe\n");
        List<String> findings = new PublicationPrivacyChecker(root -> List.of(Path.of("verification/results/README.md")))
            .findings(temporaryDirectory);
        assertTrue(findings.stream().anyMatch(finding -> finding.contains("not tracked")));
    }

    @Test
    void privacyCheckerRejectsManifestSymlinkEscapeWhenSupported() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Path outside = Files.createTempFile(temporaryDirectory.getParent(), "outside", ".md");
        Files.writeString(outside, "safe\n");
        Path escaped = results.resolve("escaped.md");
        try {
            Files.createSymbolicLink(escaped, outside);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException exception) {
            Assumptions.assumeTrue(false, "symbolic links are unavailable");
        }
        Files.writeString(results.resolve("README.md"), "[escaped](escaped.md)\n");
        List<String> findings = new PublicationPrivacyChecker(root -> List.of(
            Path.of("verification/results/README.md"), Path.of("verification/results/escaped.md"))).findings(temporaryDirectory);
        assertTrue(findings.stream().anyMatch(finding -> finding.contains("escapes repository")));
    }

    @Test
    void privacyCheckerRejectsTrackedSymlinkToUntrackedInRepositoryFile() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Path untracked = results.resolve("untracked.md");
        Files.writeString(untracked, "safe\n");
        Path linked = results.resolve("linked.md");
        try {
            Files.createSymbolicLink(linked, untracked);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException exception) {
            Assumptions.assumeTrue(false, "symbolic links are unavailable");
        }
        Files.writeString(results.resolve("README.md"), "[linked](linked.md)\n");
        List<String> findings = new PublicationPrivacyChecker(root -> List.of(
            Path.of("verification/results/README.md"), Path.of("verification/results/linked.md"))).findings(temporaryDirectory);
        assertTrue(findings.stream().anyMatch(finding -> finding.contains("not tracked")));
    }

    @Test

    void runnerExecutesStockProbeWithInjectedCommands() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "# Evidence\n");
        CommandExecutor commands = command -> new ProcessResult(0, "openjdk version \"21.0.11\"\n", "", false);
        ArrayList<EngineProbeRunner.ProbeRequest> requests = new ArrayList<>();
        VerificationRunner runner = new VerificationRunner(commands, new JbrDiscoverer(path -> false),
            new PublicationPrivacyChecker(root -> List.of(Path.of("verification/results/README.md"))),
            request -> {
                requests.add(request);
                return new EngineProbeRunner.ProbeResult(true, "stock structural routing verified");
            });
        VerificationRunner.Configuration configuration = new VerificationRunner.Configuration(temporaryDirectory, VerificationRunner.Mode.RUN,
            Optional.empty(), List.of(), Path.of("java"), List.of(), true, true, List.of(), Duration.ofSeconds(1));
        RunnerReport report = runner.run(configuration);
        assertEquals(0, report.exitCode());
        assertFalse(report.results().stream().anyMatch(result -> result.status() == ResultStatus.FAIL));
        assertEquals(1, requests.size());
        assertFalse(requests.getFirst().expectEnhanced());
        assertTrue(report.results().stream().anyMatch(result -> result.claim().equals("Stock Java 21 runtime")
            && result.status() == ResultStatus.PASS));
    }

    @Test
    void runnerExecutesEnhancedProbeWhenCompatibleJbrIsDiscovered() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "# Evidence\n");
        ArrayList<EngineProbeRunner.ProbeRequest> requests = new ArrayList<>();
        VerificationRunner runner = new VerificationRunner(
            command -> new ProcessResult(0, "openjdk version \"21.0.11\"\n", "", false),
            new JbrDiscoverer(path -> path.toString().equals("compatible-jbr")),
            new PublicationPrivacyChecker(root -> List.of(Path.of("verification/results/README.md"))),
            request -> {
                requests.add(request);
                return new EngineProbeRunner.ProbeResult(true, "structural routing verified");
            });
        RunnerReport report = runner.run(new VerificationRunner.Configuration(temporaryDirectory, VerificationRunner.Mode.RUN,
            Optional.empty(), List.of(Path.of("compatible-jbr")), Path.of("java"), List.of(), false, true, List.of(), Duration.ofSeconds(1)));
        assertEquals(0, report.exitCode());
        assertEquals(List.of(false, true), requests.stream().map(EngineProbeRunner.ProbeRequest::expectEnhanced).toList());
    }

    @Test
    void probeOutputRequiresEveryExactLineOnceAndVerdictLast() throws Exception {
        String harness = Files.readString(repositoryRoot().resolve("verification/tier15-engine/harness/com/triumphinteractive/reload/verify/Tier15EngineProbe.java"));
        String valid = String.join("\n", "vm.vendor=OpenJDK", "vm.version=21.0.11",
            "enhancedRedefinitionSupported=false", "before=v1", "outcome tier=CONTEXT_REBUILD applied=false detail=structural change",
            "after=v1", "origin=constructed-before-redefinition",
            "preservedState=7:preserved-object:preserved-array",
            "VERDICT: engine routing behaved as detected capability requires");
        assertTrue(ProbeOutputValidator.isValid(valid, false, harness));
        assertFalse(ProbeOutputValidator.isValid(valid + "\nafter=v1", false, harness));
        assertFalse(ProbeOutputValidator.isValid(valid.replace("after=v1", "addedMethod=added-method-is-live"), false, harness));
        assertFalse(ProbeOutputValidator.isValid(valid.replace("enhancedRedefinitionSupported=false", "enhancedRedefinitionSupported=true"), false, harness));
        assertFalse(ProbeOutputValidator.isValid(valid + "\nunexpected=value", false, harness));
    }

    @Test
    void finiteProcessRunnerStopsTimedOutDescendantProcess() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", JbrDiscoverer.isWindows() ? "java.exe" : "java");
        Path childPidFile = temporaryDirectory.resolve("timed-out-child.pid");
        ProcessResult result = new FiniteProcessRunner().execute(new CommandSpec(java,
            List.of("-cp", System.getProperty("java.class.path"), ProcessTreeFixture.class.getName(), "timeout", childPidFile.toString()),
            temporaryDirectory, Duration.ofSeconds(5)));
        assertTrue(result.timedOut());
        long childPid = Long.parseLong(Files.readString(childPidFile).trim());
        assertEquals(Long.toString(childPid), result.standardOutput().trim());
        Instant deadline = Instant.now().plusSeconds(3);
        while (ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false) && Instant.now().isBefore(deadline)) {
            Thread.sleep(25);
        }
        assertFalse(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void finiteProcessRunnerDrainsOversizedOutputWithoutHanging() throws Exception {
        Path java = currentJava();
        ProcessResult result = new FiniteProcessRunner().execute(new CommandSpec(java,
            List.of("-cp", System.getProperty("java.class.path"), ProcessTreeFixture.class.getName(), "overflow"), temporaryDirectory, Duration.ofSeconds(5)));
        assertFalse(result.timedOut());
        assertTrue(result.standardOutputTruncated());
        assertTrue(result.standardErrorTruncated());
        assertEquals(FiniteProcessRunner.MAX_CAPTURED_BYTES, result.standardOutput().length());
        assertEquals(FiniteProcessRunner.MAX_CAPTURED_BYTES, result.standardError().length());
    }

    @Test
    void finiteProcessRunnerStopsOwnedChildAfterParentExitsNormally() throws Exception {
        Path workingDirectory = Files.createDirectory(temporaryDirectory.resolve("normal-exit"));
        Path childPidFile = workingDirectory.resolve("child.pid");
        ProcessResult result = new FiniteProcessRunner().execute(new CommandSpec(currentJava(),
            List.of("-cp", System.getProperty("java.class.path"), ProcessTreeFixture.class.getName(), "exit-after-child", childPidFile.toString()),
            workingDirectory, Duration.ofSeconds(5)));
        assertFalse(result.timedOut());
        long childPid = Long.parseLong(Files.readString(childPidFile).trim());
        assertEquals(Long.toString(childPid), result.standardOutput().trim());
        assertEventuallyStopped(childPid);
        Files.delete(childPidFile);
        Files.delete(workingDirectory);
    }

    @Test
    void runnerUsesNoDaemonArtifactPrerequisite() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "# Evidence\n");
        ArrayList<CommandSpec> commands = new ArrayList<>();
        VerificationRunner runner = new VerificationRunner(command -> {
            commands.add(command);
            return new ProcessResult(0, "openjdk version \"21.0.11\"\n", "", false);
        }, new JbrDiscoverer(path -> false), new PublicationPrivacyChecker(root -> List.of(Path.of("verification/results/README.md"))),
            request -> new EngineProbeRunner.ProbeResult(true, "stock structural routing verified"));
        runner.run(new VerificationRunner.Configuration(temporaryDirectory, VerificationRunner.Mode.STOCK, Optional.empty(), List.of(),
            Path.of("java"), List.of(), false, false, List.of(":verification-runner:writeTier15ProbeArtifacts"), Duration.ofSeconds(1)));
        assertTrue(commands.getFirst().arguments().contains("--no-daemon"));
        assertTrue(commands.getFirst().arguments().contains(":verification-runner:writeTier15ProbeArtifacts"));
    }

    @Test
    void runnerRejectsTruncatedRuntimeOutput() throws Exception {
        Path results = Files.createDirectories(temporaryDirectory.resolve("verification/results"));
        Files.writeString(results.resolve("README.md"), "# Evidence\n");
        VerificationRunner runner = new VerificationRunner(command -> new ProcessResult(0, "openjdk version \"21.0.11\"\n", "", false, true, false),
            new JbrDiscoverer(path -> false), new PublicationPrivacyChecker(root -> List.of(Path.of("verification/results/README.md"))),
            request -> new EngineProbeRunner.ProbeResult(true, "unexpected"));
        RunnerReport report = runner.run(new VerificationRunner.Configuration(temporaryDirectory, VerificationRunner.Mode.STOCK, Optional.empty(), List.of(),
            Path.of("java"), List.of(), false, true, List.of(), Duration.ofSeconds(1)));
        assertTrue(report.results().stream().anyMatch(result -> result.claim().equals("Stock Java 21 runtime") && result.status() == ResultStatus.FAIL));
    }

    @Test
    void repositoryProbeArtifactsRequireTheExactManifestShape() throws Exception {
        Path agent = Files.createDirectories(temporaryDirectory.resolve("triumph-reload-agent/build/libs"))
            .resolve("triumph-reload-agent-0.1.0-SNAPSHOT.jar");
        Files.createFile(agent);
        List<Path> classes = List.of("engine", "core", "watch").stream()
            .map(name -> temporaryDirectory.resolve("triumph-reload-" + name + "/build/classes/java/main"))
            .peek(path -> {
                try {
                    Files.createDirectories(path);
                } catch (java.io.IOException exception) {
                    throw new java.io.UncheckedIOException(exception);
                }
            }).toList();
        Path asm = temporaryDirectory.resolve("asm-9.9.jar");
        Files.createFile(asm);
        Path manifest = Files.createDirectories(temporaryDirectory.resolve("verification-runner/build/verification"))
            .resolve("tier15-probe-artifacts.txt");
        Files.write(manifest, List.of(
            "triumph-reload-agent/build/libs/triumph-reload-agent-0.1.0-SNAPSHOT.jar",
            "triumph-reload-engine/build/classes/java/main",
            "triumph-reload-core/build/classes/java/main",
            "triumph-reload-watch/build/classes/java/main",
            "asm-9.9.jar"));
        assertTrue(RepositoryProbeArtifacts.load(temporaryDirectory).classpath().contains("asm-9.9.jar"));
        assertTrue(RepositoryProbeArtifacts.load(temporaryDirectory).classpath().contains(agent.toRealPath().toString()));
        assertFalse(RepositoryProbeArtifacts.load(temporaryDirectory).classpath().contains("triumph-reload-agent/build/classes"));
        Files.write(manifest, List.of(
            "/mnt/c/foreign/triumph-reload-agent-0.1.0-SNAPSHOT.jar",
            "/mnt/c/foreign/triumph-reload-engine/build/classes/java/main",
            "/home/foreign/triumph-reload-core/build/classes/java/main",
            "/home/foreign/triumph-reload-watch/build/classes/java/main",
            "/home/foreign/asm-9.9.jar"));
        assertThrows(java.io.IOException.class, () -> RepositoryProbeArtifacts.load(temporaryDirectory));

        Files.write(manifest, List.of(agent.toString()));
        assertThrows(java.io.IOException.class, () -> RepositoryProbeArtifacts.load(temporaryDirectory));
    }

    @Test
    void parserDefaultsOptionsToRunAndAllowsHelpWithMode() {
        assertEquals(VerificationRunner.Mode.RUN, RunnerMain.Arguments.parse(new String[] {"--skip-gradle"}).mode());
        assertTrue(RunnerMain.Arguments.parse(new String[] {"stock", "--help", "--skip-gradle"}).help());
        assertThrows(IllegalArgumentException.class, () -> RunnerMain.Arguments.parse(new String[] {"invalid"}));
    }

    private static Path currentJava() {
        return Path.of(System.getProperty("java.home"), "bin", JbrDiscoverer.isWindows() ? "java.exe" : "java");
    }

    private static void assertEventuallyStopped(long processId) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(3);
        while (ProcessHandle.of(processId).map(ProcessHandle::isAlive).orElse(false) && Instant.now().isBefore(deadline)) {
            Thread.sleep(25);
        }
        assertFalse(ProcessHandle.of(processId).map(ProcessHandle::isAlive).orElse(false));
    }

    private static Path repositoryRoot() {
        for (Path candidate = Path.of(".").toAbsolutePath().normalize(); candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve("settings.gradle"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("repository root is unavailable");
    }
}
