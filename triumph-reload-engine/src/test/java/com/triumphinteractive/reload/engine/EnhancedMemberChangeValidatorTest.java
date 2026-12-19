package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.TypeReference;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.MemberShape;

class EnhancedMemberChangeValidatorTest {
    private static final MemberShape ANNOTATED_UNCHANGED = new MemberShape(
        "injected", "()V", Opcodes.ACC_PUBLIC, List.of("Ljakarta/inject/Inject;"));

    @Test
    void allowsMultipleMixedArbitraryMembersIncludingConstructorsStaticStateAndArrays() {
        final ClassShape previous = shape(
            List.of(new MemberShape("old", "I", Opcodes.ACC_PRIVATE, List.of())),
            List.of(new MemberShape("<init>", "()V", Opcodes.ACC_PUBLIC, List.of()), ANNOTATED_UNCHANGED));
        final ClassShape current = shape(
            List.of(
                new MemberShape("names", "[Ljava/lang/String;", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, List.of()),
                new MemberShape("flags", "[Z", Opcodes.ACC_PRIVATE, List.of())),
            List.of(
                new MemberShape("<init>", "(I)V", Opcodes.ACC_PUBLIC, List.of()),
                new MemberShape("convert", "(I[Ljava/lang/Object;)V", Opcodes.ACC_STATIC, List.of()),
                ANNOTATED_UNCHANGED));

        assertTrue(EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(previous, current));
        assertTrue(EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(current, previous));
    }

    @Test
    void rejectsAddedRemovedOrChangedAnnotatedMembers() {
        final MemberShape annotatedField = new MemberShape(
            "dependency", "Ljava/lang/Object;", Opcodes.ACC_PRIVATE, List.of("Ljakarta/inject/Inject;"));
        assertFalse(EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(
            shape(List.of(), List.of(ANNOTATED_UNCHANGED)),
            shape(List.of(annotatedField), List.of(ANNOTATED_UNCHANGED))));
        assertFalse(EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(
            shape(List.of(), List.of(ANNOTATED_UNCHANGED)),
            shape(List.of(), List.of(new MemberShape(
                "injected", "(I)V", Opcodes.ACC_PUBLIC, List.of("Ljakarta/inject/Inject;"))))));
    }

    @Test
    void rejectsConstructorParameterAndTypeUseAnnotationsCapturedAsDeclarationMetadata() {
        final ClassShape plain = constructorShape(false, false);

        assertFalse(EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(
            plain, constructorShape(true, false)));
        assertFalse(EnhancedMemberChangeValidator.allowsArbitraryUnannotatedMembers(
            plain, constructorShape(false, true)));
    }

    private static ClassShape constructorShape(final boolean parameterAnnotation, final boolean typeUseAnnotation) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Service", null, "java/lang/Object", null);
        writer.visitAnnotation("Lorg/springframework/stereotype/Service;", true).visitEnd();
        final MethodVisitor constructor = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null);
        if (parameterAnnotation) {
            constructor.visitParameterAnnotation(0, "Lorg/springframework/beans/factory/annotation/Qualifier;", true)
                .visitEnd();
        }
        if (typeUseAnnotation) {
            constructor.visitTypeAnnotation(TypeReference.newFormalParameterReference(0).getValue(), null,
                "Lexample/TypeQualifier;", true).visitEnd();
        }
        constructor.visitEnd();
        writer.visitEnd();
        return ClassShapeReader.read(writer.toByteArray());
    }

    private static ClassShape shape(final List<MemberShape> fields, final List<MemberShape> methods) {
        return new ClassShape("example/Service", "java/lang/Object", List.of(), Opcodes.ACC_PUBLIC,
            fields, methods, List.of("Lorg/springframework/stereotype/Service;"), "", List.of(), List.of(), List.of());
    }
}
