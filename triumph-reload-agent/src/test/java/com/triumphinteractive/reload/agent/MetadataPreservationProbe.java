package com.triumphinteractive.reload.agent;

import java.lang.instrument.ClassFileTransformer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

public final class MetadataPreservationProbe {
    private MetadataPreservationProbe() { }

    public static void main(final String[] arguments) throws Exception {
        final Path output = Path.of(arguments[0]);
        final var configuration = new org.codehaus.groovy.control.CompilerConfiguration();
        configuration.setTargetDirectory(output.toFile());
        final var compilation = new org.codehaus.groovy.control.CompilationUnit(configuration);
        compilation.addSource("GroovyMetadata.groovy", """
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            @interface MetadataTag { }
            @MetadataTag
            class GroovyMetadata<T extends Number> {
                static final closure = { -> 'closure' }
                static final ownerOnly = new Runnable() { void run() {} }
                @MetadataTag String value = 'value'
            }
            """);
        compilation.compile();
        for (final String mode : List.of("single", "duplicate", "changed-metadata")) {
            try (var loader = new java.net.URLClassLoader(new java.net.URL[] {output.toUri().toURL(),
                MetadataPreservationProbe.class.getProtectionDomain().getCodeSource().getLocation()},
                MetadataPreservationProbe.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith(Fixtures.class.getName()) || name.startsWith("GroovyMetadata")) {
                        Class<?> loaded = findLoadedClass(name);
                        if (loaded == null) { loaded = findClass(name); }
                        if (resolve) { resolveClass(loaded); }
                        return loaded;
                    }
                    return super.loadClass(name, resolve);
                }
            }) {
                final Class<?> groovy = Class.forName("GroovyMetadata", true, loader);
                final Class<?> fixtures = Class.forName(Fixtures.class.getName(), true, loader);
                final List<Class<?>> javaTypes = new java.util.ArrayList<>();
                javaTypes.add((Class<?>) fixtures.getMethod("anonymous").invoke(null));
                javaTypes.add((Class<?>) fixtures.getMethod("local").invoke(null));
                javaTypes.add((Class<?>) fixtures.getMethod("constructorLocal").invoke(null));
                for (final String name : List.of("Inner", "Data", "PlainData", "Base", "Child", "LambdaHost")) {
                    javaTypes.add(Class.forName(fixtures.getName() + "$" + name, true, loader));
                }
                javaTypes.getLast().getMethod("lambda").invoke(null);
                javaTypes.add(fixtures);
                for (final Class<?> type : javaTypes) {
                    verify(type, bytes(type), mode);
                }
                for (final String name : List.of("GroovyMetadata", "GroovyMetadata$__clinit__closure1", "GroovyMetadata$1")) {
                    final Class<?> type = Class.forName(name, true, loader);
                    verify(type, Files.readAllBytes(output.resolve(name + ".class")), mode);
                }
                require(groovy.getDeclaredAnnotations().length > 0, "Groovy annotation lost");
            }
        }
        System.out.println("METADATA PASS: reflection unchanged; zero retransformation; rejected duplicates preserve base");
    }

    private static void verify(final Class<?> type, final byte[] original, final String mode) throws Exception {
        final Map<String, String> before = reflection(type);
        final Map<Class<?>, byte[]> captured = new LinkedHashMap<>();
        final ClassFileTransformer observer = new ClassFileTransformer() {
            @Override
            public byte[] transform(final ClassLoader loader, final String name, final Class<?> redefined,
                final java.security.ProtectionDomain domain, final byte[] buffer) {
                if (redefined == type) { captured.put(type, buffer.clone()); }
                return null;
            }
        };
        final var service = InstrumentationHolder.get().orElseThrow();
        service.addTransformer(observer, true);
        boolean trusted = false;
        try {
            if (mode.equals("changed-metadata")) {
                final ClassNode changed = node(original);
                changed.visitAnnotation("Lmetadata/Uncommitted;", false).visitEnd();
                final ClassWriter writer = new ClassWriter(0);
                changed.accept(writer);
                ClassBytesCache.agentCache().transformer().transform(type.getClassLoader(), type.getName(), null,
                    type.getProtectionDomain(), writer.toByteArray());
            } else if (mode.equals("duplicate")) {
                ClassBytesCache.agentCache().transformer().transform(type.getClassLoader(), type.getName(), null,
                    type.getProtectionDomain(), original);
            }
            trusted = DefinedClassBytes.get(type).isPresent();
        } finally {
            service.removeTransformer(observer);
        }
        final Map<String, String> after = reflection(type);
        final byte[] raw = captured.get(type);
        System.out.println("EVIDENCE " + type.getName() + " " + mode + " trusted=" + trusted);
        require(raw == null, "Evidence lookup must never retransform a live class");
        require(before.equals(after), type.getName() + " " + mode + " reflection before=" + before + " after=" + after);
        require(trusted, "Rejected duplicate of a loaded class must preserve its base: " + type);
        require(Arrays.equals(original, DefinedClassBytes.get(type).orElseThrow()), "Base changed: " + type);
    }

    private static Map<String, String> reflection(final Class<?> type) {
        final Map<String, String> values = new LinkedHashMap<>();
        values.put("enclosingMethod", read(type::getEnclosingMethod));
        values.put("enclosingConstructor", read(type::getEnclosingConstructor));
        values.put("enclosingClass", read(type::getEnclosingClass));
        values.put("anonymous", read(type::isAnonymousClass));
        values.put("local", read(type::isLocalClass));
        values.put("declaringClass", read(type::getDeclaringClass));
        values.put("signature", Arrays.toString(type.getTypeParameters()) + Arrays.toString(type.getGenericInterfaces())
            + type.getGenericSuperclass());
        values.put("annotations", Arrays.toString(type.getDeclaredAnnotations()));
        values.put("nest", type.getNestHost() + Arrays.toString(type.getNestMembers()));
        values.put("record", Arrays.toString(type.getRecordComponents()));
        values.put("permitted", Arrays.toString(type.getPermittedSubclasses()));
        return values;
    }

    private static String read(final Supplier<?> supplier) {
        try { return String.valueOf(supplier.get()); }
        catch (final LinkageError failure) { return failure.getClass().getName(); }
    }

    private static ClassNode node(final byte[] bytes) {
        final ClassNode result = new ClassNode();
        new ClassReader(bytes).accept(result, 0);
        return result;
    }

    private static byte[] bytes(final Class<?> type) throws Exception {
        try (var input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return java.util.Objects.requireNonNull(input).readAllBytes();
        }
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) { throw new AssertionError(message); }
    }

    @Deprecated
    public static final class Fixtures<T extends Number> {
        public Fixtures() { class ConstructorLocal { } constructorType = ConstructorLocal.class; }
        private static Class<?> constructorType;
        public static Class<?> constructorLocal() { new Fixtures<Integer>(); return constructorType; }
        public static Class<?> anonymous() { return new Runnable() { public void run() { } }.getClass(); }
        public static Class<?> local() { class Local { } return Local.class; }
        public static Runnable lambda() { return () -> { }; }
        public static final class Inner { }
        public record Data(@Deprecated String value) { }
        public record PlainData(String value) { }
        public static final class LambdaHost {
            public static Runnable lambda() { return () -> { }; }
        }
        public sealed interface Base permits Child { }
        public static final class Child implements Base { }
    }
}
