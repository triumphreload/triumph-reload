package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.engine.CompilationResult;
import com.triumphinteractive.reload.engine.IncrementalCompiler;

final class GrailsTagLibIncrementalCompileTest {
    private static final String TAG_LIB_CLASS = "com.triumphinteractive.reload.grails.ProbeTagLib";
    private static final String TAG_LIB_SOURCE = """
        package com.triumphinteractive.reload.grails
        class ProbeTagLib {
            static namespace = 'probe'
            static returnObjectForTags = ['evidence']
            def evidence = { attrs ->
                'taglib-v1'
            }
        }
        """;

    @TempDir
    Path temporaryDirectory;

    @Test
    void compilesAndRecompilesGrailsTagLibWithoutDuplicateInjectedMethods() throws Exception {
        final Path source = temporaryDirectory.resolve(
            "grails-app/taglib/com/triumphinteractive/reload/grails/ProbeTagLib.groovy");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, TAG_LIB_SOURCE, StandardCharsets.UTF_8);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(
                List.of(source), output, output, GrailsTagLibIncrementalCompileTest.class.getClassLoader());

            assertTrue(first.success(), () -> String.join(System.lineSeparator(), first.diagnostics()));
            assertTrue(first.classBytes().containsKey(TAG_LIB_CLASS));

            Files.writeString(
                source, TAG_LIB_SOURCE.replace("taglib-v1", "taglib-v2"), StandardCharsets.UTF_8);
            final CompilationResult second = compiler.compile(
                List.of(source), output, output, GrailsTagLibIncrementalCompileTest.class.getClassLoader());

            assertTrue(second.success(), () -> String.join(System.lineSeparator(), second.diagnostics()));
            assertTrue(second.classBytes().containsKey(TAG_LIB_CLASS));
        }
    }
}
