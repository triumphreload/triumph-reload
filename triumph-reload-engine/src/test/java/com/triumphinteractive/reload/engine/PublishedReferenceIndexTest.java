package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

final class PublishedReferenceIndexTest {
    @TempDir Path temporaryDirectory;

    @Test
    void findsMethodBodyOnlyReferencesAndDetectsStaleOutput() throws Exception {
        final Path source = temporaryDirectory.resolve("src");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(source);
        final Path a = source.resolve("A.java");
        final Path b = source.resolve("B.java");
        final Path c = source.resolve("C.java");
        Files.writeString(a, "public class A { public Object call() { return new B(); } }");
        Files.writeString(b, "public class B {}");
        Files.writeString(c, "public class C {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(a, b, c), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
        }
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        assertTrue(index.matches(output));
        assertTrue(index.dependentsOf("B").contains("A"));
        assertFalse(index.dependentsOf("B").contains("C"));
        Files.delete(output.resolve("C.class"));
        assertFalse(index.matches(output));
    }

    @Test
    void gormRebuildDistinguishesJavaRegistryNamesFromClassLinkage() throws Exception {
        final Path output = temporaryDirectory.resolve("classes");
        final Path target = temporaryDirectory.resolve("Target.java");
        final Path registry = temporaryDirectory.resolve("Registry.java");
        final String prefix = "package app; class Registry { String key = \"app.Target\"; ";
        Files.writeString(target, "package app; class Target {}");
        Files.writeString(registry, prefix + "}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, registry), output).success());
            final var index = PublishedReferenceIndex.scan(output);
            final var javaOwner = java.util.Map.of("app.Registry", Set.of(registry));
            assertTrue(index.dependentsOf("app.Target").contains("app.Registry"));
            assertFalse(index.compileDependentsOf("app.Target", javaOwner).contains("app.Registry"));
            assertTrue(index.compileDependentsOf("app.Target", java.util.Map.of()).contains("app.Registry"));
            assertTrue(index.compileDependentsOf("app.Target",
                java.util.Map.of("app.Registry", Set.of(Path.of("Registry.groovy")))).contains("app.Registry"));
            final var committed = java.util.Map.of(registry, Files.readAllBytes(registry));
            assertTrue(ReloadEngine.unchangedJavaRegistry(registry, "app.Target", committed));
            final var before = java.util.Map.of("app.Target", Files.readAllBytes(output.resolve("app/Target.class")));
            final var owners = java.util.Map.of(target, Set.of("app.Target"), registry, Set.of("app.Registry"));
            final var sources = List.of(target, registry);
            assertEquals(List.of(target), ReloadEngine.selectStructuralSources(
                sources, List.of(target), Set.of("app.Target"), before, before, java.util.Map.of(),
                java.util.Map.of(), owners, index, true, committed, ignored -> { }));
            assertEquals(sources, ReloadEngine.selectStructuralSources(
                sources, List.of(target), Set.of("app.Target"), before, before, java.util.Map.of(),
                java.util.Map.of(), owners, index, true, java.util.Map.of(), ignored -> { }));
            assertFalse(ReloadEngine.unchangedJavaRegistry(registry, "app.Target", java.util.Map.of()));
            Files.writeString(registry, prefix + "java.util.List<Target> typed; }");
            assertFalse(ReloadEngine.unchangedJavaRegistry(registry, "app.Target", committed));
            assertFalse(ReloadEngine.unchangedJavaRegistry(registry, "app.Target",
                java.util.Map.of(registry, Files.readAllBytes(registry))));
            assertTrue(compiler.compile(List.of(target, registry), output).success());
            final var replaced = index.replacing(output, Set.of("app.Registry"));
            assertTrue(replaced.compileDependentsOf("app.Target", javaOwner).contains("app.Registry"));
        }
    }

