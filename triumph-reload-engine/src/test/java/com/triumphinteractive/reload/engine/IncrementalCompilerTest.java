package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.ShapeComparator;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class IncrementalCompilerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void relatedCompilersSerializeLoaderScopedTransforms() throws Exception {
        final Path source = temporaryDirectory.resolve("Greeting.groovy");
        Files.writeString(source, "class Greeting { String message() { 'hello' } }");
        final var entered = new java.util.concurrent.CountDownLatch(1);
        final var release = new java.util.concurrent.CountDownLatch(1);
        final ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.equals("org.codehaus.groovy.control.CompilerConfiguration")) {
                    entered.countDown();
                    try {
                        if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new ClassNotFoundException("Timed out waiting for test compile release");
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new ClassNotFoundException(name, interrupted);
                    }
                }
                return super.loadClass(name, resolve);
            }
        };
        final var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (IncrementalCompiler main = new IncrementalCompiler();
             IncrementalCompiler background = new IncrementalCompiler(main)) {
            final Future<CompilationResult> first = executor.submit(() -> background.compile(
                List.of(source), temporaryDirectory.resolve("background"), loader));
            try {
                assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
                final var secondStarted = new java.util.concurrent.CountDownLatch(1);
                final Future<CompilationResult> second = executor.submit(() -> {
                    secondStarted.countDown();
                    return main.compile(List.of(source), temporaryDirectory.resolve("main"));
                });
                assertTrue(secondStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));
                assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> second.get(1, java.util.concurrent.TimeUnit.SECONDS),
                    "A related compile must wait while loader-scoped transforms are active");
                release.countDown();
                assertTrue(first.get(10, java.util.concurrent.TimeUnit.SECONDS).success());
                assertTrue(second.get(10, java.util.concurrent.TimeUnit.SECONDS).success());
            } finally {
                release.countDown();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void compilesValidSourceAndReturnsGeneratedBytes() throws Exception {
        final Path source = writeSource("""
            package example;
            public class Greeting {
                public String message() { return "hello"; }
            }
            """);
        final Path output = temporaryDirectory.resolve("classes");

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(source), output);

            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));
            assertTrue(result.classBytes().containsKey("example.Greeting"));
            assertEquals(Set.of("example.Greeting"), result.sourceOwnership().get(source.toAbsolutePath().normalize()));
            assertArrayEquals(
                Files.readAllBytes(output.resolve("example/Greeting.class")),
                result.classBytes().get("example.Greeting"));
        }
    }

    @Test
    void retainsPublishedParameterMetadataAndDebugInformationForBodyOnlyEdit() throws Exception {
        final Path source = writeSource("""
            package example;
            public class Greeting {
                public String message(String name) { return "hello " + name; }
            }
            """);
        final Path published = temporaryDirectory.resolve("published");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "21", "-parameters", "-g", "-d", published.toString(), source.toString()));
        final byte[] baseline = Files.readAllBytes(published.resolve("example/Greeting.class"));
        Files.writeString(source, """
            package example;
            public class Greeting {
                public String message(String name) { return "goodbye " + name; }
            }
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), temporaryDirectory.resolve("staged"), published, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            final byte[] updated = result.classBytes().get("example.Greeting");
            assertEquals(65, new ClassReader(updated).readUnsignedShort(6));
            assertFalse(ShapeComparator.compare(ClassShapeReader.read(baseline), ClassShapeReader.read(updated))
                .structural());
            final boolean[] metadata = new boolean[2];
            new ClassReader(updated).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                                                 final String signature, final String[] exceptions) {
                    if (!name.equals("message")) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitParameter(final String name, final int access) {
                            metadata[0] = "name".equals(name);
                        }

                        @Override
                        public void visitLocalVariable(final String name, final String descriptor,
                                                       final String signature, final org.objectweb.asm.Label start,
                                                       final org.objectweb.asm.Label end, final int index) {
                            metadata[1] |= "name".equals(name);
                        }
                    };
                }
            }, 0);
            assertTrue(metadata[0], "MethodParameters missing");
            assertTrue(metadata[1], "LocalVariableTable missing");
        }
    }

    @Test
    void recordAndGeneratedParameterNamesDoNotImplyJavacParameters() throws Exception {
        final Path records = writeNamedSource("Records.java", """
            package example;
            record Implicit(String value) {}
            record Compact(String value) { Compact { value = value.trim(); } }
            record Explicit(String value) { Explicit(String value) { this.value = value; } }
            enum Choice { ONE }
            class Outer {
                class Inner { Inner(String value) {} }
                Runnable anonymous() { return new Runnable() { public void run() {} }; }
            }
            """);
        final Path ordinary = writeNamedSource("Ordinary.java", """
            package example;
            public class Ordinary { public String message(String value) { return value; } }
            """);
        final Path without = temporaryDirectory.resolve("without-parameters");
        final Path with = temporaryDirectory.resolve("with-parameters");
        Files.createDirectories(without);
        Files.createDirectories(with);
        final var javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "--release", "21", "-d", without.toString(),
            records.toString(), ordinary.toString()));
        assertEquals(0, javac.run(null, null, null, "--release", "21", "-parameters", "-d", with.toString(),
            records.toString(), ordinary.toString()));

        final String separator = System.getProperty("path.separator");
        assertFalse(PublishedCompilationProfile.detect(without, without.toString(), separator).parameters());
        assertTrue(PublishedCompilationProfile.detect(with, with.toString(), separator).parameters());
    }

    @Test
    void recordAlongsideOrdinaryClassDoesNotMakeBodyEditStructural() throws Exception {
        final Path record = writeNamedSource("Record.java", """
            package example;
            public record Record(String value) {}
            """);
        final Path ordinary = writeNamedSource("Ordinary.java", """
            package example;
            public class Ordinary { public String message(String name) { return "one " + name; } }
            """);
        final Path published = temporaryDirectory.resolve("published");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "21", "-d", published.toString(), record.toString(), ordinary.toString()));
        final byte[] baseline = Files.readAllBytes(published.resolve("example/Ordinary.class"));
        Files.writeString(ordinary, """
            package example;
            public class Ordinary { public String message(String name) { return "two " + name; } }
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(ordinary), temporaryDirectory.resolve("staged"), published, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            assertFalse(ShapeComparator.compare(ClassShapeReader.read(baseline),
                ClassShapeReader.read(result.classBytes().get("example.Ordinary"))).structural());
        }
    }

    @Test
    void uniqueStagingDirectoriesDoNotGrowRetainedOptions() throws Exception {
        final Path source = writeSource(greetingSource("stable"));
        final Path published = temporaryDirectory.resolve("published");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
            .run(null, null, null, "-d", published.toString(), source.toString()));
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            for (int index = 0; index < 200; index++) {
                final CompilationResult result = compiler.compile(List.of(source),
                    temporaryDirectory.resolve("stage-" + index), published, getClass().getClassLoader());
                assertTrue(result.success(), () -> result.diagnostics().toString());
            }
            final var field = IncrementalCompiler.class.getDeclaredField("classEvidence");
            field.setAccessible(true);
            assertEquals(1, ((Map<?, ?>) field.get(compiler)).size());
        }
    }

    @Test
    void publishedClassEvidenceCacheIsBounded() throws Exception {
        final Path source = writeSource(greetingSource("bounded"));
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            for (int index = 0; index < 10; index++) {
                final Path published = temporaryDirectory.resolve("published-bounded-" + index);
                Files.createDirectories(published);
                assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
                    .run(null, null, null, "-d", published.toString(), source.toString()));
                final CompilationResult result = compiler.compile(List.of(source),
                    temporaryDirectory.resolve("stage-bounded-" + index), published, getClass().getClassLoader());
                assertTrue(result.success(), () -> result.diagnostics().toString());
            }
            final var field = IncrementalCompiler.class.getDeclaredField("classEvidence");
            field.setAccessible(true);
            assertTrue(((Map<?, ?>) field.get(compiler)).size() <= 8);
        }
    }

    @Test
    void prewarmedClassScanIsReusedByTheFirstCompile() throws Exception {
        final Path source = writeSource(greetingSource("stable"));
        final Path published = temporaryDirectory.resolve("published-prewarm");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
            .run(null, null, null, "-d", published.toString(), source.toString()));
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            compiler.prewarm(published);
            final var field = IncrementalCompiler.class.getDeclaredField("classEvidence");
            field.setAccessible(true);
            final Map<?, ?> evidence = (Map<?, ?>) field.get(compiler);
            final Object prewarmed = evidence.get(published.toAbsolutePath().normalize());
            assertTrue(prewarmed != null, "prewarm must register the published directory scan");
            final CompilationResult result = compiler.compile(List.of(source),
                temporaryDirectory.resolve("stage-prewarm"), published, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            assertEquals(1, evidence.size());
            assertTrue(prewarmed == evidence.get(published.toAbsolutePath().normalize()),
                "the first compile must reuse the prewarmed scan instead of starting another");
        }
    }

    @Test
    void prewarmOfUnpublishedDirectoryIsRescannedOnceClassesArePublished() throws Exception {
        final Path source = writeSource(greetingSource("later"));
        final Path published = temporaryDirectory.resolve("published-later");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            compiler.prewarm(published);
            final var field = IncrementalCompiler.class.getDeclaredField("classEvidence");
            field.setAccessible(true);
            final Map<?, ?> evidence = (Map<?, ?>) field.get(compiler);
            final Path key = published.toAbsolutePath().normalize();

            Files.createDirectories(published);
            final CompilationResult first = compiler.compile(List.of(source),
                temporaryDirectory.resolve("stage-later-1"), published, getClass().getClassLoader());
            assertTrue(first.success(), () -> first.diagnostics().toString());
            assertFalse(evidence.containsKey(key), "evidence from an empty published directory must not be kept");

            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "-parameters", "-d", published.toString(), source.toString()));
            final CompilationResult second = compiler.compile(List.of(source),
                temporaryDirectory.resolve("stage-later-2"), published, getClass().getClassLoader());
            assertTrue(second.success(), () -> second.diagnostics().toString());
            final Object cached = ((java.util.concurrent.CompletableFuture<?>) evidence.get(key)).join();
            assertFalse(((PublishedCompilationProfile.ClassEvidence) cached).isEmpty(),
                "the compile after publication must rescan and keep real evidence");
        }
    }

    @Test
    void prewarmThatMissedLaterPublishedClassesIsRescannedBeforeFirstUse() throws Exception {
        final Path source = writeSource(greetingSource("partial"));
        final Path published = temporaryDirectory.resolve("published-partial");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
            .run(null, null, null, "-d", published.toString(), source.toString()));
        final Path laterSource = temporaryDirectory.resolve("later-src/example/Later.java");
        Files.createDirectories(laterSource.getParent());
        Files.writeString(laterSource, """
            package example;
            public class Later {
                public String echo(String value) { return value; }
            }
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            compiler.prewarm(published);
            final var field = IncrementalCompiler.class.getDeclaredField("classEvidence");
            field.setAccessible(true);
            final Map<?, ?> evidence = (Map<?, ?>) field.get(compiler);
            final Path key = published.toAbsolutePath().normalize();
            final Object partial = ((java.util.concurrent.CompletableFuture<?>) evidence.get(key)).join();
            assertFalse(PublishedCompilationProfile.of((PublishedCompilationProfile.ClassEvidence) partial, false)
                .parameters(), "the prewarm saw only the class compiled without -parameters");

            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "-parameters", "-d", published.toString(), laterSource.toString()));
            final CompilationResult result = compiler.compile(List.of(source),
                temporaryDirectory.resolve("stage-partial"), published, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            final Object used = ((java.util.concurrent.CompletableFuture<?>) evidence.get(key)).join();
            assertTrue(PublishedCompilationProfile.of((PublishedCompilationProfile.ClassEvidence) used, false)
                .parameters(), "the first compile must rescan once the published classes changed");
        }
    }

    @Test
    void bodySkippingScanStillDetectsDebugAndParameters() throws Exception {
        final Path source = temporaryDirectory.resolve("flags-src/example/Flags.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
            package example;
            public class Flags {
                public String echo(String value) { String copy = value; return copy; }
            }
            """);
        final String separator = System.getProperty("path.separator");
        for (final boolean flags : new boolean[] {false, true}) {
            final Path published = temporaryDirectory.resolve("published-flags-" + flags);
            Files.createDirectories(published);
            final List<String> arguments = new java.util.ArrayList<>(List.of("--release", "21", "-d", published.toString()));
            if (flags) {
                arguments.add("-g");
                arguments.add("-parameters");
            } else {
                // Keeps SourceFile (so the class is attributed to javac) but omits LocalVariableTable.
                arguments.add("-g:source,lines");
            }
            arguments.add(source.toString());
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, arguments.toArray(String[]::new)));
            final PublishedCompilationProfile profile =
                PublishedCompilationProfile.detect(published, published.toString(), separator);
            assertEquals(flags, profile.debug(), "LocalVariableTable evidence for -g");
            assertEquals(flags, profile.parameters(), "MethodParameters evidence for -parameters");
        }
    }

    @Test
    void groovyUsesPublishedParameterAndBytecodeProfile() throws Exception {
        final Path baseline = writeSource("""
            package example;
            public class Greeting { public String message(String name) { return name; } }
            """);
        final Path published = temporaryDirectory.resolve("published");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "21", "-parameters", "-g", "-d", published.toString(), baseline.toString()));
        final Path groovy = writeNamedSource("GroovyMessage.groovy", """
            package example
            class GroovyMessage { String message(String name) { name } }
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(groovy),
                temporaryDirectory.resolve("groovy-stage"), published, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            final byte[] bytes = result.classBytes().get("example.GroovyMessage");
            assertEquals(65, new ClassReader(bytes).readUnsignedShort(6));
            final boolean[] parameters = {false};
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                                                 final String signature, final String[] exceptions) {
                    if (!name.equals("message")) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitParameter(final String name, final int access) {
                            parameters[0] |= "name".equals(name);
                        }
                    };
                }
            }, 0);
            assertTrue(parameters[0], "Groovy MethodParameters missing");
        }
    }

    @Test
    void mixedGrailsOutputKeepsJavacAndGroovycFlagsSeparate() throws Exception {
        // Grails output: javac classes without -parameters (an anonymous class still carries unnamed
        // mandated MethodParameters entries) beside Groovy classes compiled with parameter names.
        final Path javaSource = writeSource("""
            package example;
            public class Greeting {
                public Runnable task() { return new Runnable() { public void run() { } }; }
                public String message(String name) { return name; }
            }
            """);
        final Path published = temporaryDirectory.resolve("published");
        Files.createDirectories(published);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "21", "-d", published.toString(), javaSource.toString()));
        final org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/GroovyProbe", null, "java/lang/Object", null);
        writer.visitSource("GroovyProbe.groovy", null);
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "probe",
            "(Ljava/lang/String;)V", null, null);
        method.visitParameter("value", 0);
        method.visitEnd();
        writer.visitEnd();
        Files.write(published.resolve("example/GroovyProbe.class"), writer.toByteArray());

        final String separator = System.getProperty("path.separator");
        final PublishedCompilationProfile profile =
            PublishedCompilationProfile.detect(published, published.toString(), separator);
        assertFalse(profile.parameters(), "javac must not inherit Groovy parameter names or mandated entries");
        assertTrue(profile.groovyParameters(), "groovyc parameter names must still be detected");
    }

    @Test
    void groovyReloadPreservesPublishedClassicCallSites() throws Exception {
        final Path source = writeNamedSource("GroovyMessage.groovy", """
            package example
            class GroovyMessage { String message(String name) { name.toUpperCase() } }
            """);
        final Path published = temporaryDirectory.resolve("classic-published");
        final var configuration = new org.codehaus.groovy.control.CompilerConfiguration();
        configuration.setTargetDirectory(published.toFile());
        configuration.setTargetBytecode("21");
        configuration.setOptimizationOptions(Map.of("indy", false));
        try (var loader = new groovy.lang.GroovyClassLoader(getClass().getClassLoader(), configuration)) {
            final var unit = new org.codehaus.groovy.control.CompilationUnit(configuration, null, loader);
            unit.addSource(source.toFile());
            unit.compile();
        }
        final byte[] baseline = Files.readAllBytes(published.resolve("example/GroovyMessage.class"));
        Files.writeString(source, Files.readString(source).replace("toUpperCase()", "toLowerCase()"));
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(source),
                temporaryDirectory.resolve("classic-stage"), published, getClass().getClassLoader());
            assertTrue(result.success(), () -> result.diagnostics().toString());
            assertFalse(com.triumphinteractive.reload.core.ShapeComparator.compare(
                com.triumphinteractive.reload.core.ClassShapeReader.read(baseline),
                com.triumphinteractive.reload.core.ClassShapeReader.read(
                    result.classBytes().get("example.GroovyMessage"))).structural());
        }
    }

    @Test
    void detectsProcessorServiceInDirectoryAndArchive() throws Exception {
        final Path published = temporaryDirectory.resolve("published");
        final Path service = temporaryDirectory.resolve("processor/META-INF/services/javax.annotation.processing.Processor");
        Files.createDirectories(service.getParent());
        Files.writeString(service, "example.Processor\n");
        final Path archive = temporaryDirectory.resolve("processor.jar");
        try (var stream = new java.util.zip.ZipOutputStream(Files.newOutputStream(archive))) {
            stream.putNextEntry(new java.util.zip.ZipEntry("META-INF/services/javax.annotation.processing.Processor"));
            stream.write("example.Processor\n".getBytes(StandardCharsets.UTF_8));
            stream.closeEntry();
        }
        final String separator = System.getProperty("path.separator");
        assertFalse(PublishedCompilationProfile.detect(published, published.toString(), separator).processors());
        assertTrue(PublishedCompilationProfile.detect(published, service.getParent().getParent().getParent().toString(),
            separator).processors());
        assertTrue(PublishedCompilationProfile.detect(published, archive.toString(), separator).processors());
    }

    @Test
    void recordsEveryJavaClassGeneratedByEachOriginatingSource() throws Exception {
        final Path source = writeSource("""
            package example;
            class First { static class Nested {} }
            class Second {}
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(source), temporaryDirectory.resolve("classes"));

            assertTrue(result.success(), () -> result.diagnostics().toString());
            assertEquals(
                Set.of("example.First", "example.First$Nested", "example.Second"),
                result.sourceOwnership().get(source.toAbsolutePath().normalize()));
        }
    }

    @Test
    void reportsLineNumberForInvalidSourceWithoutThrowing() throws Exception {
        final Path source = writeSource("""
            package example;
            public class Greeting {
                public String message() { return missing; }
            }
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), temporaryDirectory.resolve("classes"));

            assertFalse(result.success());
            assertTrue(result.diagnostics().stream().anyMatch(message -> message.contains("Greeting.java:3:")),
                () -> result.diagnostics().toString());
        }
    }

    @Test
    void compilesGroovySourceAndReturnsGeneratedBytes() throws Exception {
        final Path source = writeGroovySource("""
            package example
            class Greeting {
                String message() { 'hello-groovy' }
            }
            """);
        final Path output = temporaryDirectory.resolve("classes");

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), output, getClass().getClassLoader());

            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));
            assertTrue(result.classBytes().containsKey("example.Greeting"));
            assertArrayEquals(
                Files.readAllBytes(output.resolve("example/Greeting.class")),
                result.classBytes().get("example.Greeting"));
            assertEquals("hello-groovy", invokeMessage(result.classBytes().get("example.Greeting")));
        }
    }

    @Test
    void ordinaryGroovyCompilesWhenGrailsInjectionIsUnavailable() throws Exception {
        final Path source = writeGroovySource("""
            package example
            class Greeting {
                String message() { 'without-grails' }
            }
            """);
        final ClassLoader withoutGrails = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.equals("org.grails.compiler.injection.GrailsAwareInjectionOperation")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), temporaryDirectory.resolve("classes"), withoutGrails);

            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));
            assertEquals("without-grails", invokeMessage(result.classBytes().get("example.Greeting")));
        }
    }

    @Test
    void recompilesAnAddedGroovyFieldAgainstAParentDefinedClass() throws Exception {
        final Path source = writeGroovySource("""
            package example
            class Greeting {
                String message() { 'one' }
            }
            """);
        final Path output = temporaryDirectory.resolve("classes");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(List.of(source), output, getClass().getClassLoader());
            assertTrue(first.success(), () -> String.join(System.lineSeparator(), first.diagnostics()));
            final ClassLoader parent = new ByteArrayClassLoader().defineGreeting(
                first.classBytes().get("example.Greeting")).getClassLoader();
            Files.writeString(source, """
                package example
                class Greeting {
                    String extra
                    String message() { 'two' }
                }
                """, StandardCharsets.UTF_8);
            final CompilationResult second = compiler.compile(
                List.of(source), output, output, parent);

            assertTrue(second.success(), () -> String.join(System.lineSeparator(), second.diagnostics()));
            final Class<?> redefined = new ByteArrayClassLoader()
                .defineGreeting(second.classBytes().get("example.Greeting"));
            assertEquals(String.class, redefined.getDeclaredField("extra").getType());
            assertEquals("two", invokeMessage(second.classBytes().get("example.Greeting")));
        }
    }

    @Test
    void recompilesAnAddedGroovyFieldWhenPreviousClassFileStaysOnTheCompileClasspath() throws Exception {
        final Path source = writeGroovySource("""
            package example
            class Greeting {
                String message() { 'one' }
            }
            """);
        final Path classPathDirectory = temporaryDirectory.resolve("classes");
        final Path stagingDirectory = temporaryDirectory.resolve("staging");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(
                List.of(source), classPathDirectory, getClass().getClassLoader());
            assertTrue(first.success(), () -> String.join(System.lineSeparator(), first.diagnostics()));
            try (java.net.URLClassLoader parent = new java.net.URLClassLoader(
                new java.net.URL[] {classPathDirectory.toUri().toURL()}, getClass().getClassLoader())) {
                parent.loadClass("example.Greeting");
                Files.writeString(source, """
                    package example
                    class Greeting {
                        String extra
                        String message() { 'two' }
                    }
                    """, StandardCharsets.UTF_8);
                final CompilationResult second = compiler.compile(
                    List.of(source), stagingDirectory, classPathDirectory, parent);

                assertTrue(second.success(), () -> String.join(System.lineSeparator(), second.diagnostics()));
                final Class<?> redefined = new ByteArrayClassLoader()
                    .defineGreeting(second.classBytes().get("example.Greeting"));
                assertEquals(String.class, redefined.getDeclaredField("extra").getType());
                assertEquals("two", invokeMessage(second.classBytes().get("example.Greeting")));
            }
        }
    }

    @Test
    void pureGroovyDefersProcessorDiscoveryUntilJavaActuallyNeedsIt() throws Exception {
        final Path groovy = writeGroovySource("package example; class Greeting {}");
        final Path java = writeNamedSource("Consumer.java", "package example; class Consumer {}");
        final Path output = temporaryDirectory.resolve("processor-discovery");
        final var processors = IncrementalCompiler.class.getDeclaredField("processorsByClasspath");
        processors.setAccessible(true);
        try (var compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(groovy), output).success());
            assertTrue(((Map<?, ?>) processors.get(compiler)).isEmpty());
            assertTrue(compiler.compile(List.of(java), output).success());
            assertEquals(1, ((Map<?, ?>) processors.get(compiler)).size());
        }
    }

    @Test
    void disposableGroovyLoaderSkipsOnlyDirectoriesAlreadySearchedAtLaunch() throws Exception {
        final Path output = Files.createDirectories(temporaryDirectory.resolve("stage"));
        final Path published = Files.createDirectories(temporaryDirectory.resolve("published"));
        final Path resources = Files.createDirectories(temporaryDirectory.resolve("resources with spaces"));
        final Path external = Files.createDirectories(temporaryDirectory.resolve("external"));
        Files.createDirectories(published.resolve("example"));
        Files.write(published.resolve("example/Greeting.class"), new byte[]{1});
        final String separator = java.io.File.pathSeparator;
        final String classpath = String.join(separator,
            output.toString(), published.toString(), resources.toString(), external.toString());
        final Set<String> hidden = Set.of("example.Greeting");
        try (var loader = new java.net.URLClassLoader(
            new java.net.URL[]{published.toUri().toURL(), resources.toUri().toURL()}, null)) {
            final Set<Path> roots = IncrementalCompiler.launchRoots(loader);
            assertTrue(roots.containsAll(List.of(published, resources)));
            final var initial = IncrementalCompiler.groovyClasspath(
                classpath, hidden, output, published, true, roots);
            assertEquals(String.join(separator, output.toString(), resources.toString(), external.toString()),
                initial.full());
            assertEquals(String.join(separator, output.toString(), external.toString()), initial.local());
            assertTrue(initial.siblingDirectories().isEmpty());

            // A class may have been published between compiles. Recheck even unchanged path strings.
            Files.createDirectories(external.resolve("example"));
            Files.write(external.resolve("example/Greeting.class"), new byte[]{2});
            final var second = IncrementalCompiler.groovyClasspath(
                classpath, hidden, output, published, true, roots);
            assertEquals(Set.of(external), second.siblingDirectories());
            assertEquals(output.toString(), second.local());
            assertEquals(String.join(separator, output.toString(), resources.toString()), second.full());

            final var custom = IncrementalCompiler.groovyClasspath(
                classpath, hidden, output, published, false, roots);
            assertEquals(Set.of(published, external), custom.siblingDirectories());
            assertEquals(second.full(), custom.full());
            assertEquals(custom.full(), custom.local());
        }
    }

    @Test
    void inaccessibleParentResourcesKeepTheSiblingLoader() throws Exception {
        final Path published = Files.createDirectories(temporaryDirectory.resolve("unlisted"));
        Files.write(published.resolve("Greeting.class"), new byte[]{1});
        final var unavailable = new ClassLoader() {
            @Override
            public java.util.Enumeration<java.net.URL> getResources(final String name) throws java.io.IOException {
                throw new java.io.IOException("unavailable");
            }
        };
        final var roots = IncrementalCompiler.launchRoots(unavailable);
        assertTrue(roots.isEmpty());
        final var plan = IncrementalCompiler.groovyClasspath(
            published.toString(), Set.of("Greeting"), temporaryDirectory, published, true, roots);
        assertEquals(Set.of(published), plan.siblingDirectories());
        assertEquals("", plan.local());
        assertEquals("", plan.full());
    }

    @Test
    void recompilesGroovyAgainstAnUnchangedClassFromTheHiddenClasspathDirectory() throws Exception {
        final Path greeting = writeGroovySource("""
            package example
            class Greeting {
                String message() { 'one' }
            }
            """);
        final Path independent = writeNamedSource("Independent.java", """
            package example;
            public class Independent {
                public String value() { return "independent"; }
            }
            """);
        final Path classPathDirectory = temporaryDirectory.resolve("classes");
        final Path stagingDirectory = temporaryDirectory.resolve("staging");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(
                List.of(greeting, independent), classPathDirectory, getClass().getClassLoader());
            assertTrue(first.success(), () -> String.join(System.lineSeparator(), first.diagnostics()));
            try (java.net.URLClassLoader parent = new java.net.URLClassLoader(
                new java.net.URL[] {classPathDirectory.toUri().toURL()}, getClass().getClassLoader())) {
                parent.loadClass("example.Greeting");
                Files.writeString(greeting, """
                    package example
                    class Greeting extends Independent {
                        String message() { value() }
                    }
                    """, StandardCharsets.UTF_8);

                final CompilationResult second = compiler.compile(
                    List.of(greeting), stagingDirectory, classPathDirectory, parent);

                assertTrue(second.success(), () -> String.join(System.lineSeparator(), second.diagnostics()));
                assertTrue(second.classBytes().containsKey("example.Greeting"));
            }
        }
    }

    @Test
    void recompilesGroovyAgainstUnchangedSiblingUsingTwoArgumentApi() throws Exception {
        final Path sibling = writeNamedSource("Sibling.groovy", """
            package example
            class Sibling {
                String value() { 'sibling' }
            }
            """);
        final Path greeting = writeGroovySource("""
            package example
            class Greeting {
                String message() { 'one' }
            }
            """);
        final Path output = temporaryDirectory.resolve("classes");

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult siblingResult = compiler.compile(List.of(sibling), output);
            final CompilationResult initialGreeting = compiler.compile(List.of(greeting), output);
            assertTrue(siblingResult.success(), () -> siblingResult.diagnostics().toString());
            assertTrue(initialGreeting.success(), () -> initialGreeting.diagnostics().toString());
            assertThrows(ClassNotFoundException.class,
                () -> IncrementalCompiler.class.getClassLoader().loadClass("example.Sibling"));

            Files.writeString(greeting, """
                package example
                class Greeting {
                    String message() { new Sibling().value() }
                }
                """, StandardCharsets.UTF_8);
            final CompilationResult recompiled = compiler.compile(List.of(greeting), output);

            assertTrue(recompiled.success(), () -> String.join(System.lineSeparator(), recompiled.diagnostics()));
            assertTrue(recompiled.classBytes().containsKey("example.Greeting"));
        }
    }

    @Test
    void derivesGroovyBinaryNamesAfterCommentsAndAnnotatedPackagePreambles() throws Exception {
        final Path semicolonSource = writeGroovySource("""
            /*
            a block comment without leading stars
            */

            @Example(
                value = "metadata"
            )
            package a.b.c;
            class Greeting {}
            """);
        final Path noSemicolonSource = writeNamedSource("NoSemicolon.groovy", """
            // A line comment

            @Example
            package a.b.c
            class NoSemicolon {}
            """);

        assertEquals("a.b.c.Greeting", groovyBinaryName(semicolonSource));
        assertEquals("a.b.c.NoSemicolon", groovyBinaryName(noSemicolonSource));
    }

    @Test
    void derivesGroovyBinaryNameWhenAnnotationContainsDivisionExpression() throws Exception {
        final Path source = writeGroovySource("""
            @Example(value = 6 / 2)
            package a.b.c
            class Greeting {}
            """);

        assertEquals("a.b.c.Greeting", groovyBinaryName(source));
    }

    @Test
    void derivesGroovyBinaryNamesFromAnnotationCommentsSlashyStringsAndSupplementaryIdentifiers() throws Exception {
        final Path annotationSource = writeNamedSource("Annotated.groovy", """
            @Example(value = /* a comment with ) */ /a slashy string with )/)
            package a.b.c
            class Annotated {}
            """);
        final String supplementaryIdentifier = "\uD801\uDC00";
        final Path supplementarySource = writeNamedSource(supplementaryIdentifier + ".groovy", """
            package %s.pkg
            class %s {}
            """.formatted(supplementaryIdentifier, supplementaryIdentifier));

        assertEquals("a.b.c.Annotated", groovyBinaryName(annotationSource));
        assertEquals(supplementaryIdentifier + ".pkg." + supplementaryIdentifier,
            groovyBinaryName(supplementarySource));
    }

    @Test
    void derivesGroovyBinaryNameWhenAnnotationContainsDollarSlashyString() throws Exception {
        final Path source = writeNamedSource("DollarSlashy.groovy", """
            @Example(value = $/a dollar slashy with ) and / and $$ inside/$)
            package a.b.c
            class DollarSlashy {}
            """);

        assertEquals("a.b.c.DollarSlashy", groovyBinaryName(source));
    }

    @Test
    void derivesGroovyBinaryNameWhenSlashyStringFollowsAnExpressionKeyword() throws Exception {
        final Path returnSource = writeNamedSource("AfterReturn.groovy", """
            @Example(value = { return /a slashy with ) after return/ })
            package a.b.c
            class AfterReturn {}
            """);
        final Path throwSource = writeNamedSource("AfterThrow.groovy", """
            @Example(value = { throw /a slashy with ) after throw/ })
            package a.b.c
            class AfterThrow {}
            """);

        assertEquals("a.b.c.AfterReturn", groovyBinaryName(returnSource));
        assertEquals("a.b.c.AfterThrow", groovyBinaryName(throwSource));
    }

    @Test
    void derivesGroovyBinaryNameWhenAKeywordNamedPropertyIsDivided() throws Exception {
        final Path dotSource = writeNamedSource("KeywordProperty.groovy", """
            @Example(value = holder.return / 2)
            package a.b.c
            class KeywordProperty {}
            """);
        final Path safeNavigationSource = writeNamedSource("SafeKeywordProperty.groovy", """
            @Example(value = holder?.in / 2)
            package a.b.c
            class SafeKeywordProperty {}
            """);
        final Path fieldAccessSource = writeNamedSource("FieldKeywordProperty.groovy", """
            @Example(value = holder.@case / 2)
            package a.b.c
            class FieldKeywordProperty {}
            """);
        final Path methodReferenceSource = writeNamedSource("MethodReferenceKeyword.groovy", """
            @Example(value = holder::return / 2)
            package a.b.c
            class MethodReferenceKeyword {}
            """);

        assertEquals("a.b.c.KeywordProperty", groovyBinaryName(dotSource));
        assertEquals("a.b.c.SafeKeywordProperty", groovyBinaryName(safeNavigationSource));
        assertEquals("a.b.c.FieldKeywordProperty", groovyBinaryName(fieldAccessSource));
        assertEquals("a.b.c.MethodReferenceKeyword", groovyBinaryName(methodReferenceSource));
    }

    @Test
    void recordsEveryGroovyClassGeneratedByEachAstModuleSource() throws Exception {
        final Path source = writeGroovySource("""
            package example
            class First { static class Nested {} }
            class Second {}
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), temporaryDirectory.resolve("classes"), getClass().getClassLoader());

            assertTrue(result.success(), () -> result.diagnostics().toString());
            assertEquals(
                Set.of("example.First", "example.First$Nested", "example.Second"),
                result.sourceOwnership().get(source.toAbsolutePath().normalize()));
        }
    }

    @Test
    void compilesGroovyAgainstNewJavaTypeInTheSameBatch() throws Exception {
        final Path javaSource = writeNamedSource("JavaMessage.java", """
            package example;
            public class JavaMessage {
                public String value() { return "java"; }
            }
            """);
        final Path groovySource = writeNamedSource("GroovyGreeting.groovy", """
            package example
            class GroovyGreeting {
                String message() { new JavaMessage().value() }
            }
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(groovySource, javaSource), temporaryDirectory.resolve("classes"), getClass().getClassLoader());

            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));
            assertEquals(Set.of("example.JavaMessage", "example.GroovyGreeting"), result.classBytes().keySet());
            assertEquals(Set.of("example.JavaMessage"),
                result.sourceOwnership().get(javaSource.toAbsolutePath().normalize()));
            assertEquals(Set.of("example.GroovyGreeting"),
                result.sourceOwnership().get(groovySource.toAbsolutePath().normalize()));
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void compilesJavaAgainstChangedGroovyTypeInTheSameBatch(
        final boolean newerPublishedClass,
        final boolean separateOutput
    ) throws Exception {
        final Path groovySource = writeNamedSource("GroovyMessage.groovy", """
            package example
            class GroovyMessage {
                String oldValue() { 'old' }
            }
            """);
        final Path output = temporaryDirectory.resolve("classes");

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(
                List.of(groovySource), output, getClass().getClassLoader());
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
            if (newerPublishedClass) {
                // Model output copied from a build with a clock ahead of this reload's stub generation.
                Files.setLastModifiedTime(output.resolve("example/GroovyMessage.class"),
                    java.nio.file.attribute.FileTime.from(java.time.Instant.now().plusSeconds(86_400)));
            }

            Files.writeString(groovySource, """
                package example
                class GroovyMessage {
                    String changedValue() { 'changed' }
                }
                """, StandardCharsets.UTF_8);
            final Path javaSource = writeNamedSource("JavaGreeting.java", """
                package example;
                public class JavaGreeting {
                    public String message() { return new GroovyMessage().changedValue(); }
                }
                """);

            final Path changedOutput = separateOutput ? temporaryDirectory.resolve("staging") : output;
            final CompilationResult result = compiler.compile(
                List.of(javaSource, groovySource), changedOutput, output, getClass().getClassLoader());

            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));
            assertEquals(Set.of("example.JavaGreeting", "example.GroovyMessage"), result.classBytes().keySet());
            assertEquals(Set.of("example.JavaGreeting"),
                result.sourceOwnership().get(javaSource.toAbsolutePath().normalize()));
            assertEquals(Set.of("example.GroovyMessage"),
                result.sourceOwnership().get(groovySource.toAbsolutePath().normalize()));
            try (var loader = new java.net.URLClassLoader(
                new java.net.URL[] {changedOutput.toUri().toURL()}, getClass().getClassLoader())) {
                final Class<?> greeting = loader.loadClass("example.JavaGreeting");
                assertEquals("changed", greeting.getMethod("message").invoke(greeting.getConstructor().newInstance()));
                assertThrows(NoSuchMethodException.class,
                    () -> loader.loadClass("example.GroovyMessage").getMethod("oldValue"));
            }
            if (separateOutput) {
                assertArrayEquals(initial.classBytes().get("example.GroovyMessage"),
                    Files.readAllBytes(output.resolve("example/GroovyMessage.class")));
            }
        }
    }

    @Test
    void reportsGroovyDiagnosticsWithoutClaimingSuccess() throws Exception {
        final Path source = writeGroovySource("""
            package example
            class Greeting {
                String message( { 'broken' }
            }
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), temporaryDirectory.resolve("classes"), getClass().getClassLoader());

            assertFalse(result.success());
            assertFalse(result.diagnostics().isEmpty());
            assertTrue(result.diagnostics().stream().anyMatch(message -> message.contains("Greeting.groovy")),
                () -> result.diagnostics().toString());
        }
    }

    @Test
    void reportsUnavailableGroovyCompilerWithoutClaimingSuccess() throws Exception {
        final Path source = writeGroovySource("package example\nclass Greeting {}\n");
        final ClassLoader withoutGroovy = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("org.codehaus.groovy.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(
                List.of(source), temporaryDirectory.resolve("classes"), withoutGroovy);

            assertFalse(result.success());
            assertTrue(result.diagnostics().stream().anyMatch(message -> message.contains(
                "Groovy incremental compilation is unavailable")), () -> result.diagnostics().toString());
            assertFalse(Files.exists(temporaryDirectory.resolve("classes/example/Greeting.class")));
        }
    }

    @Test
    void recompilesChangedSourceWithoutStaleBytes() throws Exception {
        final Path source = writeSource(greetingSource("one"));
        final Path output = temporaryDirectory.resolve("classes");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(List.of(source), output);
            Files.writeString(source, greetingSource("two"), StandardCharsets.UTF_8);
            final CompilationResult second = compiler.compile(List.of(source), output);
            Files.writeString(source, greetingSource("three"), StandardCharsets.UTF_8);
            final CompilationResult third = compiler.compile(List.of(source), output);

            assertTrue(first.success(), () -> first.diagnostics().toString());
            assertTrue(second.success(), () -> second.diagnostics().toString());
            assertTrue(third.success(), () -> third.diagnostics().toString());
            assertEquals("one", invokeMessage(first.classBytes().get("example.Greeting")));
            assertEquals("two", invokeMessage(second.classBytes().get("example.Greeting")));
            assertEquals("three", invokeMessage(third.classBytes().get("example.Greeting")));
            assertFalse(java.util.Arrays.equals(
                first.classBytes().get("example.Greeting"), second.classBytes().get("example.Greeting")));
            assertFalse(java.util.Arrays.equals(
                second.classBytes().get("example.Greeting"), third.classBytes().get("example.Greeting")));
        }
    }

    @Test
    void serializesConcurrentCompilationUsingTheWarmFileManager() throws Exception {
        final Path source = writeSource(greetingSource("parallel"));
        final Path output = temporaryDirectory.resolve("classes");
        try (IncrementalCompiler compiler = new IncrementalCompiler();
             ExecutorService executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Future<CompilationResult>> results = new ArrayList<>();
            for (int taskIndex = 0; taskIndex < 12; taskIndex++) {
                results.add(executor.submit(() -> compiler.compile(List.of(source), output)));
            }

            for (final Future<CompilationResult> future : results) {
                final CompilationResult result = future.get();
                assertTrue(result.success(), () -> result.diagnostics().toString());
                assertEquals("parallel", invokeMessage(result.classBytes().get("example.Greeting")));
            }
        }
    }

    @Test
    void closesTheWarmFileManagerIdempotently() throws Exception {
        final Path source = writeSource(greetingSource("closed"));
        final IncrementalCompiler compiler = new IncrementalCompiler();

        compiler.close();
        compiler.close();
        final CompilationResult result = compiler.compile(List.of(source), temporaryDirectory.resolve("classes"));

        assertFalse(result.success());
        assertEquals(List.of("The incremental compiler is closed."), result.diagnostics());
    }

    private Path writeSource(final String sourceText) throws Exception {
        final Path source = temporaryDirectory.resolve("src/example/Greeting.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, sourceText, StandardCharsets.UTF_8);
        return source;
    }

    private Path writeGroovySource(final String sourceText) throws Exception {
        final Path source = temporaryDirectory.resolve("src/example/Greeting.groovy");
        Files.createDirectories(source.getParent());
        Files.writeString(source, sourceText, StandardCharsets.UTF_8);
        return source;
    }

    private Path writeNamedSource(final String fileName, final String sourceText) throws Exception {
        final Path source = temporaryDirectory.resolve("src/example").resolve(fileName);
        Files.createDirectories(source.getParent());
        Files.writeString(source, sourceText, StandardCharsets.UTF_8);
        return source;
    }

    private static String greetingSource(final String message) {
        return """
            package example;
            public class Greeting {
                public String message() { return "%s"; }
            }
            """.formatted(message);
    }

    private static String groovyBinaryName(final Path source) throws Exception {
        final Method method = IncrementalCompiler.class.getDeclaredMethod("groovyBinaryName", Path.class);
        method.setAccessible(true);
        return (String) method.invoke(null, source);
    }

    private static String invokeMessage(final byte[] bytes) throws Exception {
        final Class<?> greeting = new ByteArrayClassLoader().defineGreeting(bytes);
        final Object instance = greeting.getConstructor().newInstance();
        final Method message = greeting.getMethod("message");
        return (String) message.invoke(instance);
    }

    private static final class ByteArrayClassLoader extends ClassLoader {
        Class<?> defineGreeting(final byte[] bytes) {
            return defineClass("example.Greeting", bytes, 0, bytes.length);
        }
    }
}
