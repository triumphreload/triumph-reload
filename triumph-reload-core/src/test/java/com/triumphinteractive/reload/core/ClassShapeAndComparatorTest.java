package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.TypePath;
import org.objectweb.asm.TypeReference;

class ClassShapeAndComparatorTest {
    @Test
    void preservesIdenticalShapeWhenOnlyMethodBodyChanges() {
        final byte[] previous = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 1, List.of())), List.of(), List.of()
        );
        final byte[] current = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 2, List.of())), List.of(), List.of()
        );

        final ShapeDelta delta = ShapeComparator.compare(ClassShapeReader.read(previous), ClassShapeReader.read(current));

        assertEquals(ShapeDelta.none(), delta);
        assertFalse(delta.structural());
    }

    @Test
    void detectsAddedAndRemovedMethods() {
        final byte[] before = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 1, List.of())), List.of(), List.of()
        );
        final byte[] added = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(
                new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 1, List.of()),
                new MethodSpec("added", "()V", Opcodes.ACC_PUBLIC, 1, List.of())
            ), List.of(), List.of()
        );
        final byte[] removed = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(), List.of(), List.of()
        );

        assertStructural("method added: added ()V", before, added);
        assertStructural("method removed: run ()V", before, removed);
    }

    @Test
    void detectsAddedFieldsAndChangedFieldDescriptors() {
        final byte[] noFields = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(), List.of(), List.of()
        );
        final byte[] integerField = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(new FieldSpec("value", "I", Opcodes.ACC_PRIVATE, List.of())), List.of(), List.of(), List.of()
        );
        final byte[] stringField = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(new FieldSpec("value", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of())), List.of(), List.of(), List.of()
        );

        assertStructural("field added: value I", noFields, integerField);
        assertStructural("field descriptor changed: value I -> Ljava/lang/String;", integerField, stringField);
    }

    @Test
    void detectsHierarchyInterfaceAndAccessChanges() {
        final byte[] baseline = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(), List.of(), List.of()
        );
        final byte[] changedSuper = classBytes(
            "example/Sample", "example/Base", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(), List.of(), List.of()
        );
        final byte[] addedInterface = classBytes(
            "example/Sample", "java/lang/Object", List.of("java/io/Serializable"), Opcodes.ACC_PUBLIC,
            List.of(), List.of(), List.of(), List.of()
        );
        final byte[] changedAccess = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_FINAL,
            List.of(), List.of(), List.of(), List.of()
        );

        assertStructural("superclass changed", baseline, changedSuper);
        assertStructural("interfaces changed", baseline, addedInterface);
        assertStructural("class access flags changed", baseline, changedAccess);
        assertFalse(ShapeComparator.isEnhancedRedefinitionCandidate(
            ClassShapeReader.read(baseline), ClassShapeReader.read(changedSuper)));
        assertFalse(ShapeComparator.isEnhancedRedefinitionCandidate(
            ClassShapeReader.read(baseline), ClassShapeReader.read(addedInterface)));
        assertTrue(ShapeComparator.isEnhancedRedefinitionCandidate(
            ClassShapeReader.read(baseline), ClassShapeReader.read(changedAccess)));
    }

    @Test
    void detectsClassAndMemberAnnotationChanges() {
        final byte[] baseline = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(new FieldSpec("value", "I", Opcodes.ACC_PRIVATE, List.of())),
            List.of(new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 1, List.of())), List.of(), List.of()
        );
        final byte[] classAnnotation = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(new FieldSpec("value", "I", Opcodes.ACC_PRIVATE, List.of())),
            List.of(new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 1, List.of())), List.of("Lexample/Marker;"), List.of()
        );
        final byte[] memberAnnotation = classBytes(
            "example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(new FieldSpec("value", "I", Opcodes.ACC_PRIVATE, List.of("Lexample/Marker;"))),
            List.of(new MethodSpec("run", "()V", Opcodes.ACC_PUBLIC, 1, List.of())), List.of(), List.of()
        );

        assertStructural("class annotations changed", baseline, classAnnotation);
        assertStructural("field annotations changed: value I", baseline, memberAnnotation);
    }

    @Test
    void detectsClassAndMemberAnnotationValueChanges() {
        final byte[] classOld = annotatedClass("old", "same");
        final byte[] classNew = annotatedClass("new", "same");
        final byte[] memberNew = annotatedClass("old", "changed");

        assertStructural("class annotations changed", classOld, classNew);
        assertStructural("field annotations changed: value I", classOld, memberNew);
        assertEquals("Lexample/Service;{element#2:5:value9:str:3:old}",
            ClassShapeReader.read(classOld).classAnnotations().getFirst());
    }

    @Test
    void canonicalizesNestedAnnotationsAndPreservesArrayOrder() {
        final byte[] baseline = nestedArrayAnnotatedClass(List.of("first", "second"), 7);
        final byte[] reordered = nestedArrayAnnotatedClass(List.of("second", "first"), 7);
        final byte[] nestedValueChanged = nestedArrayAnnotatedClass(List.of("first", "second"), 8);

        assertStructural("class annotations changed", baseline, reordered);
        assertStructural("class annotations changed", baseline, nestedValueChanged);
        final String canonical = ClassShapeReader.read(baseline).classAnnotations().getFirst();
        assertTrue(canonical.contains("5:names37:array#2:11:str:5:first12:str:6:second"), canonical);
        assertTrue(canonical.contains("6:nested47:ann:Lexample/Nested;{element#2:6:number5:int:7}"), canonical);
    }

    @Test
    void detectsRecordComponentChanges() {
        final byte[] oneComponent = classBytes(
            "example/RecordSample", "java/lang/Record", List.of(), Opcodes.ACC_PUBLIC | Opcodes.ACC_RECORD,
            List.of(), List.of(), List.of(), List.of(new RecordComponentSpec("name", "Ljava/lang/String;"))
        );
        final byte[] twoComponents = classBytes(
            "example/RecordSample", "java/lang/Record", List.of(), Opcodes.ACC_PUBLIC | Opcodes.ACC_RECORD,
            List.of(), List.of(), List.of(), List.of(
                new RecordComponentSpec("name", "Ljava/lang/String;"), new RecordComponentSpec("age", "I")
            )
        );

        assertStructural("record components changed", oneComponent, twoComponents);
    }

    @Test
    void readsSortedNestAndPermittedClassMetadata() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Host", null, "java/lang/Object", null);
        writer.visitNestHost("example/Host");
        writer.visitNestMember("example/Host$Z");
        writer.visitNestMember("example/Host$A");
        writer.visitPermittedSubclass("example/ChildZ");
        writer.visitPermittedSubclass("example/ChildA");
        writer.visitEnd();

        final ClassShape shape = ClassShapeReader.read(writer.toByteArray());

        assertEquals("example/Host", shape.nestHost());
        assertEquals(List.of("example/Host$A", "example/Host$Z"), shape.nestMembers());
        assertEquals(List.of("example/ChildA", "example/ChildZ"), shape.permittedSubclasses());
        assertThrows(UnsupportedOperationException.class, () -> shape.nestMembers().add("example/Other"));
    }

    @Test
    void ignoresExternalInnerClassReferencesIntroducedByMethodBodies() {
        final ClassWriter baseline = new ClassWriter(0);
        baseline.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Sample", null, "java/lang/Object", null);
        baseline.visitEnd();
        final ClassWriter withExternalReference = new ClassWriter(0);
        withExternalReference.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Sample", null, "java/lang/Object", null);
        withExternalReference.visitInnerClass(
            "java/lang/invoke/MethodHandles$Lookup", "java/lang/invoke/MethodHandles", "Lookup",
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL);
        withExternalReference.visitEnd();

        assertEquals(ShapeDelta.none(), ShapeComparator.compare(
            ClassShapeReader.read(baseline.toByteArray()),
            ClassShapeReader.read(withExternalReference.toByteArray())));
    }

    @Test
    void detectsGenericSignaturesAndCheckedExceptions() {
        assertMetadataStructural("class", metadataClass("<T:Ljava/lang/Object;>Ljava/lang/Object;", null, null, null, null),
            metadataClass("<T:Ljava/lang/Number;>Ljava/lang/Object;", null, null, null, null));
        assertMetadataStructural("field", metadataClass(null, "Ljava/util/List<Ljava/lang/String;>;", null, null, null),
            metadataClass(null, "Ljava/util/List<Ljava/lang/Integer;>;", null, null, null));
        assertMetadataStructural("method", metadataClass(null, null, "()Ljava/util/List<Ljava/lang/String;>;", null, null),
            metadataClass(null, null, "()Ljava/util/List<Ljava/lang/Integer;>;", null, null));
        assertMetadataStructural("method", metadataClass(null, null, null, new String[] {"java/io/IOException"}, null),
            metadataClass(null, null, null, new String[] {"java/sql/SQLException"}, null));
    }

    @Test
    void detectsFieldConstantsAndMethodParameterMetadata() {
        assertMetadataStructural("field", metadataClass(null, null, null, null, "a:1"),
            metadataClass(null, null, null, null, "a:2"));
        assertMetadataStructural("method", parameterMetadataClass("first", Opcodes.ACC_FINAL),
            parameterMetadataClass("second", Opcodes.ACC_FINAL));
        assertMetadataStructural("method", parameterMetadataClass("first", 0),
            parameterMetadataClass("first", Opcodes.ACC_SYNTHETIC));
    }

    @Test
    void detectsAnnotationVisibilityAndParameterAnnotationDetails() {
        assertMetadataStructural("class", visibilityClass(true), visibilityClass(false));
        assertMetadataStructural("field", fieldVisibilityClass(true), fieldVisibilityClass(false));
        assertMetadataStructural("method", methodVisibilityClass(true), methodVisibilityClass(false));
        assertMetadataStructural("method", parameterAnnotationClass(0, true, "old"),
            parameterAnnotationClass(0, true, "new"));
        assertMetadataStructural("method", parameterAnnotationClass(0, true, "same"),
            parameterAnnotationClass(1, true, "same"));
        assertMetadataStructural("method", parameterAnnotationClass(0, true, "same"),
            parameterAnnotationClass(0, false, "same"));
    }

    @Test
    void detectsTypeAnnotationTargetPathAndVisibility() {
        final int fieldType = TypeReference.newTypeReference(TypeReference.FIELD).getValue();
        assertMetadataStructural("class", typeAnnotatedClass(
                TypeReference.newSuperTypeReference(-1).getValue(), null, true),
            typeAnnotatedClass(TypeReference.newTypeParameterReference(TypeReference.CLASS_TYPE_PARAMETER, 0).getValue(),
                null, true));
        assertMetadataStructural("field", typeAnnotatedField(fieldType, null, true),
            typeAnnotatedField(fieldType, TypePath.fromString("["), true));
        assertMetadataStructural("method", typeAnnotatedMethod(
                TypeReference.newTypeReference(TypeReference.METHOD_RETURN).getValue(), null, true),
            typeAnnotatedMethod(TypeReference.newFormalParameterReference(0).getValue(), null, true));
        assertMetadataStructural("method", typeAnnotatedMethod(
                TypeReference.newTypeReference(TypeReference.METHOD_RETURN).getValue(), null, true),
            typeAnnotatedMethod(TypeReference.newTypeReference(TypeReference.METHOD_RETURN).getValue(), null, false));
    }

    @Test
    void detectsAnnotationDefaultChanges() {
        assertMetadataStructural("method", annotationDefaultClass("old"), annotationDefaultClass("new"));
    }

    @Test
    void detectsRecordSignatureAnnotationAndTypeAnnotationChanges() {
        assertMetadataStructural("record components", recordMetadataClass("Ljava/util/List<Ljava/lang/String;>;", "old", true, true),
            recordMetadataClass("Ljava/util/List<Ljava/lang/Integer;>;", "old", true, true));
        assertMetadataStructural("record components", recordMetadataClass(null, "old", true, true),
            recordMetadataClass(null, "new", true, true));
        assertMetadataStructural("record components", recordMetadataClass(null, "same", true, true),
            recordMetadataClass(null, "same", false, true));
        assertMetadataStructural("record components", recordMetadataClass(null, "same", true, true),
            recordMetadataClass(null, "same", true, false));
    }

    @Test
    void legacyConstructorsUseEmptyImmutableDeclarationMetadata() {
        final MemberShape member = new MemberShape("run", "()V", Opcodes.ACC_PUBLIC, List.of());
        final ClassShape shape = new ClassShape("example/Sample", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            List.of(), List.of(member), List.of(), "", List.of(), List.of(), List.of());

        assertEquals(List.of(), member.declarationMetadata());
        assertEquals(List.of(), shape.declarationMetadata());
        assertThrows(UnsupportedOperationException.class, () -> shape.declarationMetadata().add("x"));
    }

    private static void assertMetadataStructural(final String reason, final byte[] previous, final byte[] current) {
        assertStructural(reason, previous, current);
    }

    private static byte[] metadataClass(
        final String classSignature,
        final String fieldSignature,
        final String methodSignature,
        final String[] exceptions,
        final Object constant
    ) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Metadata", classSignature, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | (constant == null ? 0 : Opcodes.ACC_STATIC | Opcodes.ACC_FINAL),
            "value", constant == null ? "Ljava/util/List;" : "Ljava/lang/String;", fieldSignature, constant).visitEnd();
        writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "value", "()Ljava/util/List;",
            methodSignature, exceptions).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] parameterMetadataClass(final String name, final int access) {
        final ClassWriter writer = baseWriter();
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "(I)V", null, null);
        method.visitParameter(name, access);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] visibilityClass(final boolean visible) {
        final ClassWriter writer = baseWriter();
        writer.visitAnnotation("Lexample/Marker;", visible).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] fieldVisibilityClass(final boolean visible) {
        final ClassWriter writer = baseWriter();
        final var field = writer.visitField(Opcodes.ACC_PUBLIC, "value", "I", null, null);
        field.visitAnnotation("Lexample/Marker;", visible).visitEnd();
        field.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] methodVisibilityClass(final boolean visible) {
        final ClassWriter writer = baseWriter();
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "()V", null, null);
        method.visitAnnotation("Lexample/Marker;", visible).visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] annotationDefaultClass(final String value) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_ANNOTATION | Opcodes.ACC_INTERFACE,
            "example/Marker", null, "java/lang/Object", new String[] {"java/lang/annotation/Annotation"});
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
            "value", "()Ljava/lang/String;", null, null);
        final AnnotationVisitor defaultValue = method.visitAnnotationDefault();
        defaultValue.visit(null, value);
        defaultValue.visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] typeAnnotatedClass(final int target, final TypePath path, final boolean visible) {
        final ClassWriter writer = baseWriter();
        writer.visitTypeAnnotation(target, path, "Lexample/TypeMarker;", visible).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] parameterAnnotationClass(final int parameter, final boolean visible, final String value) {
        final ClassWriter writer = baseWriter();
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "(II)V", null, null);
        final AnnotationVisitor annotation = method.visitParameterAnnotation(parameter, "Lexample/Marker;", visible);
        annotation.visit("value", value);
        annotation.visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] typeAnnotatedField(final int target, final TypePath path, final boolean visible) {
        final ClassWriter writer = baseWriter();
        final var field = writer.visitField(Opcodes.ACC_PUBLIC, "value", "[Ljava/lang/String;", null, null);
        field.visitTypeAnnotation(target, path, "Lexample/TypeMarker;", visible).visitEnd();
        field.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] typeAnnotatedMethod(final int target, final TypePath path, final boolean visible) {
        final ClassWriter writer = baseWriter();
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
            "run", "(Ljava/lang/String;)Ljava/lang/String;", null, null);
        method.visitTypeAnnotation(target, path, "Lexample/TypeMarker;", visible).visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] recordMetadataClass(
        final String signature,
        final String value,
        final boolean annotationVisible,
        final boolean typeAnnotationVisible
    ) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_RECORD, "example/MetadataRecord", null,
            "java/lang/Record", null);
        final var component = writer.visitRecordComponent("value", signature == null ? "Ljava/lang/String;" : "Ljava/util/List;", signature);
        final AnnotationVisitor annotation = component.visitAnnotation("Lexample/Marker;", annotationVisible);
        annotation.visit("value", value);
        annotation.visitEnd();
        component.visitTypeAnnotation(TypeReference.newTypeReference(TypeReference.FIELD).getValue(), null,
            "Lexample/TypeMarker;", typeAnnotationVisible).visitEnd();
        component.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static ClassWriter baseWriter() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "example/Metadata", null,
            "java/lang/Object", null);
        return writer;
    }

    private static void assertStructural(final String expectedReason, final byte[] previous, final byte[] current) {
        final ShapeDelta delta = ShapeComparator.compare(ClassShapeReader.read(previous), ClassShapeReader.read(current));
        assertTrue(delta.structural());
        assertTrue(delta.reasons().stream().anyMatch(reason -> reason.startsWith(expectedReason)), delta.reasons().toString());
    }

    private static byte[] annotatedClass(final String classValue, final String fieldValue) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Annotated", null, "java/lang/Object", null);
        final AnnotationVisitor classAnnotation = writer.visitAnnotation("Lexample/Service;", true);
        classAnnotation.visit("value", classValue);
        classAnnotation.visitEnd();
        final var field = writer.visitField(Opcodes.ACC_PRIVATE, "value", "I", null, null);
        final AnnotationVisitor fieldAnnotation = field.visitAnnotation("Lexample/Named;", true);
        fieldAnnotation.visit("value", fieldValue);
        fieldAnnotation.visitEnd();
        field.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] nestedArrayAnnotatedClass(final List<String> names, final int number) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Annotated", null, "java/lang/Object", null);
        final AnnotationVisitor annotation = writer.visitAnnotation("Lexample/Container;", true);
        final AnnotationVisitor array = annotation.visitArray("names");
        names.forEach(name -> array.visit(null, name));
        array.visitEnd();
        final AnnotationVisitor nested = annotation.visitAnnotation("nested", "Lexample/Nested;");
        nested.visit("number", number);
        nested.visitEnd();
        annotation.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] classBytes(
        final String internalName,
        final String superName,
        final List<String> interfaces,
        final int accessFlags,
        final List<FieldSpec> fields,
        final List<MethodSpec> methods,
        final List<String> annotations,
        final List<RecordComponentSpec> recordComponents
    ) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, accessFlags, internalName, null, superName, interfaces.toArray(String[]::new));
        annotations.forEach(descriptor -> writer.visitAnnotation(descriptor, true).visitEnd());
        recordComponents.forEach(component -> writer.visitRecordComponent(component.name(), component.descriptor(), null).visitEnd());
        fields.forEach(field -> {
            final var visitor = writer.visitField(field.accessFlags(), field.name(), field.descriptor(), null, null);
            field.annotations().forEach(descriptor -> visitor.visitAnnotation(descriptor, true).visitEnd());
            visitor.visitEnd();
        });
        methods.forEach(method -> writeMethod(writer, method));
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void writeMethod(final ClassWriter writer, final MethodSpec method) {
        final MethodVisitor visitor = writer.visitMethod(method.accessFlags(), method.name(), method.descriptor(), null, null);
        method.annotations().forEach(descriptor -> visitor.visitAnnotation(descriptor, true).visitEnd());
        visitor.visitCode();
        visitor.visitLdcInsn(method.bodyValue());
        visitor.visitInsn(Opcodes.POP);
        visitor.visitInsn(Opcodes.RETURN);
        visitor.visitMaxs(1, 1);
        visitor.visitEnd();
    }

    private record FieldSpec(String name, String descriptor, int accessFlags, List<String> annotations) {
    }

    private record MethodSpec(String name, String descriptor, int accessFlags, int bodyValue, List<String> annotations) {
    }

    private record RecordComponentSpec(String name, String descriptor) {
    }
}
