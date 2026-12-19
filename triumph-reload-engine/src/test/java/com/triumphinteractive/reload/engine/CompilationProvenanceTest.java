package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
