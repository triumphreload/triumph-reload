package com.triumphinteractive.reload.verification.proof;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClasspathSnapshotTest {
    @TempDir
    Path root;

    @Test
    void rejectsCheckoutRoot() {
        assertThrows(IOException.class, () -> capture(root));
    }

    @Test
    void rejectsSourceAndGitDirectories() throws Exception {
        for (final String directory : List.of("src/main", "grails-app/controllers", "build/classes/.git")) {
            final Path source = Files.createDirectories(root.resolve(directory));
            assertThrows(IOException.class, () -> capture(source));
        }
    }

    @Test
    void repeatedlyRestoresThePreCompilerBaselineIncludingEmptyDirectories() throws Exception {
        final Path output = Files.createDirectories(root.resolve("build/classes"));
        final Path empty = Files.createDirectory(output.resolve("original"));
        final Path existing = Files.writeString(output.resolve("Example.class"), "original");
        final ClasspathSnapshot snapshot = capture(output);
        for (final String value : List.of("first", "second")) {
            Files.writeString(existing, value);
            Files.delete(empty);
            final Path generated = Files.createDirectories(output.resolve("pkg/nested"));
            Files.writeString(generated.resolve("New.class"), value);
            snapshot.restore();
            assertEquals("original", Files.readString(existing));
            org.junit.jupiter.api.Assertions.assertTrue(Files.isDirectory(empty));
            assertFalse(Files.exists(output.resolve("pkg")));
        }
    }

    @Test
    void restoresExactBytesAndMissingFilesWithoutRewritingUnchangedFiles() throws Exception {
        final Path output = Files.createDirectories(root.resolve("build/classes"));
        final Path kept = Files.writeString(output.resolve("Kept.class"), "unchanged");
        final Path edited = Files.writeString(output.resolve("Edited.class"), "before");
        final Path nested = Files.createDirectories(output.resolve("pkg"));
        final Path removed = Files.writeString(nested.resolve("Removed.class"), "original");
        final FileTime marker = FileTime.fromMillis(1_600_000_000_000L);
        Files.setLastModifiedTime(kept, marker);
        Files.setLastModifiedTime(edited, marker);
        final ClasspathSnapshot snapshot = capture(output);

        Files.writeString(edited, "edited");
        Files.setLastModifiedTime(edited, marker);
        Files.delete(removed);
        Files.delete(nested);
        final Path added = Files.writeString(output.resolve("Added.class"), "added");
        snapshot.restore();

        assertEquals("unchanged", Files.readString(kept));
        assertEquals(marker, Files.getLastModifiedTime(kept));
        assertEquals("before", Files.readString(edited));
        assertEquals("original", Files.readString(removed));
        assertFalse(Files.exists(added));
    }

    private static void linkDirectory(final Path alias, final Path target) throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            final Process link = new ProcessBuilder("cmd", "/c", "mklink", "/J", alias.toString(), target.toString())
                .redirectErrorStream(true).start();
            final String log = new String(link.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, link.waitFor(), log);
        } else {
            Files.createSymbolicLink(alias, target);
        }
    }

    @Test
    void restoresOutputWhenCheckoutAndClasspathUseADirectoryAlias() throws Exception {
        final Path repo = Files.createDirectory(root.resolve("repo"));
        final Path output = Files.createDirectories(repo.resolve("build/classes"));
        final Path original = output.resolve("Example.class");
        Files.writeString(original, "original");
        final Path alias = root.resolve("checkout-alias");
        linkDirectory(alias, repo);
        try {
            for (final Path workingDirectory : List.of(alias, repo)) {
                final ClasspathSnapshot snapshot = ClasspathSnapshot.capture(
                    List.of("-cp", alias.resolve("build/classes").toString()), workingDirectory);
                Files.writeString(original, "changed");
                snapshot.restore();
                assertEquals("original", Files.readString(original));
            }
        } finally {
            Files.delete(alias);
        }
    }

    @Test
    void refusesRestoreThroughReplacedDirectoryLink() throws Exception {
        final Path output = Files.createDirectories(root.resolve("build/classes"));
        Files.writeString(output.resolve("Example.class"), "original");
        final ClasspathSnapshot snapshot = capture(output);
        final Path target = Files.createDirectories(root.resolve("outside"));
        Files.writeString(target.resolve("Example.class"), "untouched");
        Files.move(output, output.resolveSibling("saved"));
        linkDirectory(output, target);
        try {
            assertThrows(IOException.class, snapshot::restore);
            assertEquals("untouched", Files.readString(target.resolve("Example.class")));
        } finally {
            Files.delete(output);
        }
    }

    @Test
    void rejectsNewlyLinkedPackageEvenWhenBytesMatchOrTheFileIsMissing() throws Exception {
        final Path output = Files.createDirectories(root.resolve("build/classes"));
        final Path pkg = Files.createDirectory(output.resolve("pkg"));
        final Path original = Files.writeString(Files.createDirectory(pkg.resolve("nested")).resolve("A.class"), "same");
        final ClasspathSnapshot snapshot = capture(output);
        snapshot.restore();
        final Path target = root.resolve("outside");
        Files.move(pkg, target);
        linkDirectory(pkg, target);
        try {
            assertThrows(IOException.class, snapshot::restore);
            Files.delete(target.resolve("nested/A.class"));
            Files.delete(target.resolve("nested"));
            assertThrows(IOException.class, snapshot::restore);
            assertFalse(Files.exists(original));
            assertFalse(Files.exists(target.resolve("nested")));
        } finally {
            Files.delete(pkg);
        }
    }

    private ClasspathSnapshot capture(final Path directory) throws IOException {
        return ClasspathSnapshot.capture(List.of("-cp", directory.toString()), root);
    }
}
