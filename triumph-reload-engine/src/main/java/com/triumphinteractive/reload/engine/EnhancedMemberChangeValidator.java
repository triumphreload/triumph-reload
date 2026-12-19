package com.triumphinteractive.reload.engine;

import java.util.ArrayList;
import java.util.List;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;

/** Shared fail-closed validation for enhanced member-only class changes. */
public final class EnhancedMemberChangeValidator {
    private EnhancedMemberChangeValidator() {
    }

    /**
     * Returns whether only fields, methods, or constructors changed and every affected member is
     * free of runtime-visible or runtime-invisible annotations.
     *
     * <p>Member count, direction, descriptors, access flags, and declaration metadata are not
     * restricted. The class files have already been parsed, so their JVM member shapes are valid.
     * Unchanged annotated members are permitted.</p>
     */
    public static boolean allowsArbitraryUnannotatedMembers(
        final ClassShape previous,
        final ClassShape current
    ) {
        if (!sameNonMemberShape(previous, current)) {
            return false;
        }
        final List<MemberShape> affected = new ArrayList<>();
        affected.addAll(difference(previous.fields(), current.fields()));
        affected.addAll(difference(current.fields(), previous.fields()));
        affected.addAll(difference(previous.methods(), current.methods()));
        affected.addAll(difference(current.methods(), previous.methods()));
        return !affected.isEmpty() && affected.stream().allMatch(EnhancedMemberChangeValidator::isUnannotated);
    }

    private static boolean isUnannotated(final MemberShape member) {
        return member.annotations().isEmpty() && member.declarationMetadata().stream()
            .noneMatch(metadata -> metadata.startsWith("parameter-annotation#")
                || metadata.startsWith("type-annotation#"));
    }

    private static boolean sameNonMemberShape(final ClassShape previous, final ClassShape current) {
        return previous.internalName().equals(current.internalName())
            && previous.superName().equals(current.superName())
            && previous.interfaces().equals(current.interfaces())
            && previous.accessFlags() == current.accessFlags()
            && previous.classAnnotations().equals(current.classAnnotations())
            && previous.nestHost().equals(current.nestHost())
            && previous.nestMembers().equals(current.nestMembers())
            && previous.permittedSubclasses().equals(current.permittedSubclasses())
            && previous.recordComponents().equals(current.recordComponents())
            && previous.declarationMetadata().equals(current.declarationMetadata());
    }

    private static List<MemberShape> difference(final List<MemberShape> left, final List<MemberShape> right) {
        final List<MemberShape> result = new ArrayList<>(left);
        result.removeAll(right);
        return result;
    }
}
