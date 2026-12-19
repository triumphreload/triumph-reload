package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class RepositoryProbeArtifacts {
    private static final Path ARTIFACTS_FILE = Path.of("verification-runner/build/verification/tier15-probe-artifacts.txt");
    private final Path agentJar;
    private final List<Path> classpath;

    private RepositoryProbeArtifacts(Path agentJar, List<Path> classpath) {
        this.agentJar = agentJar;
        this.classpath = classpath;
    }

    static RepositoryProbeArtifacts load(Path repositoryRoot) throws IOException {
        Path root = repositoryRoot.toRealPath();
        Path artifactFile = root.resolve(ARTIFACTS_FILE);
        if (!Files.isRegularFile(artifactFile)) {
            throw new IOException("Tier 1.5 build artifacts are unavailable");
        }
        List<Path> entries = Files.readAllLines(artifactFile).stream()
            .filter(line -> !line.isBlank())
            .map(line -> resolveAgainst(root, Path.of(line)))
            .toList();
        if (entries.size() != 5) {
            throw new IOException("Tier 1.5 build artifacts are ambiguous");
        }
        Path agentJar = requireFile(root, entries.getFirst(), "triumph-reload-agent-.*\\.jar");
        List<Path> classes = List.of(
            requireDirectory(root, entries.get(1), "triumph-reload-engine/build/classes/java/main"),
            requireDirectory(root, entries.get(2), "triumph-reload-core/build/classes/java/main"),
            requireDirectory(root, entries.get(3), "triumph-reload-watch/build/classes/java/main"));
        Path asmJar = requireFile(root, entries.get(4), "asm-.+\\.jar");
        return new RepositoryProbeArtifacts(agentJar, List.of(classes.get(0), classes.get(1), agentJar, classes.get(2), asmJar));
    }

    Path agentJar() {
        return agentJar;
    }

    String classpath() {
        return String.join(System.getProperty("path.separator"), classpath.stream().map(Path::toString).toList());
    }

    private static Path resolveAgainst(Path root, Path path) {
        return path.isAbsolute() ? path : root.resolve(path);
    }

    private static Path requireDirectory(Path root, Path path, String expectedSuffix) throws IOException {
        Path real = path.toRealPath();
        if (!Files.isDirectory(real) || !real.startsWith(root) || !real.toString().replace('\\', '/').endsWith(expectedSuffix)) {
            throw new IOException("Tier 1.5 class directory is invalid");
        }
        return real;
    }

    private static Path requireFile(Path root, Path path, String filenamePattern) throws IOException {
        Path real = path.toRealPath();
        if (!Files.isRegularFile(real) || !real.startsWith(root) || !real.getFileName().toString().matches(filenamePattern)
            || real.getFileName().toString().contains("-sources") || real.getFileName().toString().contains("-javadoc")) {
            throw new IOException("Tier 1.5 probe jar is invalid");
        }
        return real;
    }
}
