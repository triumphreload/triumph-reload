package com.triumphinteractive.reload.verification;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class RunnerMain {
    private RunnerMain() {
    }

    public static void main(String[] arguments) {
        try {
            Arguments parsed = Arguments.parse(arguments);
            if (parsed.help()) {
                System.out.println(Arguments.usage());
                return;
            }
            Path root = findRepositoryRoot(parsed.root());
            Path java = Path.of(System.getProperty("java.home"), "bin", JbrDiscoverer.isWindows() ? "java.exe" : "java");
            CommandExecutor commands = new FiniteProcessRunner();
            JbrDiscoverer discoverer = new JbrDiscoverer(candidate -> isCompatibleJbr(commands, candidate, root));
            VerificationRunner runner = new VerificationRunner(commands, discoverer,
                new PublicationPrivacyChecker(new GitTrackedFileLister(commands)), new Tier15EngineProbeRunner(commands));
            VerificationRunner.Configuration configuration = new VerificationRunner.Configuration(
                root, parsed.mode(), parsed.jbr(), environmentJbrs(), java, JbrDiscoverer.defaultInstalledCandidates(),
                parsed.allowMissingJbr(), parsed.skipGradle() || Boolean.getBoolean("triumph.verification.artifactsReady"),
                parsed.gradleTasks(), Duration.ofMinutes(5));
            RunnerReport report = runner.run(configuration);
            report.results().forEach(result -> System.out.println(result.status() + " | " + result.claim() + " | " + result.detail()));
            System.exit(report.exitCode());
        } catch (IllegalArgumentException exception) {
            System.err.println("FAIL | runner | " + exception.getMessage());
            System.exit(2);
        }
    }

    private static Path findRepositoryRoot(Path startingPath) {
        for (Path candidate = startingPath.toAbsolutePath().normalize(); candidate != null; candidate = candidate.getParent()) {
            if (java.nio.file.Files.isRegularFile(candidate.resolve("settings.gradle"))
                || java.nio.file.Files.isRegularFile(candidate.resolve("settings.gradle.kts"))) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("could not find Gradle settings above the requested root");
    }

    private static boolean isCompatibleJbr(CommandExecutor commands, Path candidate, Path root) {
        if (!java.nio.file.Files.isRegularFile(candidate)) {
            return false;
        }
        try {
            ProcessResult result = commands.execute(new CommandSpec(candidate,
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XshowSettings:properties", "-version"),
                root, Duration.ofSeconds(30)));
            String output = result.output();
            return result.exitCode() == 0 && !result.timedOut() && !result.outputTruncated()
                && output.matches("(?s).*?java\\.vm\\.vendor\\s*=\\s*JetBrains(?:\\s+s\\.r\\.o\\.)?\\s*(?:\\R|$).*")
                && output.matches("(?s).*?java\\.version\\s*=\\s*(?:21|25)(?:\\.[^\\s]*)?\\s*(?:\\R|$).*");
        } catch (java.io.IOException exception) {
            return false;
        }
    }

    private static List<Path> environmentJbrs() {
        ArrayList<Path> candidates = new ArrayList<>();
        for (String variable : List.of("TRIUMPH_JBR_JAVA", "JBR_JAVA")) {
            String value = System.getenv(variable);
            if (value != null && !value.isBlank()) {
                candidates.add(Path.of(value));
            }
        }
        return candidates;
    }

    static record Arguments(VerificationRunner.Mode mode, Path root, Optional<Path> jbr, boolean allowMissingJbr,
                            boolean skipGradle, List<String> gradleTasks, boolean help) {
        static Arguments parse(String[] arguments) {
            VerificationRunner.Mode mode = VerificationRunner.Mode.RUN;
            int start = 0;
            if (arguments.length > 0 && !arguments[0].startsWith("-")) {
                mode = switch (arguments[0]) {
                    case "discovery" -> VerificationRunner.Mode.DISCOVERY;
                    case "stock" -> VerificationRunner.Mode.STOCK;
                    case "privacy" -> VerificationRunner.Mode.PRIVACY;
                    case "run" -> VerificationRunner.Mode.RUN;
                    default -> throw new IllegalArgumentException(usage());
                };
                start = 1;
            }
            Path root = Path.of(".");
            Optional<Path> jbr = Optional.empty();
            boolean allowMissingJbr = false;
            boolean skipGradle = false;
            List<String> gradleTasks = new ArrayList<>(List.of(":verification-runner:writeTier15ProbeArtifacts"));
            boolean help = false;
            for (int index = start; index < arguments.length; index++) {
                switch (arguments[index]) {
                    case "--help", "-h" -> help = true;
                    case "--root" -> root = Path.of(requiredValue(arguments, ++index, "--root"));
                    case "--jbr" -> jbr = Optional.of(Path.of(requiredValue(arguments, ++index, "--jbr")));
                    case "--allow-missing-jbr" -> allowMissingJbr = true;
                    case "--skip-gradle" -> skipGradle = true;
                    case "--gradle-task" -> gradleTasks.add(requiredValue(arguments, ++index, "--gradle-task"));
                    default -> throw new IllegalArgumentException("unknown argument: " + arguments[index]);
                }
            }
            return new Arguments(mode, root, jbr, allowMissingJbr, skipGradle, gradleTasks, help);
        }

        private static String requiredValue(String[] arguments, int index, String option) {
            if (index >= arguments.length) {
                throw new IllegalArgumentException(option + " requires a value");
            }
            return arguments[index];
        }

        static String usage() {
            return "usage: [discovery|stock|privacy|run] [--root path] [--jbr path] "
                + "[--allow-missing-jbr (partial diagnostics only)] [--skip-gradle] [--gradle-task task]; "
                + "complete enhanced verification requires JBR 21 or 25 with -XX:+AllowEnhancedClassRedefinition";
        }
    }
}
