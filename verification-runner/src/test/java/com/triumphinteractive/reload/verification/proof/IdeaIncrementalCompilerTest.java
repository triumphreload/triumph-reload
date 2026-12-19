package com.triumphinteractive.reload.verification.proof;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class IdeaIncrementalCompilerTest {
    @TempDir
    Path directory;

    @Test
    void bodyEditsCompileOnlyTheirOwnerAndResourcesCopyOnlyTheirChangedFile() throws Exception {
        final Path base = source("Base.groovy", "class Base { String text() { 'before' } }");
        final Path dependent = source("Dependent.groovy", "class Dependent { Base base }");
        final Path unrelated = source("Unrelated.java", "public class Unrelated { public String value() { return \".$\"; } }");
        final Path resource = source("messages.properties", "hello=before");
        final Path other = source("other.properties", "untouched");
        try (var compiler = compiler(List.of(base, dependent, unrelated))) {
            compiler.publish(List.of(base, dependent, unrelated, resource, other));
            final byte[] original = Files.readAllBytes(output().resolve("example/Dependent.class"));
            final var beforeShape = IdeaIncrementalCompiler.apiShape(Files.readAllBytes(output().resolve("example/Base.class")));
            Files.writeString(base, "package example; class Base { String text() { 'after' } }");
            compiler.publish(List.of(base));
            final var afterShape = IdeaIncrementalCompiler.apiShape(Files.readAllBytes(output().resolve("example/Base.class")));
            assertEquals(beforeShape, afterShape);
            assertEquals(Set.of(base), compiler.compiledSources());
            assertEquals(Set.of("example.Base"), compiler.changedClasses());
            assertArrayEquals(original, Files.readAllBytes(output().resolve("example/Dependent.class")));
            Files.delete(directory.resolve("resources/other.properties"));
            Files.writeString(resource, "hello=after");
            assertEquals("resource-copied", compiler.publish(List.of(resource)));
            assertEquals("hello=after", Files.readString(directory.resolve("resources/messages.properties")));
            assertTrue(Files.notExists(directory.resolve("resources/other.properties")));
        }
    }

    @Test
    void insertedClosureRenumbersSiblingsWithoutRecompilingUnrelatedSources() throws Exception {
        final String original = "class Service { Closure list() { return { -> 'rows' } } }";
        final String edited = original.replace("Closure list()", "Closure find() { return { -> 'one' } }; Closure list()");
        final Path service = source("Service.groovy", original);
        final Path caller = source("Caller.groovy", "class Caller { @Delegate Service service = new Service() }");
        final Path other = source("Other.groovy", "class Other { }");
        final List<Path> sources = List.of(service, caller, other);
        try (var compiler = compiler(sources)) {
            compiler.publish(sources);
            final var before = IdeaIncrementalCompiler.classes(output());
            assertTrue(before.containsKey("example.Service$_list_closure1"));
            Files.writeString(service, "package example; " + edited);
            compiler.publish(List.of(service));
            assertEquals(Set.of(service, caller), compiler.compiledSources());
            assertTrue(compiler.changedClasses().containsAll(Set.of(
                "example.Service$_find_closure1", "example.Service$_list_closure2", "example.Caller")));
            final var after = IdeaIncrementalCompiler.classes(output());
            assertTrue(!after.containsKey("example.Service$_list_closure1"));
            assertArrayEquals(before.get("example.Other"), after.get("example.Other"));
            assertTrue(IdeaIncrementalCompiler.apiShape(after.get("example.Caller")).methods().stream()
                .anyMatch(method -> method.name().equals("find")));

            Files.writeString(service, "package example; " + original);
            compiler.publish(List.of(service));
            assertEquals(Set.of(service, caller), compiler.compiledSources());
            assertEquals(before.keySet(), IdeaIncrementalCompiler.classes(output()).keySet());
        }
    }

    @Test
    void privateUserSerializationConstantStillInvalidatesTheWholeModule() throws Exception {
        final String original = "final class User extends Closure implements org.codehaus.groovy.runtime.GeneratedClosure { "
            + "private static final long serialVersionUID = 1L; User() { super(null, null) } }";
        final Path user = source("User.groovy", original);
        final Path other = source("Other.groovy", "class Other { }");
        final List<Path> sources = List.of(user, other);
        try (var compiler = compiler(sources)) {
            compiler.publish(sources);
            Files.writeString(user, "package example; " + original.replace("1L", "2L"));
            compiler.publish(List.of(user));
            assertEquals(Set.copyOf(sources), compiler.compiledSources());
        }
    }

    @Test
    void apiGrowthExpandsGeneratedDependentsUntilStableWithoutCompilingUnrelatedSources() throws Exception {
        final Path base = source("Base.groovy", "class Base { String text() { 'before' } }");
        final Path middle = source("Middle.groovy", "class Middle { @Delegate Base base = new Base() }");
        final Path leaf = source("Leaf.groovy", "class Leaf { @Delegate Middle middle = new Middle() }");
        final Path unrelated = source("Unrelated.groovy", "class Unrelated { }");
        try (var compiler = compiler(List.of(base, middle, leaf, unrelated))) {
            compiler.publish(List.of(base, middle, leaf, unrelated));
            Files.writeString(base, "package example; class Base { String text() { 'before' }; int added() { 2 } }");
            compiler.publish(List.of(base));
            assertEquals(Set.of(base, middle, leaf), compiler.compiledSources());
            assertTrue(compiler.changedClasses().containsAll(Set.of("example.Base", "example.Middle", "example.Leaf")));
            final var shape = com.triumphinteractive.reload.core.ClassShapeReader.read(
                Files.readAllBytes(output().resolve("example/Leaf.class")));
            assertTrue(shape.methods().stream().anyMatch(method -> method.name().equals("added")));
        }
    }

    @Test
    void classpathRecoversAfterFailedCompileAndRespectsExternalDeletions() throws Exception {
        final Path base = source("A.java", "public class A { public String value() { return \"before\"; } }");
        final Path caller = source("C.java", "public class C { public static String value() { return new A().value(); } }");
        try (var compiler = compiler(List.of(base, caller))) {
            compiler.publish(List.of(base, caller));
            Files.writeString(base, "package example; public class A { public int value() { return 2; } }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            compiler.publish(List.of(caller));
            assertEquals("before", callerValue());
            Files.delete(output().resolve("example/A.class"));
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(caller)));
        }
    }

    @Test
    void everyGroovyBatchResetsBothInjectorCachesEvenAfterFailure() throws Exception {
        final Path operation = directory.resolve("GrailsAwareInjectionOperation.java");
        Files.writeString(operation, """
            package org.grails.compiler.injection;
            public class GrailsAwareInjectionOperation {
                private static final GrailsAwareInjectionOperation local = new GrailsAwareInjectionOperation();
                private static final GrailsAwareInjectionOperation global = new GrailsAwareInjectionOperation();
                private boolean transformed;
                public static Object[] getClassInjectors() { return new Object[]{local}; }
                public static Object[] getGlobalClassInjectors() { return new Object[]{global}; }
                public void clearCachedState() { transformed = false; }
                public static void transform() {
                    if (local.transformed || global.transformed) throw new IllegalStateException("stale injector");
                    local.transformed = global.transformed = true;
                }
            }
            """);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", directory.toString(), operation.toString()));
        final Path jar = directory.resolve("injectors.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            final String entry = "org/grails/compiler/injection/GrailsAwareInjectionOperation.class";
            out.putNextEntry(new JarEntry(entry));
            Files.copy(directory.resolve(entry), out);
        }
        final Path config = directory.resolve("config.groovy");
        Files.writeString(config, "org.grails.compiler.injection.GrailsAwareInjectionOperation.transform()");
        final Path base = source("A.groovy", "class A {}");
        final Properties settings = settings(List.of(base));
        settings.setProperty("compilerClasspath", jar + java.io.File.pathSeparator + settings.getProperty("compilerClasspath"));
        settings.setProperty("configurationScript", config.toString());
        try (var compiler = new IdeaIncrementalCompiler(settings, output(), directory.resolve("resources"))) {
            compiler.publish(List.of(base));
            compiler.publish(List.of(base));
            Files.writeString(base, "package example; class A {");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            Files.writeString(base, "package example; class A {}");
            compiler.publish(List.of(base));
        }
    }

    @Test
    void failedDependentCompilationDoesNotPublishAndJavaSourcesUseJavac() throws Exception {
        final Path base = source("Base.java", "public class Base { public String value() { return \"before\"; } }");
        final Path dependent = source("Dependent.java", "public class Dependent { String value = new Base().value(); }");
        try (var compiler = compiler(List.of(base, dependent))) {
            compiler.publish(List.of(base, dependent));
            final byte[] original = Files.readAllBytes(output().resolve("example/Base.class"));
            Files.writeString(base, "package example; public class Base { public int value() { return 2; } }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            assertArrayEquals(original, Files.readAllBytes(output().resolve("example/Base.class")));
        }
    }

    private Path source(final String name, final String content) throws Exception {
        final Path file = directory.resolve("src/example/" + name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, name.endsWith(".groovy") || name.endsWith(".java") ? "package example; " + content : content);
        return file;
    }

    @Test
    void missingJavaSourceMetadataStillRejectsIncompatibleCallersWithoutPublishing() throws Exception {
        final Path base = source("A.java", "public class A { public String value() { return \"before\"; } }");
        final Path caller = source("B.java", "public class B { String value = new A().value(); }");
        final Properties settings = settings(List.of(base, caller));
        settings.setProperty("javaDebug", "false");
        try (var compiler = new IdeaIncrementalCompiler(settings, output(), directory.resolve("resources"))) {
            compiler.publish(List.of(base, caller));
            final var original = IdeaIncrementalCompiler.classes(output());
            assertTrue(metadata(original.get("example.B")).stream().noneMatch(value -> value.startsWith("source:")));
            Files.writeString(base, "package example; public class A { public int value() { return 2; } }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            final var after = IdeaIncrementalCompiler.classes(output());
            assertEquals(original.keySet(), after.keySet());
            original.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name)));
        }
    }

    @Test
    void missingOwnershipForSecondaryJavaClassFallsBackToAllSources() throws Exception {
        final Path base = source("A.java", "public class A { } class Secondary { static String value() { return \"before\"; } }");
        final Path caller = source("C.java", "public class C { public static String value() { return Secondary.value(); } }");
        final Path unrelated = source("Other.java", "public class Other { }");
        final Properties settings = settings(List.of(base, caller, unrelated));
        settings.setProperty("javaDebug", "false");
        try (var compiler = new IdeaIncrementalCompiler(settings, output(), directory.resolve("resources"))) {
            compiler.publish(List.of(base, caller, unrelated));
            Files.writeString(base, "package example; public class A { } class Secondary { static String value() { return \"after\"; } }");
            compiler.publish(List.of(base));
            assertEquals(Set.of(base, caller, unrelated), compiler.compiledSources());
            assertEquals("after", callerValue());
            final var original = IdeaIncrementalCompiler.classes(output());
            Files.writeString(base, "package example; public class A { } class Secondary { static int value() { return 2; } }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            final var after = IdeaIncrementalCompiler.classes(output());
            assertEquals(original.keySet(), after.keySet());
            original.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name)));
        }
    }

    @Test
    void ambiguousDollarClassOwnershipWithoutMetadataFallsBackToAllSources() throws Exception {
        final Path base = source("A.java", "public class A { String value = new A$Other().value(); }");
        final Path dollar = source("A$Other.java", "public class A$Other { public String value() { return \"before\"; } }");
        final Properties settings = settings(List.of(base, dollar));
        settings.setProperty("javaDebug", "false");
        try (var compiler = new IdeaIncrementalCompiler(settings, output(), directory.resolve("resources"))) {
            compiler.publish(List.of(base, dollar));
            final var original = IdeaIncrementalCompiler.classes(output());
            Files.writeString(dollar, "package example; public class A$Other { public int value() { return 2; } }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(dollar)));
            final var after = IdeaIncrementalCompiler.classes(output());
            assertEquals(original.keySet(), after.keySet());
            original.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name)));
        }
    }

    @Test
    void missingSourceMetadataRetainsIncrementalOwnershipOfNestedClasses() throws Exception {
        final Path base = source("A.java", "public class A { static class Nested { static String value() { return \"before\"; } } }");
        final Path caller = source("C.java", "public class C { public static String value() { return A.Nested.value(); } }");
        final Path unrelated = source("Other.java", "public class Other { }");
        final Properties settings = settings(List.of(base, caller, unrelated));
        settings.setProperty("javaDebug", "false");
        try (var compiler = new IdeaIncrementalCompiler(settings, output(), directory.resolve("resources"))) {
            compiler.publish(List.of(base, caller, unrelated));
            Files.writeString(base, "package example; public class A { static class Nested { static String value() { return \"after\"; } } }");
            compiler.publish(List.of(base));
            assertEquals(Set.of(base), compiler.compiledSources());
            assertEquals(Set.of("example.A$Nested"), compiler.changedClasses());
            assertEquals("after", callerValue());
        }
    }

    @Test
    void annotationConstantChangesRecompileAllSourcesAndRefreshRuntimeAnnotation() throws Exception {
        final Path base = source("A.java", "public class A { public static final String VALUE = \"one\"; }");
        final Path tag = source("Tag.java", "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
            + "public @interface Tag { String value(); }");
        final Path caller = source("C.java", "@Tag(A.VALUE) public class C { public static String value() { "
            + "return C.class.getAnnotation(Tag.class).value(); } }");
        final Path unrelated = source("Other.java", "public class Other { }");
        final List<Path> sources = List.of(base, tag, caller, unrelated);
        try (var compiler = compiler(sources)) {
            compiler.publish(sources);
            assertEquals("one", callerValue());
            Files.writeString(base, "package example; public class A { public static final String VALUE = \"two\"; }");
            compiler.publish(List.of(base));
            assertEquals("two", callerValue());
            assertEquals(Set.copyOf(sources), compiler.compiledSources());
        }
    }

    @Test
    void constantAdditionAndRemovalCompileAllSourcesWithoutPublishingInvalidAnnotations() throws Exception {
        final Path base = source("A.java", "public class A { }");
        final Path tag = source("Tag.java", "public @interface Tag { String value(); }");
        final Path caller = source("C.java", "@Tag(\"one\") public class C { }");
        final Path unrelated = source("Other.java", "public class Other { }");
        final List<Path> sources = List.of(base, tag, caller, unrelated);
        try (var compiler = compiler(sources)) {
            compiler.publish(sources);
            Files.writeString(base, "package example; public class A { public static final String VALUE = \"one\"; }");
            compiler.publish(List.of(base));
            assertEquals(Set.copyOf(sources), compiler.compiledSources());
            Files.writeString(caller, "package example; @Tag(A.VALUE) public class C { }");
            compiler.publish(List.of(caller));
            final var original = IdeaIncrementalCompiler.classes(output());
            Files.writeString(base, "package example; public class A { }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            final var after = IdeaIncrementalCompiler.classes(output());
            assertEquals(original.keySet(), after.keySet());
            original.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name)));
        }
    }

    @Test
    void inheritedOverloadAdditionRecompilesCallersThroughTransitiveSubtypes() throws Exception {
        final Path base = source("A.java", "public class A { public String foo(Object value) { return \"object\"; } }");
        final Path middle = source("B.java", "public class B extends A { }");
        final Path subtype = source("D.java", "public class D extends B { }");
        final Path caller = source("C.java", "public class C { public static String value() { return new D().foo(\"text\"); } }");
        final Path unrelated = source("Other.java", "public class Other { }");
        try (var compiler = compiler(List.of(base, middle, subtype, caller, unrelated))) {
            compiler.publish(List.of(base, middle, subtype, caller, unrelated));
            assertEquals("object", callerValue());
            Files.writeString(base, "package example; public class A { public String foo(Object value) { return \"object\"; } "
                + "public String foo(String value) { return \"string\"; } }");
            compiler.publish(List.of(base));
            assertEquals("string", callerValue());
            assertEquals(Set.of(base, middle, subtype, caller), compiler.compiledSources());
        }
    }

    @Test
    void inheritedMethodRemovalRejectsInvalidCallerWithoutPublishing() throws Exception {
        final Path base = source("A.java", "public class A { public String foo(String value) { return value; } }");
        final Path middle = source("B.java", "public class B extends A { }");
        final Path caller = source("C.java", "public class C { public static String value() { return new B().foo(\"text\"); } }");
        try (var compiler = compiler(List.of(base, middle, caller))) {
            compiler.publish(List.of(base, middle, caller));
            final var original = IdeaIncrementalCompiler.classes(output());
            Files.writeString(base, "package example; public class A { }");
            assertThrows(java.io.IOException.class, () -> compiler.publish(List.of(base)));
            final var after = IdeaIncrementalCompiler.classes(output());
            assertEquals(original.keySet(), after.keySet());
            original.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name)));
            assertEquals("text", callerValue());
        }
    }

    @Test
    void javaMetadataMatchesGradleDebugParametersEncodingAndRelease() throws Exception {
        final Path fixture = Path.of(System.getProperty("triumph.javaMetadataFixture"));
        for (final String variant : List.of("full", "partial", "none")) {
            final Properties settings = settings(List.of(fixture.resolve("src/example/Metadata.java")));
            try (var stream = Files.newInputStream(fixture.resolve(variant + ".properties"))) {
                settings.load(stream);
            }
            final Path incrementalOutput = directory.resolve(variant);
            try (var compiler = new IdeaIncrementalCompiler(settings, incrementalOutput, directory.resolve("resources"))) {
                compiler.publish(List.of(fixture.resolve("src/example/Metadata.java")));
            }
            final byte[] gradle = Files.readAllBytes(fixture.resolve(variant + "/example/Metadata.class"));
            final byte[] incremental = Files.readAllBytes(incrementalOutput.resolve("example/Metadata.class"));
            assertEquals(metadata(gradle), metadata(incremental), variant);
            if (variant.equals("full")) {
                assertTrue(metadata(gradle).stream().anyMatch(value -> value.startsWith("local:")));
                assertTrue(metadata(gradle).contains("source:Metadata.java"));
                assertTrue(metadata(gradle).contains("parameter:input"));
            }
        }
    }

    @Test
    void javaDefaultDebugMatchesGradleLocalVariableTable() throws Exception {
        final Path fixture = Path.of(System.getProperty("triumph.javaMetadataFixture"));
        final Path source = source("Metadata.java", Files.readString(fixture.resolve("src/example/Metadata.java"),
            java.nio.charset.StandardCharsets.UTF_16).replace("package example;", ""));
        final Properties settings = settings(List.of(source));
        settings.setProperty("javaTarget", "17");
        settings.setProperty("javaArgs", "-parameters");
        settings.setProperty("javaDebug", "true");
        try (var compiler = new IdeaIncrementalCompiler(settings, output(), directory.resolve("resources"))) {
            compiler.publish(List.of(source));
        }
        final List<String> expected = metadata(Files.readAllBytes(fixture.resolve("full/example/Metadata.class")))
            .stream().filter(value -> value.startsWith("local:")).toList();
        assertTrue(!expected.isEmpty());
        assertEquals(expected, metadata(Files.readAllBytes(output().resolve("example/Metadata.class")))
            .stream().filter(value -> value.startsWith("local:")).toList());
    }

    private static List<String> metadata(final byte[] bytes) {
        final List<String> result = new ArrayList<>();
        new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public void visit(final int version, final int access, final String name, final String signature,
                              final String superName, final String[] interfaces) {
                result.add("version:" + version);
            }

            @Override
            public void visitSource(final String source, final String debug) {
                result.add("source:" + source);
            }

            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(final int access, final String name,
                final String descriptor, final String signature, final String[] exceptions) {
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public void visitParameter(final String parameter, final int flags) {
                        result.add("parameter:" + parameter);
                    }

                    @Override
                    public void visitLocalVariable(final String local, final String type, final String generic,
                        final org.objectweb.asm.Label start, final org.objectweb.asm.Label end, final int index) {
                        result.add("local:" + name + ":" + local + ":" + type + ":" + index);
                    }

                    @Override
                    public void visitLineNumber(final int line, final org.objectweb.asm.Label start) {
                        result.add("line:" + name + ":" + line);
                    }

                    @Override
                    public void visitLdcInsn(final Object value) {
                        result.add("constant:" + value);
                    }
                };
            }
        }, 0);
        return result;
    }

    private String callerValue() throws Exception {
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] {output().toUri().toURL()},
            ClassLoader.getPlatformClassLoader())) {
            return (String) loader.loadClass("example.C").getMethod("value").invoke(null);
        }
    }

    private Path output() {
        return directory.resolve("classes");
    }

    private IdeaIncrementalCompiler compiler(final List<Path> sources) throws Exception {
        return new IdeaIncrementalCompiler(settings(sources), output(), directory.resolve("resources"));
    }

    private Properties settings(final List<Path> sources) {
        final Properties settings = new Properties();
        final String classpath = System.getProperty("triumph.proof.test-classpath");
        settings.setProperty("compilerClasspath", classpath);
        settings.setProperty("classpath", classpath);
        settings.setProperty("sources", String.join("\n", sources.stream().map(Path::toString).toList()));
        settings.setProperty("resourceRoots", directory.resolve("src/example").toString());
        settings.setProperty("views", directory.resolve("views").toString());
        settings.setProperty("target", "21");
        settings.setProperty("javaTarget", "21");
        settings.setProperty("parameters", "true");
        settings.setProperty("debug", "true");
        settings.setProperty("encoding", "UTF-8");
        settings.setProperty("configurationScript", "");
        return settings;
    }
}
