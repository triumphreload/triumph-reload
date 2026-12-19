package com.triumphinteractive.reload.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;
import org.objectweb.asm.Type;

/**
 * Reads reload-relevant class declarations without visiting method bodies.
 *
 * <p>Callers must fail upward when reading fails, because an incomplete class shape must
 * never authorize in-place redefinition.</p>
 */
public final class ClassShapeReader {
    private ClassShapeReader() {
    }

    /**
     * Reads a deterministic declaration shape from class bytes.
     *
     * @param classBytes a complete JVM class file
     * @return the immutable class shape
     */
    public static ClassShape read(final byte[] classBytes) {
        Objects.requireNonNull(classBytes, "classBytes");
        final ShapeCollectingVisitor visitor = new ShapeCollectingVisitor();
        new ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return visitor.toShape();
    }

    private static final class ShapeCollectingVisitor extends ClassVisitor {
        private String internalName;
        private String superName;
        private int accessFlags;
        private final List<String> interfaces = new ArrayList<>();
        private final List<MemberShape> fields = new ArrayList<>();
        private final List<MemberShape> methods = new ArrayList<>();
        private final List<String> classAnnotations = new ArrayList<>();
        private String nestHost;
        private final List<String> nestMembers = new ArrayList<>();
        private final List<String> permittedSubclasses = new ArrayList<>();
        private final List<String> recordComponents = new ArrayList<>();
        private final List<String> declarationMetadata = new ArrayList<>();

        ShapeCollectingVisitor() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(
            final int version,
            final int access,
            final String name,
            final String signature,
            final String superClassName,
            final String[] implementedInterfaces
        ) {
            internalName = name;
            superName = superClassName;
            accessFlags = access;
            addOptional(declarationMetadata, "signature", signature);
            if (implementedInterfaces != null) {
                interfaces.addAll(List.of(implementedInterfaces));
            }
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
            return collectAnnotation(descriptor, classAnnotations,
                annotation -> declarationMetadata.add(encode("annotation", visibility(visible), annotation)));
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(
            final int typeReference,
            final org.objectweb.asm.TypePath typePath,
            final String descriptor,
            final boolean visible
        ) {
            return collectAnnotation(descriptor, classAnnotations, annotation -> declarationMetadata.add(
                encode("type-annotation", Integer.toUnsignedString(typeReference), path(typePath),
                    visibility(visible), annotation)));
        }

        @Override
        public void visitOuterClass(final String owner, final String name, final String descriptor) {
            declarationMetadata.add(encode("enclosing", owner, nullToEmpty(name), nullToEmpty(descriptor)));
        }

        @Override
        public void visitInnerClass(final String name, final String outerName, final String innerName, final int access) {
            if (name.equals(internalName) || internalName.equals(outerName)) {
                declarationMetadata.add(encode("inner", name, nullToEmpty(outerName), nullToEmpty(innerName),
                    Integer.toUnsignedString(access)));
            }
        }

        @Override
        public void visitNestHost(final String nestHostName) {
            nestHost = nestHostName;
        }

        @Override
        public void visitNestMember(final String nestMember) {
            nestMembers.add(nestMember);
        }

        @Override
        public void visitPermittedSubclass(final String permittedSubclass) {
            permittedSubclasses.add(permittedSubclass);
        }

        @Override
        public RecordComponentVisitor visitRecordComponent(final String name, final String descriptor, final String signature) {
            final List<String> annotations = new ArrayList<>();
            final List<String> metadata = new ArrayList<>();
            addOptional(metadata, "signature", signature);
            return new RecordComponentVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(final String annotationDescriptor, final boolean visible) {
                    return collectAnnotation(annotationDescriptor, annotations,
                        annotation -> metadata.add(encode("annotation", visibility(visible), annotation)));
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(
                    final int typeReference,
                    final org.objectweb.asm.TypePath typePath,
                    final String annotationDescriptor,
                    final boolean visible
                ) {
                    return new CanonicalAnnotationVisitor(annotationDescriptor, annotation -> metadata.add(
                        encode("type-annotation", Integer.toUnsignedString(typeReference), path(typePath),
                            visibility(visible), annotation)));
                }

                @Override
                public void visitEnd() {
                    recordComponents.add(encode("record-component", name, descriptor,
                        nullToEmpty(signature), encodeList(annotations), encodeList(metadata)));
                }
            };
        }

        @Override
        public FieldVisitor visitField(
            final int access,
            final String name,
            final String descriptor,
            final String signature,
            final Object value
        ) {
            return new MemberCollectingFieldVisitor(name, descriptor, access, signature, value, fields);
        }

        @Override
        public MethodVisitor visitMethod(
            final int access,
            final String name,
            final String descriptor,
            final String signature,
            final String[] exceptions
        ) {
            return new MemberCollectingMethodVisitor(name, descriptor, access, signature, exceptions, methods);
        }

        ClassShape toShape() {
            return new ClassShape(
                Objects.requireNonNull(internalName, "class name missing"),
                superName,
                interfaces,
                accessFlags,
                fields,
                methods,
                classAnnotations,
                nestHost,
                nestMembers,
                permittedSubclasses,
                recordComponents,
                declarationMetadata
            );
        }
    }

