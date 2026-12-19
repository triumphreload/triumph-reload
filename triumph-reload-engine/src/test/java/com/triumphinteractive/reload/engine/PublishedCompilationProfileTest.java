package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class PublishedCompilationProfileTest {
    @TempDir
    Path directory;

    @Test
    void javaAttributedReleaseWinsWhenUnattributedHelperIsEncounteredFirst() throws Exception {
        assertReleaseForOrderedEvidence(25, classHeader(8, null), classHeader(25, "Application.java"));
        assertReleaseForOrderedEvidence(25, classHeader(21, null), classHeader(25, "Application.java"));
        assertReleaseForOrderedEvidence(21, classHeader(25, null), classHeader(21, "Application.java"));
    }

    @Test
    void javaAttributedReleaseWinsWhenUnattributedHelperIsEncounteredLast() throws Exception {
        assertReleaseForOrderedEvidence(25, classHeader(25, "Application.java"), classHeader(8, null));
        assertReleaseForOrderedEvidence(25, classHeader(25, "Application.java"), classHeader(21, null));
        assertReleaseForOrderedEvidence(21, classHeader(21, "Application.java"), classHeader(25, null));
    }

    @ParameterizedTest
    @CsvSource({"8,25", "25,8", "21,25", "25,21", "8,8"})
    void unattributedReleaseFallbackUsesMaximumHeaderRegardlessOfOrder(final int first, final int second)
        throws Exception {
        assertReleaseForOrderedEvidence(Math.max(first, second), classHeader(first, null), classHeader(second, null));
    }

    private void assertReleaseForOrderedEvidence(final int expected, final byte[]... classes) throws Exception {
        final var evidence = new PublishedCompilationProfile.ClassEvidence();
        final var observe = PublishedCompilationProfile.ClassEvidence.class.getDeclaredMethod("observe", byte[].class);
        observe.setAccessible(true);
        for (final byte[] bytes : classes) {
            observe.invoke(evidence, (Object) bytes);
        }
        assertEquals(expected, PublishedCompilationProfile.of(evidence, false).release());
    }

    private byte[] classHeader(final int release, final String source) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(release + 44, Opcodes.ACC_PUBLIC, "Example", null, "java/lang/Object", null);
        if (source != null) {
            writer.visitSource(source, null);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void sourceLessPublishedClassUsesItsNewerHeaderReleaseWithoutGuessingCompilerKind() throws Exception {
        final Path source = directory.resolve("Plain.java");
        Files.writeString(source, "public class Plain { public void accept(String input) {} }");
        final Path published = Files.createDirectories(directory.resolve("published"));
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-g:none", "-parameters", "-d", published.toString(), source.toString()));
        final Path classFile = published.resolve("Plain.class");
        final byte[] bytes = Files.readAllBytes(classFile);
        bytes[6] = 0;
        bytes[7] = (byte) org.objectweb.asm.Opcodes.V25;
        Files.write(classFile, bytes);

        final PublishedCompilationProfile profile = profile();
        assertEquals(25, profile.release(), "header-only version fixture must work on a Java 21 test runtime");
        assertFalse(profile.parameters(), "without SourceFile, leave compiler-specific flags unattributed");
        assertFalse(profile.groovyParameters(), "unknown compiler kind must not supply Groovy flags either");
        assertFalse(profile.debug());
        assertFalse(profile.groovyDebug());
    }

    @Test
    void mixedGroovyModesLeaveIndyUnforcedAndReportDiagnostic() throws Exception {
        compileGroovy("Classic", false);
        final Path source = compileGroovy("Indy", true);
        final PublishedCompilationProfile profile = profile();
        assertNull(profile.groovyIndy());
        assertTrue(profile.diagnostics().getFirst().contains("Mixed classic and indy"));
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(source), directory.resolve("stage"),
                directory.resolve("published"), getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            assertEquals(profile.diagnostics(), result.diagnostics());
        }
    }

    @Test
    void indyOnlyOutputSelectsIndyWithoutDiagnostic() throws Exception {
        compileGroovy("Indy", true);
        assertEquals(Boolean.TRUE, profile().groovyIndy());
        assertTrue(profile().diagnostics().isEmpty());
    }

    @Test
    void javaOnlyOutputDoesNotImplyClassicGroovy() throws Exception {
        final Path source = directory.resolve("Plain.java");
        Files.writeString(source, "public class Plain { public String value() { return \"plain\"; } }");
        final Path published = Files.createDirectories(directory.resolve("published"));
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", published.toString(), source.toString()));
        assertEquals(Boolean.TRUE, profile().groovyIndy());
        assertTrue(profile().diagnostics().isEmpty());
    }

    private PublishedCompilationProfile profile() throws Exception {
        return PublishedCompilationProfile.detect(directory.resolve("published"), "", System.getProperty("path.separator"));
    }

    private Path compileGroovy(final String name, final boolean indy) throws Exception {
        final Path source = directory.resolve(name + ".groovy");
        Files.writeString(source, "class " + name + " { String value(Object input) { input.toString() } }");
        final var configuration = new org.codehaus.groovy.control.CompilerConfiguration();
        configuration.setTargetDirectory(directory.resolve("published").toFile());
        configuration.setOptimizationOptions(Map.of("indy", indy));
        try (var loader = new groovy.lang.GroovyClassLoader(getClass().getClassLoader(), configuration)) {
            final var unit = new org.codehaus.groovy.control.CompilationUnit(configuration, null, loader);
            unit.addSource(source.toFile());
            unit.compile();
        }
        return source;
    }
}
