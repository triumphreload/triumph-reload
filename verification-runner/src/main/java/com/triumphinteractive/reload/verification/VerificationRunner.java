package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class VerificationRunner {
    private final CommandExecutor commands;
    private final JbrDiscoverer jbrDiscoverer;
    private final PublicationPrivacyChecker privacyChecker;
    private final EngineProbeRunner probeRunner;

    public VerificationRunner(CommandExecutor commands, JbrDiscoverer jbrDiscoverer, PublicationPrivacyChecker privacyChecker,
                              EngineProbeRunner probeRunner) {
        this.commands = commands;
        this.jbrDiscoverer = jbrDiscoverer;
        this.privacyChecker = privacyChecker;
        this.probeRunner = probeRunner;
    }

    public RunnerReport run(Configuration configuration) {
        ArrayList<VerificationResult> results = new ArrayList<>();
        if (configuration.mode() == Mode.DISCOVERY) {
            discoverJbr(configuration, results);
            return new RunnerReport(results, configuration.allowMissingJbr());
        }
        if (configuration.mode() == Mode.STOCK || configuration.mode() == Mode.RUN) {
            runStock(configuration, results);
        }
        if (configuration.mode() == Mode.RUN) {
            Optional<Path> jbr = discoverJbr(configuration, results);
            runEnhanced(configuration, jbr, results);
        }
        if (configuration.mode() == Mode.PRIVACY || configuration.mode() == Mode.RUN) {
            runPrivacy(configuration, results);
        }
        return new RunnerReport(results, configuration.allowMissingJbr() || configuration.mode() != Mode.RUN);
    }

    private Optional<Path> discoverJbr(Configuration configuration, List<VerificationResult> results) {
        try {
            Optional<Path> discovered = jbrDiscoverer.discover(configuration.explicitJbr(), configuration.environmentJbrs(), configuration.currentJava(), configuration.installedJbrs());
            results.add(discovered.map(path -> new VerificationResult("JBR discovery", ResultStatus.PASS, "compatible enhanced JBR 21 or 25 discovered"))
                .orElseGet(() -> new VerificationResult("JBR discovery", ResultStatus.SKIP, "enhanced JBR 21 or 25 unavailable")));
            return discovered;
        } catch (IllegalArgumentException exception) {
            results.add(new VerificationResult("JBR discovery", ResultStatus.FAIL, "explicit JBR is invalid"));
            return Optional.empty();
        }
    }

    private void runStock(Configuration configuration, List<VerificationResult> results) {
        if (!configuration.skipGradle()) {
            Path wrapper = configuration.repositoryRoot().resolve(JbrDiscoverer.isWindows() ? "gradlew.bat" : "gradlew");
            ArrayList<String> arguments = new ArrayList<>(List.of("--console=plain", "--quiet", "--no-daemon"));
            arguments.addAll(configuration.gradleTasks());
            if (!runCommand("Gradle prerequisite", new CommandSpec(wrapper, arguments, configuration.repositoryRoot(), configuration.timeout()), results)) {
                return;
            }
        }
        if (!runStockRuntime(configuration, results)) {
            return;
        }
        runProbe("Stock Tier 1.5 engine", configuration, configuration.currentJava(), false, results);
    }

    private boolean runStockRuntime(Configuration configuration, List<VerificationResult> results) {
        try {
            ProcessResult result = commands.execute(new CommandSpec(configuration.currentJava(), List.of("-version"),
                configuration.repositoryRoot(), configuration.timeout()));
            String output = result.output();
            boolean passed = result.exitCode() == 0 && !result.timedOut() && !result.outputTruncated()
                && output.matches("(?s).*?version \\\"21(?:\\.[^\\\"]*)?\\\".*?")
                && !output.matches("(?s).*?(?:JetBrains Runtime|JBR[- ]).*?");
            results.add(new VerificationResult("Stock Java 21 runtime", passed ? ResultStatus.PASS : ResultStatus.FAIL,
                passed ? "non-JBR Java 21 verified" : "current runtime is not stock Java 21"));
            return passed;
        } catch (IOException exception) {
            results.add(new VerificationResult("Stock Java 21 runtime", ResultStatus.FAIL, "runtime probe could not execute"));
            return false;
        }
    }

    private void runEnhanced(Configuration configuration, Optional<Path> jbr, List<VerificationResult> results) {
        if (jbr.isEmpty()) {
            results.add(new VerificationResult("Enhanced Tier 1.5 engine", ResultStatus.SKIP, "enhanced JBR 21 or 25 unavailable"));
            return;
        }
        runProbe("Enhanced Tier 1.5 engine", configuration, jbr.orElseThrow(), true, results);
    }

    private void runProbe(String claim, Configuration configuration, Path runtime, boolean enhanced, List<VerificationResult> results) {
        try {
            EngineProbeRunner.ProbeResult result = probeRunner.run(
                new EngineProbeRunner.ProbeRequest(configuration.repositoryRoot(), runtime, enhanced, configuration.timeout()));
            results.add(new VerificationResult(claim, result.passed() ? ResultStatus.PASS : ResultStatus.FAIL, result.detail()));
        } catch (IOException exception) {
            results.add(new VerificationResult(claim, ResultStatus.FAIL, "probe execution failed"));
        }
    }

    private void runPrivacy(Configuration configuration, List<VerificationResult> results) {
        try {
            List<String> findings = privacyChecker.findings(configuration.repositoryRoot());
            results.add(findings.isEmpty()
                ? new VerificationResult("Publication privacy", ResultStatus.PASS, "no forbidden local paths or broken manifest links")
                : new VerificationResult("Publication privacy", ResultStatus.FAIL, String.join("; ", findings)));
        } catch (IOException exception) {
            results.add(new VerificationResult("Publication privacy", ResultStatus.FAIL, "privacy scan could not complete"));
        }
    }

    private boolean runCommand(String claim, CommandSpec command, List<VerificationResult> results) {
        try {
            ProcessResult result = commands.execute(command);
            boolean passed = result.exitCode() == 0 && !result.timedOut() && !result.outputTruncated();
            results.add(passed
                ? new VerificationResult(claim, ResultStatus.PASS, "exit 0")
                : new VerificationResult(claim, ResultStatus.FAIL, result.timedOut() ? "timed out" : "exit " + result.exitCode()));
            return passed;
        } catch (IOException exception) {
            results.add(new VerificationResult(claim, ResultStatus.FAIL, "command could not execute"));
            return false;
        }
    }

    public record Configuration(Path repositoryRoot, Mode mode, Optional<Path> explicitJbr, List<Path> environmentJbrs,
                                 Path currentJava, List<Path> installedJbrs, boolean allowMissingJbr, boolean skipGradle,
                                 List<String> gradleTasks, Duration timeout) {
        public Configuration {
            repositoryRoot = repositoryRoot.toAbsolutePath().normalize();
            environmentJbrs = List.copyOf(environmentJbrs);
            installedJbrs = List.copyOf(installedJbrs);
            gradleTasks = List.copyOf(gradleTasks);
        }
    }

    public enum Mode {
        DISCOVERY,
        STOCK,
        PRIVACY,
        RUN
    }
}
