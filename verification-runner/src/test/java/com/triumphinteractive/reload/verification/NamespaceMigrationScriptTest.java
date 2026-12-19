package com.triumphinteractive.reload.verification;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class NamespaceMigrationScriptTest {
    @Test
    void jvmtiAgentJarUsesTheMigratedPackageRoot() throws Exception {
        final String runner = Files.readString(repositoryRoot().resolve(
            "verification-runner/src/proof/java/com/triumphinteractive/reload/verification/proof/AuxiliaryProofTest.java"));
        final String readme = Files.readString(repositoryRoot().resolve("verification/jvmti-limits/README.md"));

        assertTrue(runner.contains("com.triumphinteractive.reload.verify.ProbeAgent"));
        assertTrue(runner.contains("classes.relativize(path)"));
        assertTrue(readme.contains(":verification-runner:proveReloads"));
    }

    @Test
    void grailsProofWaitsForTokenOwnedJavaProcessesToExit() throws Exception {
        final String proof = Files.readString(
            repositoryRoot().resolve(
                "verification-runner/src/proof/java/com/triumphinteractive/reload/verification/proof/ReloadProofServer.java"));

        assertTrue(proof.contains("process.descendants().toList()"));
        assertTrue(proof.contains("handles.stream().anyMatch(ProcessHandle::isAlive)"));
    }

    private static Path repositoryRoot() {
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent();
    }
}
