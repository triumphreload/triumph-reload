package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

class ComponentSetHasherTest {
    private static final String SERVICE_DESCRIPTOR = "Lorg/springframework/stereotype/Service;";

    @TempDir
    Path temporaryDirectory;

    @Test
    void methodBodyOnlyEditLeavesDigestUnchanged() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        writeClass(outputDirectory, "example/Component", List.of(SERVICE_DESCRIPTOR), "first", false, false);
        final String before = ComponentSetHasher.hash(List.of(outputDirectory));

        writeClass(outputDirectory, "example/Component", List.of(SERVICE_DESCRIPTOR), "second", false, false);

        assertEquals(before, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void addingServiceAnnotatedClassChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        writeClass(outputDirectory, "example/Existing", List.of(), "first", false, false);
        final String before = ComponentSetHasher.hash(List.of(outputDirectory));

        writeClass(outputDirectory, "example/NewService", List.of(SERVICE_DESCRIPTOR), "first", false, false);

        assertNotEquals(before, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void removingClassChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        final Path classFile = writeClass(outputDirectory, "example/Removed", List.of(SERVICE_DESCRIPTOR), "first", false, false);
        final String before = ComponentSetHasher.hash(List.of(outputDirectory));

        Files.delete(classFile);

        assertNotEquals(before, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void addingOrRemovingTypeLevelAnnotationChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        writeClass(outputDirectory, "example/Component", List.of(), "first", false, false);
        final String withoutAnnotation = ComponentSetHasher.hash(List.of(outputDirectory));

        writeClass(outputDirectory, "example/Component", List.of(SERVICE_DESCRIPTOR), "first", false, false);
        final String withAnnotation = ComponentSetHasher.hash(List.of(outputDirectory));
        writeClass(outputDirectory, "example/Component", List.of(), "first", false, false);

        assertNotEquals(withoutAnnotation, withAnnotation);
        assertEquals(withoutAnnotation, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void fieldChangeAndPrivateMethodAdditionLeaveDigestUnchanged() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        writeClass(outputDirectory, "example/Component", List.of(SERVICE_DESCRIPTOR), "first", false, false);
        final String before = ComponentSetHasher.hash(List.of(outputDirectory));

        writeClass(outputDirectory, "example/Component", List.of(SERVICE_DESCRIPTOR), "first", true, false);
        final String withField = ComponentSetHasher.hash(List.of(outputDirectory));
        writeClass(outputDirectory, "example/Component", List.of(SERVICE_DESCRIPTOR), "first", true, true);

        assertEquals(before, withField);
        assertEquals(before, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void addingABeanMethodToAConfigurationClassChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("configuration"));
        writeConfigurationClass(outputDirectory, false, null, "auditor");
        final String withoutBeanMethod = ComponentSetHasher.hash(List.of(outputDirectory));

        writeConfigurationClass(outputDirectory, true, null, "auditor");

        assertNotEquals(withoutBeanMethod, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void beanMethodBodyOnlyEditLeavesDigestUnchanged() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("bean-body"));
        writeConfigurationClass(outputDirectory, true, null, "first");
        final String before = ComponentSetHasher.hash(List.of(outputDirectory));

        writeConfigurationClass(outputDirectory, true, null, "second");

        assertEquals(before, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void changingABeanNameAttributeChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("bean-name"));
        writeConfigurationClass(outputDirectory, true, "auditor", "auditor");
        final String originalName = ComponentSetHasher.hash(List.of(outputDirectory));

        writeConfigurationClass(outputDirectory, true, "renamed", "auditor");

        assertNotEquals(originalName, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void changingATypeLevelAnnotationAttributeChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("component-name"));
        writeComponentClass(outputDirectory, "original");
        final String originalName = ComponentSetHasher.hash(List.of(outputDirectory));

        writeComponentClass(outputDirectory, "renamed");

        assertNotEquals(originalName, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void changingAnnotatedMethodAccessNameDescriptorOrAnnotationChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("method-shape"));
        writeAnnotatedMethodClass(
                outputDirectory, Opcodes.ACC_PUBLIC, "auditor", "()Ljava/lang/String;",
                "Lorg/springframework/context/annotation/Bean;");
        final String baseline = ComponentSetHasher.hash(List.of(outputDirectory));

        writeAnnotatedMethodClass(
                outputDirectory, Opcodes.ACC_PRIVATE, "auditor", "()Ljava/lang/String;",
                "Lorg/springframework/context/annotation/Bean;");
        final String accessChanged = ComponentSetHasher.hash(List.of(outputDirectory));
        writeAnnotatedMethodClass(
                outputDirectory, Opcodes.ACC_PUBLIC, "renamed", "()Ljava/lang/String;",
                "Lorg/springframework/context/annotation/Bean;");
        final String nameChanged = ComponentSetHasher.hash(List.of(outputDirectory));
        writeAnnotatedMethodClass(
                outputDirectory, Opcodes.ACC_PUBLIC, "auditor", "()Ljava/lang/Object;",
                "Lorg/springframework/context/annotation/Bean;");
        final String descriptorChanged = ComponentSetHasher.hash(List.of(outputDirectory));
        writeAnnotatedMethodClass(
                outputDirectory, Opcodes.ACC_PUBLIC, "auditor", "()Ljava/lang/String;",
                "Lorg/springframework/beans/factory/annotation/Autowired;");
        final String annotationChanged = ComponentSetHasher.hash(List.of(outputDirectory));

        assertNotEquals(baseline, accessChanged);
        assertNotEquals(baseline, nameChanged);
        assertNotEquals(baseline, descriptorChanged);
        assertNotEquals(baseline, annotationChanged);
    }

    @Test
    void stringAttributeValuesThatCollideUnderUtf8StillChangeDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("utf16-units"));
        writeComponentClass(outputDirectory, "?");
        final String questionMark = ComponentSetHasher.hash(List.of(outputDirectory));

        writeComponentClass(outputDirectory, "\uD800");

        assertNotEquals(questionMark, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    /**
     * Every variant writes the SAME element name {@code value}, so only the serialized payload (or
     * the annotation's visibility) differs. The deliberately paired variants - string, enum, class
     * literal, {@code int}, both array orderings, nested annotation, and visibility - collapse if
     * their payload encoding is stubbed to a constant. The {@code byte}, {@code short},
     * {@code int}, and {@code long} variants all carry the value 1, so they collapse if the type
     * tag is dropped. The remaining singletons cover the surviving primitive branches.
     */
    @Test
    void annotationValuePayloadsAndVisibilityAreAllDistinguished() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("value-forms"));
        final List<Consumer<AnnotationVisitor>> payloads = List.of(
                v -> v.visit("value", "base"),
                v -> v.visit("value", "other"),
                v -> v.visitEnum("value", "Lexample/Mode;", "FAST"),
                v -> v.visitEnum("value", "Lexample/Mode;", "SLOW"),
                v -> v.visitEnum("value", "Lexample/Other;", "FAST"),
                v -> v.visit("value", Type.getType("Lexample/Other;")),
                v -> v.visit("value", Type.getType("Lexample/Another;")),
                v -> v.visit("value", 1),
                v -> v.visit("value", 2),
                v -> v.visit("value", 1L),
                v -> v.visit("value", (short) 1),
                v -> v.visit("value", (byte) 1),
                v -> v.visit("value", 'a'),
                v -> v.visit("value", true),
                v -> v.visit("value", 1.0f),
                v -> v.visit("value", 1.0d),
                v -> v.visit("value", new int[] {1, 2}),
                v -> v.visit("value", new int[] {2, 1}),
                v -> arrayOf(v, "first", "second"),
                v -> arrayOf(v, "second", "first"),
                v -> nestedOf(v, "inner"),
                v -> nestedOf(v, "outer"));

        final List<String> digests = new java.util.ArrayList<>();
        for (final Consumer<AnnotationVisitor> payload : payloads) {
            writeAnnotatedClass(outputDirectory, true, payload);
            digests.add(ComponentSetHasher.hash(List.of(outputDirectory)));
        }
        writeAnnotatedClass(outputDirectory, false, v -> v.visit("value", "base"));
        digests.add(ComponentSetHasher.hash(List.of(outputDirectory)));

        assertEquals(
                digests.size(),
                Set.copyOf(digests).size(),
                "each annotation value payload and the visibility flag must change the digest");
    }

    @Test
    void changingOrReorderingDeclaredSupertypesChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("supertypes"));
        writeConfigurationWithSupertypes(outputDirectory, "java/lang/Object");
        final String objectSuper = ComponentSetHasher.hash(List.of(outputDirectory));

