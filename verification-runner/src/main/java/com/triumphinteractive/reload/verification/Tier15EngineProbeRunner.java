package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

public final class Tier15EngineProbeRunner implements EngineProbeRunner {
    private static final String HARNESS_CLASS = "com.triumphinteractive.reload.verify.Tier15EngineProbe";
    private final CommandExecutor commands;

    public Tier15EngineProbeRunner(CommandExecutor commands) {
        this.commands = commands;
    }

    @Override
    public ProbeResult run(ProbeRequest request) throws IOException {
        Path temporaryDirectory = Files.createTempDirectory("triumph-tier15-engine-");
        try {
            Path harnessClasses = temporaryDirectory.resolve("harness");
            Path probeWork = temporaryDirectory.resolve("work");
            RepositoryProbeArtifacts artifacts = RepositoryProbeArtifacts.load(request.repositoryRoot());
            String classpath = artifacts.classpath();
            compileHarness(request.repositoryRoot(), harnessClasses, classpath, request.timeout());
            ProcessResult result = launchProbe(request, harnessClasses, probeWork, classpath, artifacts.agentJar());
            if (result.timedOut()) {
                return new ProbeResult(false, "probe timed out");
            }
            if (result.outputTruncated()) {
                return new ProbeResult(false, "probe output exceeded the capture limit");
            }
            if (result.exitCode() != 0) {
                return new ProbeResult(false, "probe exited " + result.exitCode());
            }
            return ProbeOutputValidator.isValid(result.output(), request.expectEnhanced(), harness(request.repositoryRoot()))
                ? new ProbeResult(true, request.expectEnhanced() ? "enhanced structural routing verified" : "stock structural routing verified")
                : new ProbeResult(false, "required probe lines were missing, duplicated, or not final");
        } finally {
            deleteTree(temporaryDirectory);
        }
    }

    private void compileHarness(Path repositoryRoot, Path harnessClasses, String classpath, Duration timeout) throws IOException {
        Path compiler = Path.of(System.getProperty("java.home"), "bin", JbrDiscoverer.isWindows() ? "javac.exe" : "javac");
        Path harness = harness(repositoryRoot);
        ProcessResult compilation = commands.execute(new CommandSpec(
            compiler, List.of("-cp", classpath, "-d", harnessClasses.toString(), harness.toString()), repositoryRoot, timeout));
        if (compilation.timedOut() || compilation.outputTruncated()) {
            throw new IOException("Tier 1.5 harness compilation timed out");
        }
        if (compilation.exitCode() != 0) {
            throw new IOException("Tier 1.5 harness compilation failed");
        }
    }

    private ProcessResult launchProbe(ProbeRequest request, Path harnessClasses, Path probeWork, String classpath, Path agentJar) throws IOException {
        ArrayList<String> arguments = new ArrayList<>();
        if (request.expectEnhanced()) {
            arguments.add("-XX:+AllowEnhancedClassRedefinition");
        }
        arguments.add("-javaagent:" + agentJar);
        arguments.add("-cp");
        arguments.add(harnessClasses + System.getProperty("path.separator") + classpath);
        arguments.add(HARNESS_CLASS);
        arguments.add(request.repositoryRoot().resolve("verification/tier15-engine").toString());
        arguments.add(probeWork.toString());
        return commands.execute(new CommandSpec(request.runtime(), arguments, request.repositoryRoot(), request.timeout()));
    }

    private static Path harness(Path repositoryRoot) {
        return repositoryRoot.resolve("verification/tier15-engine/harness/com/triumphinteractive/reload/verify/Tier15EngineProbe.java");
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