    @Test
    void replacingRereadsOnlyThePublishedClass() throws Exception {
        final Path source = temporaryDirectory.resolve("src");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(source);
        final Path a = source.resolve("A.java");
        final Path b = source.resolve("B.java");
        Files.writeString(a, "public class A { public Object call() { return new B(); } }");
        Files.writeString(b, "public class B {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(a, b), output).success());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
            Files.writeString(a, "public class A { public Object call() { return null; } }");
            assertTrue(compiler.compile(List.of(a), output).success());
            final PublishedReferenceIndex replaced = index.replacing(output, java.util.Set.of("A"));
            assertTrue(replaced.matches(output));
            assertFalse(replaced.dependentsOf("B").contains("A"));
        }
    }

    @Test
    void changedRemovedOrAddedConstantForcesFullCompileButUnchangedDoesNot() throws Exception {
        final Path source = temporaryDirectory.resolve("Constants.java");
        final Path output = temporaryDirectory.resolve("classes");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            Files.writeString(source, "public class Constants { public static final int VALUE = 1; }");
            final byte[] before = compiler.compile(List.of(source), output).classBytes().get("Constants");
            Files.writeString(source, "public class Constants { public static final int VALUE = 2; }");
            final byte[] changed = compiler.compile(List.of(source), output).classBytes().get("Constants");
            Files.writeString(source, "public class Constants { public static final int VALUE = 1; "
                + "public static final String ADDED = \"yes\"; }");
            final byte[] added = compiler.compile(List.of(source), output).classBytes().get("Constants");
            Files.writeString(source, "public class Constants { public static int VALUE = 1; }");
            final byte[] removed = compiler.compile(List.of(source), output).classBytes().get("Constants");
            assertTrue(PublishedReferenceIndex.changedInlinedConstant(before, changed));
            assertTrue(PublishedReferenceIndex.changedInlinedConstant(before, removed));
            assertFalse(PublishedReferenceIndex.changedInlinedConstant(before, before));
            assertTrue(PublishedReferenceIndex.changedInlinedConstant(before, added));
        }
    }

    @Test
    void hierarchyClosureAndInheritedConstantsSurviveIndexReplacement() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("hierarchy"));
        final Path output = temporaryDirectory.resolve("hierarchy-classes");
        final Path parent = Files.writeString(root.resolve("Parent.java"), "public class Parent {}");
        final Path constants = Files.writeString(root.resolve("Constants.java"),
            "public interface Constants { String PATH = \"/old\"; }");
        final Path child = Files.writeString(root.resolve("Child.java"),
            "public class Child extends Parent implements Constants {}");
        final Path grandchild = Files.writeString(root.resolve("Grandchild.java"),
            "public class Grandchild extends Child {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult initial = compiler.compile(List.of(parent, constants, child, grandchild), output);
            assertTrue(initial.success(), () -> initial.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
            assertEquals(Set.of("Child", "Grandchild"), index.subclassesOf("Parent"));
            assertTrue(index.ancestorsOf("Grandchild").containsAll(Set.of("Parent", "Child", "Constants")));
            Files.writeString(parent, "public class Parent { public static String PATH; }");
            final byte[] changed = compiler.compile(List.of(parent), output).classBytes().get("Parent");
            assertTrue(index.mayChangeInheritedConstant(initial.classBytes().get("Parent"), changed));
            Files.writeString(constants, "public interface Constants {}");
            assertTrue(compiler.compile(List.of(constants), output).success());
            final PublishedReferenceIndex replaced = index.replacing(output, Set.of("Constants", "Parent"));
            assertFalse(replaced.mayChangeInheritedConstant(initial.classBytes().get("Parent"), changed));
        }
    }

    @Test
    void instanceFieldClosureRejectsEveryKindOfInheritedName() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("members"));
        final Path output = temporaryDirectory.resolve("member-classes");
        final Path parent = root.resolve("Parent.java");
        final Path changed = Files.writeString(root.resolve("Changed.java"), "public class Changed extends Parent {}");
        final List<String> declarations = List.of(
            "public int value;", "public int getValue() { return 1; }",
            "public boolean isValue() { return true; }", "public void setValue(int value) {}",
            "public void value() {}", "public static class value {}", "public int unrelated;");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            for (final String declaration : declarations) {
                Files.writeString(parent, "public class Parent { " + declaration + " }");
                Files.writeString(changed, "public class Changed extends Parent {}");
                final CompilationResult before = compiler.compile(List.of(parent, changed), output);
                assertTrue(before.success(), () -> before.diagnostics().toString());
                final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
                Files.writeString(changed, "public class Changed extends Parent { public int value; }");
                final CompilationResult after = compiler.compile(List.of(changed), output);
                assertTrue(after.success(), () -> after.diagnostics().toString());
                assertFalse(index.safeInstanceFieldAdditions(
                    before.classBytes().get("Changed"), after.classBytes().get("Changed")), declaration);
            }
        }
    }

    @Test
    void inheritedNameEvidenceIsRefreshedAndUnknownParentsFailClosed() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("replacement-members"));
        final Path output = temporaryDirectory.resolve("replacement-classes");
        final Path parent = Files.writeString(root.resolve("Parent.java"), "public class Parent {}");
        final Path changed = Files.writeString(root.resolve("Changed.java"), "public class Changed extends Parent {}");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult before = compiler.compile(List.of(parent, changed), output);
            assertTrue(before.success());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
            Files.writeString(changed, "public class Changed extends Parent { public int value; }");
            final CompilationResult after = compiler.compile(List.of(changed), output);
            assertTrue(after.success());
            assertFalse(index.safeInstanceFieldAdditions(before.classBytes().get("Changed"), after.classBytes().get("Changed")));
            Files.writeString(parent, "public class Parent { public int getValue() { return 1; } }");
            assertTrue(compiler.compile(List.of(parent), output).success());
            final PublishedReferenceIndex replaced = index.replacing(output, Set.of("Parent"));
            assertFalse(replaced.safeInstanceFieldAdditions(before.classBytes().get("Changed"), after.classBytes().get("Changed")));
            Files.delete(output.resolve("Parent.class"));
            assertFalse(PublishedReferenceIndex.scan(output).safeInstanceFieldAdditions(
                before.classBytes().get("Changed"), after.classBytes().get("Changed")));
        }
    }

    @Test
    void stringClassNameIsAReferenceButALongerNameIsNot() throws Exception {
        final Path output = temporaryDirectory.resolve("string-classes");
        Files.createDirectories(output.resolve("example"));
        Files.write(output.resolve("example/Target.class"), emptyClass("example/Target"));
        Files.write(output.resolve("example/Caller.class"), classReturning("example/Caller", "example.Target"));
        Files.write(output.resolve("example/Mention.class"), classReturning("example/Mention", "use example.Target now"));
        Files.write(output.resolve("example/Other.class"), classReturning("example/Other", "example.TargetExtra"));
        final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
        assertTrue(index.dependentsOf("example.Target").contains("example.Caller"));
        assertTrue(index.dependentsOf("example.Target").contains("example.Mention"));
        assertFalse(index.dependentsOf("example.Target").contains("example.Other"));
    }

    @Test
    void replacementSeesAStringReferenceWhenTheNamedClassIsAdded() throws Exception {
        final Path output = temporaryDirectory.resolve("added-target");
        Files.createDirectories(output.resolve("example"));
        Files.write(output.resolve("example/Caller.class"), classReturning("example/Caller", "example.Target"));
        final PublishedReferenceIndex before = PublishedReferenceIndex.scan(output);
        assertFalse(before.dependentsOf("example.Target").contains("example.Caller"));
        Files.write(output.resolve("example/Target.class"), emptyClass("example/Target"));
        final PublishedReferenceIndex replaced = before.replacing(output, Set.of("example.Target"));
        final PublishedReferenceIndex fresh = PublishedReferenceIndex.scan(output);
        assertTrue(replaced.dependentsOf("example.Target").contains("example.Caller"));
        assertEquals(fresh.dependentsOf("example.Target"), replaced.dependentsOf("example.Target"));
    }

    private static byte[] emptyClass(final String internalName) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] classReturning(final String internalName, final String constant) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        final var method = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "label", "()Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitLdcInsn(constant);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