        writeConfigurationWithSupertypes(outputDirectory, "example/BaseConfig");
        final String baseConfigSuper = ComponentSetHasher.hash(List.of(outputDirectory));
        writeConfigurationWithSupertypes(outputDirectory, "java/lang/Object", "example/Marker");
        final String oneInterface = ComponentSetHasher.hash(List.of(outputDirectory));
        writeConfigurationWithSupertypes(outputDirectory, "java/lang/Object", "example/Marker", "example/Other");
        final String twoInterfaces = ComponentSetHasher.hash(List.of(outputDirectory));
        writeConfigurationWithSupertypes(outputDirectory, "java/lang/Object", "example/Other", "example/Marker");
        final String reorderedInterfaces = ComponentSetHasher.hash(List.of(outputDirectory));

        assertNotEquals(objectSuper, baseConfigSuper, "a changed superclass must change the digest");
        assertNotEquals(objectSuper, oneInterface, "an added interface must change the digest");
        assertNotEquals(oneInterface, twoInterfaces, "a second interface must change the digest");
        assertNotEquals(
                twoInterfaces,
                reorderedInterfaces,
                "Spring traverses declared interfaces in order, so reordering must change the digest");
    }

    @Test
    void reorderingAnnotatedMethodsOrTypeAnnotationsChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("declaration-order"));
        writeTwoBeanMethods(outputDirectory, "alpha", "beta");
        final String methodOrder = ComponentSetHasher.hash(List.of(outputDirectory));

        writeTwoBeanMethods(outputDirectory, "beta", "alpha");
        final String reorderedMethods = ComponentSetHasher.hash(List.of(outputDirectory));

        writeTwoTypeAnnotations(
                outputDirectory,
                "Lorg/springframework/context/annotation/Configuration;",
                "Lorg/springframework/context/annotation/Import;");
        final String annotationOrder = ComponentSetHasher.hash(List.of(outputDirectory));

        writeTwoTypeAnnotations(
                outputDirectory,
                "Lorg/springframework/context/annotation/Import;",
                "Lorg/springframework/context/annotation/Configuration;");
        final String reorderedAnnotations = ComponentSetHasher.hash(List.of(outputDirectory));

        assertNotEquals(
                methodOrder,
                reorderedMethods,
                "Spring restores @Bean declaration order and registers sequentially, so a method reorder must change the digest");
        assertNotEquals(
                annotationOrder,
                reorderedAnnotations,
                "Spring collects meta-@Import candidates in declared annotation order, so a reorder must change the digest");
    }

    @Test
    void changingClassAccessFlagsChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("access-flags"));
        writeAccessibleComponent(outputDirectory, Opcodes.ACC_PUBLIC);
        final String publicClass = ComponentSetHasher.hash(List.of(outputDirectory));

        writeAccessibleComponent(outputDirectory, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL);

        assertNotEquals(publicClass, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void changingAnnotationDefaultChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("annotation-default"));
        writeAnnotationType(outputDirectory, "first");
        final String original = ComponentSetHasher.hash(List.of(outputDirectory));

        writeAnnotationType(outputDirectory, "second");

        assertNotEquals(original, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void changingSpringDiscoveryResourceChangesDigest() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("spring-factories"));
        writeAccessibleComponent(outputDirectory, Opcodes.ACC_PUBLIC);
        final Path factories = outputDirectory.resolve("META-INF/spring.factories");
        Files.createDirectories(factories.getParent());
        Files.writeString(factories, "org.springframework.context.ApplicationContextInitializer=\n");
        final String original = ComponentSetHasher.hash(List.of(outputDirectory));

        Files.writeString(factories, "org.springframework.context.ApplicationListener=\n");

        assertNotEquals(original, ComponentSetHasher.hash(List.of(outputDirectory)));
    }

    @Test
    void resourceByteFramesPreventCrossEntryCollisions() throws IOException {
        final Path firstRoot = Files.createDirectory(temporaryDirectory.resolve("collision-first"));
        final Path secondRoot = Files.createDirectory(temporaryDirectory.resolve("collision-second"));
        final String relative = "META-INF/spring/example";
        final Path first = firstRoot.resolve(relative);
        final Path second = secondRoot.resolve(relative);
        Files.createDirectories(first.getParent());
        Files.createDirectories(second.getParent());
        final String oldDelimiter = "\nresource#1:" + relative.length() + ':' + relative + "\n";
        Files.writeString(first, "a");
        Files.writeString(second, "x" + oldDelimiter + "d");
        final String firstLayout = ComponentSetHasher.hash(List.of(), List.of(firstRoot, secondRoot), List.of());

        Files.writeString(first, "a" + oldDelimiter + "x");
        Files.writeString(second, "d");

        assertNotEquals(firstLayout, ComponentSetHasher.hash(List.of(), List.of(firstRoot, secondRoot), List.of()));
    }

    @Test
    void resourceRootPrecedenceChangesDigest() throws IOException {
        final Path firstRoot = Files.createDirectory(temporaryDirectory.resolve("precedence-first"));
        final Path secondRoot = Files.createDirectory(temporaryDirectory.resolve("precedence-second"));
        final Path first = firstRoot.resolve("META-INF/spring/example");
        final Path second = secondRoot.resolve("META-INF/spring/example");
        Files.createDirectories(first.getParent());
        Files.createDirectories(second.getParent());
        Files.writeString(first, "first");
        Files.writeString(second, "second");

        final String firstWins = ComponentSetHasher.hash(List.of(), List.of(firstRoot, secondRoot), List.of());
        final String secondWins = ComponentSetHasher.hash(List.of(), List.of(secondRoot, firstRoot), List.of());

        assertNotEquals(firstWins, secondWins);
    }

    @Test
    void classOutputRootPrecedenceChangesDigest() throws IOException {
        final Path firstRoot = Files.createDirectory(temporaryDirectory.resolve("class-precedence-first"));
        final Path secondRoot = Files.createDirectory(temporaryDirectory.resolve("class-precedence-second"));
        writeComponentClass(firstRoot, "first");
        writeComponentClass(secondRoot, "second");

        final String firstWins = ComponentSetHasher.hash(List.of(firstRoot, secondRoot));
        final String secondWins = ComponentSetHasher.hash(List.of(secondRoot, firstRoot));

        assertNotEquals(firstWins, secondWins);
    }

    @Test
    void dependencyBytesAndClasspathOrderChangeDigest() throws IOException {
        final Path first = Files.write(temporaryDirectory.resolve("first.jar"), "first".getBytes(StandardCharsets.UTF_8));
        final Path second = Files.write(temporaryDirectory.resolve("second.jar"), "second".getBytes(StandardCharsets.UTF_8));
        final String initial = ComponentSetHasher.hash(List.of(), List.of(), List.of(first, second));

        final String reordered = ComponentSetHasher.hash(List.of(), List.of(), List.of(second, first));
        Files.writeString(first, "changed");
        final String changed = ComponentSetHasher.hash(List.of(), List.of(), List.of(first, second));

        assertNotEquals(initial, reordered);
        assertNotEquals(initial, changed);
    }

    @Test
    void digestIsDeterministicAndIndependentOfClassFileIterationOrder() throws IOException {
        final Path firstOutputDirectory = Files.createDirectory(temporaryDirectory.resolve("first"));
        writeClass(firstOutputDirectory, "example/Alpha", List.of(), "first", false, false);
        writeClass(firstOutputDirectory, "example/Beta", List.of(SERVICE_DESCRIPTOR), "first", false, false);
        final Path secondOutputDirectory = Files.createDirectory(temporaryDirectory.resolve("second"));
        writeClass(secondOutputDirectory, "example/Beta", List.of(SERVICE_DESCRIPTOR), "first", false, false);
        writeClass(secondOutputDirectory, "example/Alpha", List.of(), "first", false, false);

        final String first = ComponentSetHasher.hash(List.of(firstOutputDirectory));

        assertEquals(first, ComponentSetHasher.hash(List.of(firstOutputDirectory)));
        assertEquals(first, ComponentSetHasher.hash(List.of(secondOutputDirectory)));
    }

    private static Path writeClass(
            final Path outputDirectory,
            final String internalName,
            final List<String> annotationDescriptors,
            final String methodBody,
            final boolean includeField,
            final boolean includePrivateMethod) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        for (final String annotationDescriptor : annotationDescriptors) {
            writer.visitAnnotation(annotationDescriptor, true).visitEnd();
        }
        if (includeField) {
            writer.visitField(Opcodes.ACC_PRIVATE, "value", "I", null, null).visitEnd();
        }
        writeStringMethod(writer, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "message", methodBody);
        if (includePrivateMethod) {
            writeStringMethod(writer, Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "privateMessage", "private");
        }
        writer.visitEnd();
        final Path classFile = outputDirectory.resolve(internalName + ".class");
        Files.createDirectories(classFile.getParent());
        return Files.write(classFile, writer.toByteArray());
    }

    private static void writeStringMethod(
            final ClassWriter writer, final int access, final String name, final String value) {
        final MethodVisitor method = writer.visitMethod(access, name, "()Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
    }

    /**
     * Writes {@code example/Configuration} carrying a type-level {@code @Configuration} descriptor,
     * optionally declaring a method annotated {@code @Bean}, optionally with a {@code name} attribute.
     */
    private static void writeConfigurationClass(
            final Path outputDirectory,
            final boolean declareBeanMethod,
            final String beanName,
            final String methodBody)
            throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Configuration", null, "java/lang/Object", null);
        writer.visitAnnotation("Lorg/springframework/context/annotation/Configuration;", true).visitEnd();
        if (declareBeanMethod) {
            final MethodVisitor beanMethod =
                    writer.visitMethod(Opcodes.ACC_PUBLIC, "auditor", "()Ljava/lang/String;", null, null);
            final AnnotationVisitor bean =
                    beanMethod.visitAnnotation("Lorg/springframework/context/annotation/Bean;", true);
            if (beanName != null) {
                final AnnotationVisitor names = bean.visitArray("name");
                names.visit(null, beanName);
                names.visitEnd();
            }
            bean.visitEnd();
            beanMethod.visitCode();
            beanMethod.visitLdcInsn(methodBody);
            beanMethod.visitInsn(Opcodes.ARETURN);
            beanMethod.visitMaxs(1, 1);
            beanMethod.visitEnd();
        }
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Configuration.class"), writer.toByteArray());
    }

    private static void writeComponentClass(final Path outputDirectory, final String componentName)
            throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/NamedComponent", null, "java/lang/Object", null);
        final AnnotationVisitor component =
                writer.visitAnnotation("Lorg/springframework/stereotype/Component;", true);
        component.visit("value", componentName);
        component.visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("NamedComponent.class"), writer.toByteArray());
    }

    /** Writes {@code example/Configuration} declaring two {@code @Bean} methods in the given order. */
    private static void writeTwoBeanMethods(
            final Path outputDirectory, final String first, final String second) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Configuration", null, "java/lang/Object", null);
        writer.visitAnnotation("Lorg/springframework/context/annotation/Configuration;", true).visitEnd();
        for (final String name : List.of(first, second)) {
            final MethodVisitor method =
                    writer.visitMethod(Opcodes.ACC_PUBLIC, name, "()Ljava/lang/String;", null, null);
            method.visitAnnotation("Lorg/springframework/context/annotation/Bean;", true).visitEnd();
            method.visitCode();
            method.visitLdcInsn(name);
            method.visitInsn(Opcodes.ARETURN);
            method.visitMaxs(1, 1);
            method.visitEnd();
        }
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Configuration.class"), writer.toByteArray());
    }

    /** Writes {@code example/Configuration} declaring two type-level annotations in the given order. */
    private static void writeTwoTypeAnnotations(
            final Path outputDirectory, final String first, final String second) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Configuration", null, "java/lang/Object", null);
        writer.visitAnnotation(first, true).visitEnd();
        writer.visitAnnotation(second, true).visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Configuration.class"), writer.toByteArray());
    }

    /** Writes {@code example/Configuration} with the given supertypes and no members. */
    private static void writeConfigurationWithSupertypes(
            final Path outputDirectory, final String superName, final String... interfaces) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(
                Opcodes.V21,
                Opcodes.ACC_PUBLIC,
                "example/Configuration",
                null,
                superName,
                interfaces.length == 0 ? null : interfaces);
        writer.visitAnnotation("Lorg/springframework/context/annotation/Configuration;", true).visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Configuration.class"), writer.toByteArray());
    }

    private static void writeAccessibleComponent(final Path outputDirectory, final int access) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, access, "example/Component", null, "java/lang/Object", null);
        writer.visitAnnotation("Lorg/springframework/stereotype/Component;", true).visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Component.class"), writer.toByteArray());
    }

    private static void writeAnnotationType(final Path outputDirectory, final String defaultValue) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(
                Opcodes.V21,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ANNOTATION | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                "example/Marker",
                null,
                "java/lang/Object",
                new String[] {"java/lang/annotation/Annotation"});
        final MethodVisitor method = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "value", "()Ljava/lang/String;", null, null);
        final AnnotationVisitor defaults = method.visitAnnotationDefault();
        defaults.visit(null, defaultValue);
        defaults.visitEnd();
        method.visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Marker.class"), writer.toByteArray());
    }

    private static void arrayOf(final AnnotationVisitor visitor, final String first, final String second) {
        final AnnotationVisitor array = visitor.visitArray("value");
        array.visit(null, first);
        array.visit(null, second);
        array.visitEnd();
    }

    private static void nestedOf(final AnnotationVisitor visitor, final String inner) {
        final AnnotationVisitor nested = visitor.visitAnnotation("value", "Lexample/Nested;");
        nested.visit("value", inner);
        nested.visitEnd();
    }

    /** Writes {@code example/Valued} with one type-level annotation populated by {@code values}. */
    private static void writeAnnotatedClass(
            final Path outputDirectory,
            final boolean visible,
            final Consumer<AnnotationVisitor> values) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Valued", null, "java/lang/Object", null);
        final AnnotationVisitor annotation =
                writer.visitAnnotation("Lorg/springframework/stereotype/Component;", visible);
        values.accept(annotation);
        annotation.visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Valued.class"), writer.toByteArray());
    }

    private static void writeAnnotatedMethodClass(
            final Path outputDirectory,
            final int access,
            final String methodName,
            final String methodDescriptor,
            final String annotationDescriptor) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Configuration", null, "java/lang/Object", null);
        writer.visitAnnotation("Lorg/springframework/context/annotation/Configuration;", true).visitEnd();
        final MethodVisitor method = writer.visitMethod(access, methodName, methodDescriptor, null, null);
        method.visitAnnotation(annotationDescriptor, true).visitEnd();
        method.visitCode();
        method.visitLdcInsn("body");
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        writer.visitEnd();
        Files.write(outputDirectory.resolve("Configuration.class"), writer.toByteArray());
    }
}