    private abstract static class MemberCollectingVisitor {
        private final String name;
        private final String descriptor;
        private final int accessFlags;
        private final List<String> annotations = new ArrayList<>();
        private final List<String> declarationMetadata = new ArrayList<>();
        private final List<MemberShape> destination;

        MemberCollectingVisitor(
            final String name,
            final String descriptor,
            final int accessFlags,
            final List<MemberShape> destination
        ) {
            this.name = name;
            this.descriptor = descriptor;
            this.accessFlags = accessFlags;
            this.destination = destination;
        }

        final AnnotationVisitor collectAnnotation(final String annotationDescriptor, final boolean visible) {
            return ClassShapeReader.collectAnnotation(annotationDescriptor, annotations,
                annotation -> declarationMetadata.add(encode("annotation", visibility(visible), annotation)));
        }

        final AnnotationVisitor collectTypeAnnotation(
            final int typeReference,
            final org.objectweb.asm.TypePath typePath,
            final String annotationDescriptor,
            final boolean visible
        ) {
            return new CanonicalAnnotationVisitor(annotationDescriptor, annotation -> declarationMetadata.add(
                encode("type-annotation", Integer.toUnsignedString(typeReference), path(typePath),
                    visibility(visible), annotation)));
        }

        final void addMetadata(final String metadata) {
            declarationMetadata.add(metadata);
        }

        final void finish() {
            destination.add(new MemberShape(name, descriptor, accessFlags, annotations, declarationMetadata));
        }
    }

    private static final class MemberCollectingFieldVisitor extends FieldVisitor {
        private final MemberCollectingVisitor member;

        MemberCollectingFieldVisitor(
            final String name,
            final String descriptor,
            final int accessFlags,
            final String signature,
            final Object value,
            final List<MemberShape> destination
        ) {
            super(Opcodes.ASM9);
            member = new MemberCollectingVisitor(name, descriptor, accessFlags, destination) { };
            addOptional(member.declarationMetadata, "signature", signature);
            if (value != null) {
                member.addMetadata(encode("constant", canonicalValue(value)));
            }
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
            return member.collectAnnotation(descriptor, visible);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(
            final int typeReference,
            final org.objectweb.asm.TypePath typePath,
            final String descriptor,
            final boolean visible
        ) {
            return member.collectTypeAnnotation(typeReference, typePath, descriptor, visible);
        }

        @Override
        public void visitEnd() {
            member.finish();
        }
    }

    private static final class MemberCollectingMethodVisitor extends MethodVisitor {
        private final MemberCollectingVisitor member;
        private int parameterIndex;

        MemberCollectingMethodVisitor(
            final String name,
            final String descriptor,
            final int accessFlags,
            final String signature,
            final String[] exceptions,
            final List<MemberShape> destination
        ) {
            super(Opcodes.ASM9);
            member = new MemberCollectingVisitor(name, descriptor, accessFlags, destination) { };
            addOptional(member.declarationMetadata, "signature", signature);
            if (exceptions != null) {
                java.util.Arrays.stream(exceptions).sorted()
                    .forEach(exception -> member.addMetadata(encode("exception", exception)));
            }
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
            return member.collectAnnotation(descriptor, visible);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(
            final int typeReference,
            final org.objectweb.asm.TypePath typePath,
            final String descriptor,
            final boolean visible
        ) {
            return member.collectTypeAnnotation(typeReference, typePath, descriptor, visible);
        }

        @Override
        public AnnotationVisitor visitParameterAnnotation(
            final int parameter,
            final String descriptor,
            final boolean visible
        ) {
            return new CanonicalAnnotationVisitor(descriptor, annotation -> member.addMetadata(
                encode("parameter-annotation", Integer.toString(parameter), visibility(visible), annotation)));
        }

        @Override
        public void visitParameter(final String name, final int access) {
            member.addMetadata(encode("parameter", Integer.toString(parameterIndex++), nullToEmpty(name),
                Integer.toUnsignedString(access)));
        }

        @Override
        public AnnotationVisitor visitAnnotationDefault() {
            return new CanonicalArrayVisitor(value -> member.addMetadata(encode("annotation-default", value)));
        }

        @Override
        public void visitEnd() {
            member.finish();
        }
    }

    private static AnnotationVisitor collectAnnotation(final String descriptor, final List<String> destination) {
        return new CanonicalAnnotationVisitor(descriptor, destination::add);
    }

