package com.triumphinteractive.reload.core;

import java.util.List;
import java.util.Objects;

/**
 * The reload-relevant declaration shape of one JVM class.
 *
 * <p>All collections are immutable and deterministically sorted so shape comparison can
 * safely fail upward rather than make an in-place decision from unstable metadata.</p>
 *
 * @param internalName the JVM internal class name
 * @param superName the JVM internal superclass name, or an empty string for {@code Object}
 * @param interfaces the implemented interface names
 * @param accessFlags the JVM access flags
 * @param fields the declared field shapes
 * @param methods the declared method shapes
 * @param classAnnotations canonical annotations, including descriptors and bytecode-present values
 * @param nestHost the nest host, or an empty string when absent
 * @param nestMembers the nest member names
 * @param permittedSubclasses the permitted subclass names
 * @param recordComponents the record component descriptions
 * @param declarationMetadata canonical declaration metadata not represented by the other components
 */
public record ClassShape(
    String internalName,
    String superName,
    List<String> interfaces,
    int accessFlags,
    List<MemberShape> fields,
    List<MemberShape> methods,
    List<String> classAnnotations,
    String nestHost,
    List<String> nestMembers,
    List<String> permittedSubclasses,
    List<String> recordComponents,
    List<String> declarationMetadata
) {
    /**
     * Source-compatible constructor for callers that do not supply declaration metadata.
     */
    public ClassShape(
        final String internalName,
        final String superName,
        final List<String> interfaces,
        final int accessFlags,
        final List<MemberShape> fields,
        final List<MemberShape> methods,
        final List<String> classAnnotations,
        final String nestHost,
        final List<String> nestMembers,
        final List<String> permittedSubclasses,
        final List<String> recordComponents
    ) {
        this(internalName, superName, interfaces, accessFlags, fields, methods, classAnnotations,
            nestHost, nestMembers, permittedSubclasses, recordComponents, List.of());
    }

    /**
     * Creates a shape with immutable, deterministic collections.
     */
    public ClassShape {
        internalName = Objects.requireNonNull(internalName, "internalName");
        superName = emptyWhenNull(superName);
        interfaces = sortedStrings(interfaces, "interfaces");
        fields = sortedMembers(fields, "fields");
        methods = sortedMembers(methods, "methods");
        classAnnotations = sortedStrings(classAnnotations, "classAnnotations");
        nestHost = emptyWhenNull(nestHost);
        nestMembers = sortedStrings(nestMembers, "nestMembers");
        permittedSubclasses = sortedStrings(permittedSubclasses, "permittedSubclasses");
        recordComponents = sortedStrings(recordComponents, "recordComponents");
        declarationMetadata = sortedStrings(declarationMetadata, "declarationMetadata");
    }

    private static String emptyWhenNull(final String value) {
        return value == null ? "" : value;
    }

    private static List<String> sortedStrings(final List<String> values, final String name) {
        return List.copyOf(Objects.requireNonNull(values, name).stream()
            .map(value -> Objects.requireNonNull(value, name + " element"))
            .sorted()
            .toList());
    }

    private static List<MemberShape> sortedMembers(final List<MemberShape> values, final String name) {
        return List.copyOf(Objects.requireNonNull(values, name).stream()
            .map(value -> Objects.requireNonNull(value, name + " element"))
            .sorted(MemberShape.ORDER)
            .toList());
    }
}
