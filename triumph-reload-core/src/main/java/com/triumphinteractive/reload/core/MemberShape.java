package com.triumphinteractive.reload.core;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * The reload-relevant declaration shape of a field or method.
 *
 * <p>Classification must fail upward whenever this shape cannot be trusted, preventing a
 * structural change from being treated as a safe in-place redefinition.</p>
 *
 * @param name the JVM member name
 * @param descriptor the JVM descriptor
 * @param accessFlags the JVM access flags
 * @param annotations canonical annotations, including descriptors and bytecode-present values
 * @param declarationMetadata canonical declaration metadata not represented by the other components
 */
public record MemberShape(
    String name,
    String descriptor,
    int accessFlags,
    List<String> annotations,
    List<String> declarationMetadata
) {
    /** A deterministic ordering for member lists. */
    static final Comparator<MemberShape> ORDER = Comparator
        .comparing(MemberShape::name)
        .thenComparing(MemberShape::descriptor)
        .thenComparingInt(MemberShape::accessFlags)
        .thenComparing(member -> member.annotations(), MemberShape::compareLists)
        .thenComparing(member -> member.declarationMetadata(), MemberShape::compareLists);

    /**
     * Source-compatible constructor for callers that do not supply declaration metadata.
     */
    public MemberShape(
        final String name,
        final String descriptor,
        final int accessFlags,
        final List<String> annotations
    ) {
        this(name, descriptor, accessFlags, annotations, List.of());
    }

    /**
     * Creates a member shape with sorted immutable annotations.
     */
    public MemberShape {
        name = Objects.requireNonNull(name, "name");
        descriptor = Objects.requireNonNull(descriptor, "descriptor");
        annotations = sortedCopy(annotations, "annotations");
        declarationMetadata = sortedCopy(declarationMetadata, "declarationMetadata");
    }

    private static int compareLists(final List<String> left, final List<String> right) {
        for (int index = 0; index < Math.min(left.size(), right.size()); index++) {
            final int comparison = left.get(index).compareTo(right.get(index));
            if (comparison != 0) {
                return comparison;
            }
        }
        return Integer.compare(left.size(), right.size());
    }

    private static List<String> sortedCopy(final List<String> values, final String name) {
        return List.copyOf(Objects.requireNonNull(values, name).stream()
            .map(value -> Objects.requireNonNull(value, name + " element"))
            .sorted()
            .toList());
    }
}