    private static AnnotationVisitor collectAnnotation(
        final String descriptor,
        final List<String> destination,
        final Consumer<String> metadata
    ) {
        return new CanonicalAnnotationVisitor(descriptor, annotation -> {
            destination.add(annotation);
            metadata.accept(annotation);
        });
    }

    private static void addOptional(final List<String> destination, final String kind, final String value) {
        if (value != null) {
            destination.add(encode(kind, value));
        }
    }

    private static String visibility(final boolean visible) {
        return visible ? "runtime-visible" : "runtime-invisible";
    }

    private static String path(final org.objectweb.asm.TypePath typePath) {
        return typePath == null ? "" : typePath.toString();
    }

    private static String nullToEmpty(final String value) {
        return value == null ? "" : value;
    }

    private static String encodeList(final List<String> values) {
        return encode("list", values.stream().sorted().toArray(String[]::new));
    }

    private static String encode(final String kind, final String... values) {
        final StringBuilder encoded = new StringBuilder(kind).append('#').append(values.length).append(':');
        for (final String value : values) {
            encoded.append(value.length()).append(':').append(value);
        }
        return encoded.toString();
    }

    private static final class CanonicalAnnotationVisitor extends AnnotationVisitor {
        private final String descriptor;
        private final TreeMap<String, String> values = new TreeMap<>();
        private final Consumer<String> completed;

        CanonicalAnnotationVisitor(final String descriptor, final Consumer<String> completed) {
            super(Opcodes.ASM9);
            this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
            this.completed = Objects.requireNonNull(completed, "completed");
        }

        @Override
        public void visit(final String name, final Object value) {
            values.put(Objects.requireNonNull(name, "annotation element name"), canonicalValue(value));
        }

        @Override
        public void visitEnum(final String name, final String enumDescriptor, final String value) {
            values.put(Objects.requireNonNull(name, "annotation element name"),
                encode("enum", enumDescriptor, value));
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String name, final String annotationDescriptor) {
            return new CanonicalAnnotationVisitor(annotationDescriptor,
                annotation -> values.put(Objects.requireNonNull(name, "annotation element name"), "ann:" + annotation));
        }

        @Override
        public AnnotationVisitor visitArray(final String name) {
            return new CanonicalArrayVisitor(array ->
                values.put(Objects.requireNonNull(name, "annotation element name"), array));
        }

        @Override
        public void visitEnd() {
            final String elements = values.entrySet().stream()
                .map(entry -> encode("element", entry.getKey(), entry.getValue()))
                .collect(java.util.stream.Collectors.joining());
            completed.accept(values.isEmpty() ? descriptor : descriptor + '{' + elements + '}');
        }
    }

    private static final class CanonicalArrayVisitor extends AnnotationVisitor {
        private final List<String> values = new ArrayList<>();
        private final Consumer<String> completed;

        CanonicalArrayVisitor(final Consumer<String> completed) {
            super(Opcodes.ASM9);
            this.completed = completed;
        }

        @Override
        public void visit(final String ignored, final Object value) {
            values.add(canonicalValue(value));
        }

        @Override
        public void visitEnum(final String ignored, final String descriptor, final String value) {
            values.add(encode("enum", descriptor, value));
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String ignored, final String descriptor) {
            return new CanonicalAnnotationVisitor(descriptor, annotation -> values.add("ann:" + annotation));
        }

        @Override
        public AnnotationVisitor visitArray(final String ignored) {
            return new CanonicalArrayVisitor(values::add);
        }

        @Override
        public void visitEnd() {
            completed.accept(encode("array", values.toArray(String[]::new)));
        }
    }

    private static String canonicalValue(final Object value) {
        Objects.requireNonNull(value, "annotation value");
        if (value.getClass().isArray()) {
            final int length = java.lang.reflect.Array.getLength(value);
            final List<String> elements = new ArrayList<>(length);
            for (int index = 0; index < length; index++) {
                elements.add(canonicalValue(java.lang.reflect.Array.get(value, index)));
            }
            return encode("array", elements.toArray(String[]::new));
        }
        if (value instanceof String string) {
            return "str:" + string.length() + ':' + string;
        }
        if (value instanceof Type type) {
            return encode("class", type.getDescriptor());
        }
        if (value instanceof Float number) {
            return "float:" + Integer.toUnsignedString(Float.floatToRawIntBits(number), 16);
        }
        if (value instanceof Double number) {
            return "double:" + Long.toUnsignedString(Double.doubleToRawLongBits(number), 16);
        }
        final String type = switch (value) {
            case Byte ignored -> "byte";
            case Boolean ignored -> "boolean";
            case Character ignored -> "char";
            case Short ignored -> "short";
            case Integer ignored -> "int";
            case Long ignored -> "long";
            default -> throw new IllegalArgumentException("Unsupported annotation value: " + value.getClass().getName());
        };
        return type + ':' + (value instanceof Character character ? (int) character : value);
    }
}
