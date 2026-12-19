package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ProofRunLockTest {
    public static void main(final String[] args) throws Exception {
        try (var owner = ProofRunLock.acquire(Path.of(args[0]))) {
            assertNotNull(owner);
            System.out.println("ACQUIRED");
        } catch (IOException exception) {
            System.out.println("REFUSED");
        }
    }

    @Test
    void separateProcessCannotBypassLockWhenBuildOutputIsDeleted(@TempDir final Path root) throws Exception {
        final Path build = Files.createDirectories(root.resolve("verification-runner/build"));
        try (var owner = ProofRunLock.acquire(root)) {
            assertNotNull(owner);
            Files.delete(build);
            assertTrue(childResult(root).contains("REFUSED"));
        }
        assertTrue(childResult(root).contains("ACQUIRED"));
    }

    private static String childResult(final Path root) throws Exception {
        final Process process = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
            System.getProperty("triumph.proof.test-classpath"), ProofRunLockTest.class.getName(), root.toString())
            .redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertTrue(process.exitValue() == 0);
            return new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void refusesConcurrentRunsAndReleasesForTheNextRun(@TempDir final Path root) throws Exception {
        try (var first = ProofRunLock.acquire(root)) {
            assertNotNull(first);
            final IOException refused = assertThrows(IOException.class, () -> ProofRunLock.acquire(root));
            assertTrue(refused.getMessage().contains("concurrent runs are refused"));
        }
        try (var next = ProofRunLock.acquire(root)) {
            assertNotNull(next);
        }
    }
}
