package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompilationProvenanceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void sourceChangedAfterCompilerCaptureCannotPublishProvenance() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("src");
        final Path source = sourceRoot.resolve("Example.java");
        final Path output = temporaryDirectory.resolve("classes");
        final Path snapshot = temporaryDirectory.resolve("snapshot/source.sha256");
        Files.createDirectories(sourceRoot);
        Files.createDirectories(output);
        Files.writeString(source, "class Example {}", StandardCharsets.UTF_8);
        Files.write(output.resolve("Example.class"), new byte[] {1, 2, 3});
        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot);

        Files.writeString(source, "class Example { int changed; }", StandardCharsets.UTF_8);

        assertThrows(IOException.class,
            () -> CompilationProvenance.publish(List.of(sourceRoot), output, snapshot));
        assertFalse(Files.exists(output.resolve(CompilationProvenance.FILE_NAME)));
    }

    @Test
    void sourcesBehindALinkedDirectoryAreNotPartOfTheProvenance() throws Exception {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("src"));
        final Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
        final Path output = Files.createDirectories(temporaryDirectory.resolve("classes"));
        final Path snapshot = temporaryDirectory.resolve("snapshot/source.sha256");
        Files.writeString(sourceRoot.resolve("Example.java"), "class Example {}");
        final Path hidden = Files.writeString(outside.resolve("Hidden.java"), "class Hidden {}");
        final Path linked = sourceRoot.resolve("linked");
        if (System.getProperty("os.name").startsWith("Windows")) {
            assertEquals(0, new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", linked.toString(), outside.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor());
        } else {
            Files.createSymbolicLink(linked, outside);
        }
        try {
            CompilationProvenance.capture(List.of(sourceRoot), output, snapshot);
            Files.writeString(hidden, "class Hidden { int changed; }");
            CompilationProvenance.publish(List.of(sourceRoot), output, snapshot);
            assertTrue(CompilationProvenance.matches(List.of(sourceRoot), output));
        } finally {
            Files.deleteIfExists(linked);
        }
    }

    @Test
    void publishWithoutCompilerCaptureCannotForgeProvenance() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("src");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(sourceRoot);
        Files.createDirectories(output);

        assertThrows(IOException.class, () -> CompilationProvenance.publish(
            List.of(sourceRoot), output, temporaryDirectory.resolve("missing.snapshot")));
        assertFalse(Files.exists(output.resolve(CompilationProvenance.FILE_NAME)));
    }
}
