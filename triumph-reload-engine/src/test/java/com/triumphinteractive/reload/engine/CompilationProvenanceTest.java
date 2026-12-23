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
    void markerOutsideTheClassOutputCertifiesTheClassesAndLeavesTheOutputUntouched() throws Exception {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("src"));
        final Path output = Files.createDirectories(temporaryDirectory.resolve("classes"));
        final Path snapshot = temporaryDirectory.resolve("tmp/source.snapshot");
        final Path marker = temporaryDirectory.resolve("tmp/compilation.provenance");
        Files.writeString(sourceRoot.resolve("Example.java"), "class Example {}", StandardCharsets.UTF_8);
        Files.write(output.resolve("Example.class"), new byte[] {1, 2, 3});
        // A marker that an earlier version left in the class output is removed, not trusted.
        Files.writeString(output.resolve(CompilationProvenance.FILE_NAME), "stale");

        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot, marker);
        assertFalse(Files.exists(output.resolve(CompilationProvenance.FILE_NAME)));
        assertTrue(CompilationProvenance.publish(List.of(sourceRoot), output, snapshot, marker));

        assertTrue(Files.isRegularFile(marker));
        assertFalse(Files.exists(snapshot));
        try (var files = Files.list(output)) {
            assertEquals(List.of("Example.class"), files.map(file -> file.getFileName().toString()).toList());
        }
        assertTrue(CompilationProvenance.matches(List.of(sourceRoot), output, marker));
        // Without the system property the engine looks in the class output, where there is none.
        assertFalse(CompilationProvenance.matches(List.of(sourceRoot), output));

        Files.write(output.resolve("Example.class"), new byte[] {4});
        assertFalse(CompilationProvenance.matches(List.of(sourceRoot), output, marker));
    }

    @Test
    void sourceChangedAfterCaptureIsReportedWithoutAnExceptionAndRemovesEveryMarker() throws Exception {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("src"));
        final Path source = sourceRoot.resolve("Example.java");
        final Path output = Files.createDirectories(temporaryDirectory.resolve("classes"));
        final Path snapshot = temporaryDirectory.resolve("tmp/source.snapshot");
        final Path marker = temporaryDirectory.resolve("tmp/compilation.provenance");
        Files.writeString(source, "class Example {}", StandardCharsets.UTF_8);
        Files.write(output.resolve("Example.class"), new byte[] {1, 2, 3});
        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot, marker);
        assertTrue(CompilationProvenance.publish(List.of(sourceRoot), output, snapshot, marker));

        // The next build captures, and then something rewrites a source before the compiler reads it.
        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot, marker);
        assertFalse(Files.exists(marker), "the capture removes the marker of the previous compilation");
        Files.writeString(marker, "stale");
        Files.writeString(output.resolve(CompilationProvenance.FILE_NAME), "stale");
        Files.writeString(source, "class Example { int changed; }", StandardCharsets.UTF_8);

        assertFalse(CompilationProvenance.publish(List.of(sourceRoot), output, snapshot, marker));

        assertFalse(Files.exists(marker));
        assertFalse(Files.exists(output.resolve(CompilationProvenance.FILE_NAME)));
        assertFalse(Files.exists(snapshot));
        assertFalse(CompilationProvenance.matches(List.of(sourceRoot), output, marker));
    }

    @Test
    void publishWithoutCaptureThrowsAndRemovesAStaleMarker() throws Exception {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("src"));
        final Path output = Files.createDirectories(temporaryDirectory.resolve("classes"));
        final Path marker = temporaryDirectory.resolve("tmp/compilation.provenance");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "stale");

        assertThrows(IOException.class, () -> CompilationProvenance.publish(
            List.of(sourceRoot), output, temporaryDirectory.resolve("missing.snapshot"), marker));

        assertFalse(Files.exists(marker));
    }

    @Test
    void engineReadsTheMarkerThatTheSystemPropertyNamesAndOtherwiseTheOneInTheClassOutput() throws Exception {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("src"));
        final Path output = Files.createDirectories(temporaryDirectory.resolve("classes"));
        final Path snapshot = temporaryDirectory.resolve("tmp/source.snapshot");
        final Path marker = temporaryDirectory.resolve("tmp/compilation.provenance");
        Files.writeString(sourceRoot.resolve("Example.java"), "class Example {}", StandardCharsets.UTF_8);
        Files.write(output.resolve("Example.class"), new byte[] {1, 2, 3});
        CompilationProvenance.capture(List.of(sourceRoot), output, snapshot, marker);
        assertTrue(CompilationProvenance.publish(List.of(sourceRoot), output, snapshot, marker));
        final String previous = System.getProperty(CompilationProvenance.FILE_PROPERTY);
        try {
            System.clearProperty(CompilationProvenance.FILE_PROPERTY);
            assertEquals(output.resolve(CompilationProvenance.FILE_NAME), CompilationProvenance.markerFile(output));
            assertFalse(CompilationProvenance.matches(List.of(sourceRoot), output));

            System.setProperty(CompilationProvenance.FILE_PROPERTY, marker.toString());
            assertEquals(marker, CompilationProvenance.markerFile(output));
            assertTrue(CompilationProvenance.matches(List.of(sourceRoot), output));

            // A named marker is the only one. A file in the class output is then never consulted.
            Files.copy(marker, output.resolve(CompilationProvenance.FILE_NAME));
            System.setProperty(CompilationProvenance.FILE_PROPERTY, temporaryDirectory.resolve("absent").toString());
            assertFalse(CompilationProvenance.matches(List.of(sourceRoot), output));

            System.setProperty(CompilationProvenance.FILE_PROPERTY, " ");
            assertEquals(output.resolve(CompilationProvenance.FILE_NAME), CompilationProvenance.markerFile(output));
            assertTrue(CompilationProvenance.matches(List.of(sourceRoot), output));
        } finally {
            if (previous == null) {
                System.clearProperty(CompilationProvenance.FILE_PROPERTY);
            } else {
                System.setProperty(CompilationProvenance.FILE_PROPERTY, previous);
            }
        }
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
