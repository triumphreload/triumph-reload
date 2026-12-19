package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClasspathHasherTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void isDeterministicAndChangesWhenClassFileMetadataChanges() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        final Path classFile = Files.writeString(outputDirectory.resolve("Example.class"), "one");

        final String first = ClasspathHasher.hash(List.of(outputDirectory));
        final String second = ClasspathHasher.hash(List.of(outputDirectory));
        Files.writeString(classFile, "a longer replacement");
        final String changed = ClasspathHasher.hash(List.of(outputDirectory));

        assertEquals(first, second);
        assertNotEquals(first, changed);
    }
}
