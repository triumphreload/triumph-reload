package com.triumphinteractive.reload.gradle;

import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The expected arguments are those that the launchers of JBR 21.0.11 and JBR 25.0.4.1 passed to a JVM
 * for the same files, read back from its input arguments. {@code AgentOrderFunctionalTest} starts a JVM
 * with an argument file to keep the reader and the launcher together.
 */
final class JvmArgumentFilesTest {
    @TempDir
    Path directory;

    @Test
    void splitsArgumentsAtWhiteSpaceAndSkipsComments() {
        assertEquals(List.of("-Dx=1", "-Dy=2", "-Dz=3", "-Dw=4"), tokens("-Dx=1\f-Dy=2\t-Dz=3\r\n-Dw=4"));
        assertEquals(List.of("-Dreal=1"), tokens("# full comment -Dcommented=1\n-Dreal=1 # trailing -Dtrail=1\n"));
        assertEquals(List.of("-Dreal=1"), tokens("\n\n   #only a comment\r\n\t-Dreal=1"));
        assertEquals(List.of(), tokens(""));
        assertEquals(List.of(), tokens(" \n# nothing"));
        // A backslash has no meaning outside quotes, so a Windows path needs none.
        assertEquals(List.of("-Dback=C:\\dir\\n", "-javaagent:C:\\agents\\tracer.jar=a\\b"),
            tokens("-Dback=C:\\dir\\n -javaagent:C:\\agents\\tracer.jar=a\\b\n"));
    }

    @Test
    void quotesKeepWhiteSpaceAndCanEncloseAPartOfAnArgument() {
        assertEquals(List.of("-Dq=a\tb\\c\"d", "-Ds=x y", "-Dpart=quo tedtail"),
            tokens("\"-Dq=a\\tb\\\\c\\\"d\" '-Ds=x y' -Dpart=\"quo ted\"tail\n"));
        assertEquals(List.of("-Dhash=a#b", "-Dother='x'", "-Dmixed=\"y\""),
            tokens("\"-Dhash=a#b\" \"-Dother='x'\" '-Dmixed=\"y\"'\n"));
        assertEquals(List.of("-Descapes=\n\r\t\fz"), tokens("\"-Descapes=\\n\\r\\t\\f\\z\""));
        // A quoted agent is an agent, also when the quotes enclose only a part of the option.
        assertEquals(List.of("-javaagent:/opt/my agents/tracer.jar=x"),
            tokens("\"-java\"agent:'/opt/my agents/'tracer.jar=x"));
        // An empty argument counts when white space follows it, and not when the file ends with it.
        assertEquals(List.of("-Dempty=", "", "-Dz=1"), tokens("-Dempty=\"\" \"\" -Dz=1\n"));
        assertEquals(List.of("-Da=1"), tokens("-Da=1 \"\""));
        assertEquals(List.of("-Da=1", "x"), tokens("-Da=1 \"x\""));
        assertEquals(List.of("-Dz=1"), tokens("\"\"#comment\n-Dz=1\n"));
    }

    @Test
    void aBackslashAtTheEndOfAQuotedLineContinuesTheArgument() {
        assertEquals(List.of("-Dcont=onetwo"), tokens("\"-Dcont=one\\\n   two\"\n"));
        assertEquals(List.of("-Dcont=onetwo", "-Dn=1"), tokens("\"-Dcont=one\\\r\n\t two\" -Dn=1\r\n"));
        assertEquals(List.of("-javaagent:/opt/tracer.jar"), tokens("\"-java\\\n    agent:/opt/tracer.jar\""));
    }

    @Test
    void aFileIsReadByteForByteAndItsMarkIsNotRemoved() {
        // The launcher does not skip a byte order mark, so the first argument is not the option it looks like.
        final byte[] marked = join(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
            "-Dbom=1 -Dplain=2".getBytes(StandardCharsets.US_ASCII));
        final List<String> tokens = JvmArgumentFiles.tokens(marked);
        assertEquals(2, tokens.size(), tokens.toString());
        assertTrue(tokens.get(0).endsWith("-Dbom=1") && !tokens.get(0).startsWith("-D"), tokens.toString());
        assertEquals("-Dplain=2", tokens.get(1));
    }

    /** Where a launcher is lenient, an option could hide. The reader refuses such a file. */
    @Test
    void refusesWhatALauncherReadsInAWayThatItDoesNotLook() {
        // The launcher ends a quote with its line, and keeps the argument.
        assertRefused("a quote is not closed on its line", "\"-Dopen=has space\n-Dnextline=1\n");
        assertRefused("a quote is not closed on its line", "-Da=1 '-javaagent:/opt/x.jar\r\n");
        assertRefused("a quote is not closed at the end of the file", "-Dlast=1 \"-Deof=open quote");
        assertRefused("a quote is not closed at the end of the file", "\"-Dcont=one\\");
        assertRefused("a quote is not closed at the end of the file", "\"-Dcont=one\\\n   ");
        // It drops the text before a # inside an argument, or joins a quoted part to the next
        // argument: this one becomes -javaagent:/opt/x.jar on JBR 21 and 25.
        assertRefused("a # follows the text of an argument", "\"-java\"#x\nagent:/opt/x.jar\n");
        assertRefused("a # follows the text of an argument", "-Da=b#c -Dafter=1\n");
        assertRefused("a # follows the text of an argument", "-Dz=1 \"\"x#\n");
        // C strings end at a NUL, and a Windows launcher stops reading at Ctrl-Z.
        assertRefused("a NUL or Ctrl-Z character", "-Dnul=a\0b -Dafternul=1\n");
        assertRefused("a NUL or Ctrl-Z character", "-Dx=1\u001a-javaagent:/opt/x.jar\n");
        assertRefused("a NUL or Ctrl-Z character", new String(
            "-javaagent:/opt/x.jar".getBytes(StandardCharsets.UTF_16LE), StandardCharsets.ISO_8859_1));
    }

