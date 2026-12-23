package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DirectoryLinksTest {
    @TempDir
    private Path directory;

    @Test
    void findsAJunctionOrDirectoryLinkAnywhereBelowTheRoot() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("root"));
        final Path outside = Files.createDirectories(directory.resolve("outside/nested"));
        Files.writeString(outside.resolve("page.html"), "outside");
        final Path link = link(root.resolve("linked"), outside.getParent());

        assertTrue(DirectoryLinks.isLink(link));
        assertEquals(link.toAbsolutePath().normalize(),
            DirectoryLinks.firstLink(root, link.resolve("nested/page.html")));
        assertEquals(link.toAbsolutePath().normalize(),
            DirectoryLinks.firstLink(link, link.resolve("nested")), "the root itself must not be a link either");
    }

    @Test
    void aLinkWhoseTargetIsInsideTheSameParentIsStillALink() throws Exception {
        final Path target = Files.createDirectories(directory.resolve("target"));
        assertTrue(DirectoryLinks.isLink(link(directory.resolve("sibling"), target)));
    }

    @Test
    void aLinkWithoutATargetIsALink() throws Exception {
        final Path target = Files.createDirectories(directory.resolve("target"));
        final Path link = link(directory.resolve("dangling"), target);
        Files.delete(target);
        assertTrue(DirectoryLinks.isLink(link));
    }

    @Test
    void ordinaryAndMissingPathsAreNotLinks() throws Exception {
        final Path file = Files.writeString(
            Files.createDirectories(directory.resolve("root/a/b")).resolve("file.txt"), "text");
        final Path root = directory.resolve("root");
        assertFalse(DirectoryLinks.isLink(root));
        assertNull(DirectoryLinks.firstLink(root, root));
        assertNull(DirectoryLinks.firstLink(root, file));
        assertNull(DirectoryLinks.firstLink(root, root.resolve("missing/other.txt")));
        assertThrows(IOException.class, () -> DirectoryLinks.firstLink(root, directory.resolve("root/../other")));
    }

    @Test
    void aLinkAboveTheRootOnlyRelocatesTheProject() throws Exception {
        final Path project = Files.createDirectories(directory.resolve("project/src"));
        final Path relocated = link(directory.resolve("relocated"), project.getParent());
        assertNull(DirectoryLinks.firstLink(relocated.resolve("src"), relocated.resolve("src/page.html")));
    }

    /** Creates a junction on Windows, which needs no privilege, and a symbolic link elsewhere. */
    private static Path link(final Path link, final Path target) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            return Files.createSymbolicLink(link, target);
        }
        final Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS), "mklink did not finish");
        assertEquals(0, process.exitValue(), "mklink failed");
        assertFalse(Files.isSymbolicLink(link), "Java must not see the junction, or this test proves nothing");
        return link;
    }
}