    @Test
    void expandsFilesAsTheLauncherDoesAndRemembersThoseWithAgents() throws IOException {
        Files.writeString(directory.resolve("heap.txt"), "-Xmx512m\n");
        Files.createDirectories(directory.resolve("sub"));
        Files.writeString(directory.resolve("sub/agents.txt"), "-Dbefore=1 -javaagent:/opt/tracer.jar=secret\n");
        Files.writeString(directory.resolve("hotswap.txt"), "-XX:HotswapAgent=fatjar");
        final Path absolute = Files.writeString(directory.resolve("absolute.txt"), "-Dabsolute=1\n").toAbsolutePath();

        final JvmArgumentFiles.Expansion plain = expand("-Xms64m", "-Dname=@value", "@");
        assertEquals(List.of("-Xms64m", "-Dname=@value", "@"), plain.arguments());
        assertEquals(List.of(), plain.agentFiles());

        // Each file in its place, relative to the working directory of the JVM or absolute.
        final JvmArgumentFiles.Expansion expansion = expand(
            "-javaagent:own.jar", "@heap.txt", "@sub/agents.txt", "-Dlast=1", "@" + absolute, "@hotswap.txt");
        assertEquals(List.of("-javaagent:own.jar", "-Xmx512m", "-Dbefore=1", "-javaagent:/opt/tracer.jar=secret",
            "-Dlast=1", "-Dabsolute=1", "-XX:HotswapAgent=fatjar"), expansion.arguments());
        assertEquals(List.of("@sub/agents.txt", "@hotswap.txt"), expansion.agentFiles());
        final GradleException explained = expansion.explain(new GradleException("rejected."));
        assertEquals("rejected. The JVM reads the argument files among its arguments, and Java agent options come"
            + " from @sub/agents.txt and @hotswap.txt.", explained.getMessage());
        assertFalse(explained.getMessage().contains("secret"));
        final GradleException unexplained = new GradleException("rejected.");
        assertEquals(unexplained, plain.explain(unexplained));

        // @@ stands for a literal @, and nothing is expanded after --disable-@files, also from a file.
        assertEquals(List.of("@heap.txt", "-Xmx512m", "--disable-@files", "@heap.txt", "@@heap.txt"),
            expand("@@heap.txt", "@heap.txt", "--disable-@files", "@heap.txt", "@@heap.txt").arguments());
        Files.writeString(directory.resolve("disable.txt"), "-Dbefore=1\n--disable-@files\n-Dafter=1\n");
        assertEquals(List.of("-Dbefore=1", "--disable-@files", "-Dafter=1", "@sub/agents.txt"),
            expand("@disable.txt", "@sub/agents.txt").arguments());
    }

    @Test
    void refusesAFileThatCannotBeReadOrThatNamesAnotherFile() throws IOException {
        final GradleException missing = assertThrows(GradleException.class, () -> expand("-Xmx1g", "@missing.txt"));
        assertTrue(missing.getMessage().startsWith(":bootRun: Triumph Reload can't check the JVM argument file"
            + " @missing.txt, because it can't be read from the working directory " + directory), missing.getMessage());
        assertThrows(GradleException.class, () -> expand("@" + directory));
        assertThrows(GradleException.class, () -> expand("@\0bad"));

        // A launcher takes a file name inside a file as it is. So nothing can hide a level deeper, and a
        // file that names itself is no loop.
        Files.writeString(directory.resolve("inner.txt"), "-javaagent:/opt/hidden.jar\n");
        Files.writeString(directory.resolve("outer.txt"), "-Dnested=1\n@inner.txt\n");
        final GradleException nested = assertThrows(GradleException.class, () -> expand("@outer.txt"));
        assertTrue(nested.getMessage().contains(":bootRun: the JVM argument file @outer.txt contains the argument"
            + " @inner.txt. A JVM does not read an argument file that is named inside an argument file"),
            nested.getMessage());
        Files.writeString(directory.resolve("loop.txt"), "-Dloop=1 @loop.txt\n");
        assertThrows(GradleException.class, () -> expand("@loop.txt"));
        Files.writeString(directory.resolve("escaped.txt"), "@@inner.txt\n");
        assertThrows(GradleException.class, () -> expand("@escaped.txt"));
        // A single @ in a file is an argument like on the command line.
        Files.writeString(directory.resolve("single.txt"), "-Da=1 @ -Db=2\n");
        assertEquals(List.of("-Da=1", "@", "-Db=2"), expand("@single.txt").arguments());

        Files.writeString(directory.resolve("open.txt"), "-Xmx1g\n\"-javaagent:/opt/x.jar=token=super-secret\n");
        final GradleException misleading = assertThrows(GradleException.class, () -> expand("@open.txt"));
        assertTrue(misleading.getMessage().contains("can't check the JVM argument file @open.txt, because a quote is"
            + " not closed on its line. A JVM can read such a file in another way than it looks"),
            misleading.getMessage());
        assertFalse(misleading.getMessage().contains("super-secret"), misleading.getMessage());
    }

    private JvmArgumentFiles.Expansion expand(final String... arguments) {
        return JvmArgumentFiles.expand(":bootRun", List.of(arguments), directory);
    }

    private static List<String> tokens(final String content) {
        return JvmArgumentFiles.tokens(content.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void assertRefused(final String reason, final String content) {
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> tokens(content),
            content);
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    private static byte[] join(final byte[] first, final byte[] second) {
        final byte[] joined = new byte[first.length + second.length];
        System.arraycopy(first, 0, joined, 0, first.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }
}
