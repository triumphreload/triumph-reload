package com.triumphinteractive.reload.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Compares class declaration shapes to detect changes unsafe for JVM redefinition.
 *
 * <p>The comparison is deliberately conservative and must fail upward: a detected shape
 * change prevents a potentially stale in-place reload.</p>
 */
public final class ShapeComparator {
    private ShapeComparator() {
    }

    /**
     * Compares two class shapes and reports every structural difference.
     *
     * @param previous the shape before compilation
     * @param current the shape after compilation
     * @return a non-null, immutable structural delta
     */
    public static ShapeDelta compare(final ClassShape previous, final ClassShape current) {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(current, "current");
        final List<String> reasons = new ArrayList<>();
        compareValue("class name", previous.internalName(), current.internalName(), reasons);
        compareValue("superclass", previous.superName(), current.superName(), reasons);
        compareValue("interfaces", previous.interfaces(), current.interfaces(), reasons);
        compareValue("class access flags", previous.accessFlags(), current.accessFlags(), reasons);
        compareValue("class annotations", previous.classAnnotations(), current.classAnnotations(), reasons);
        compareValue("nest host", previous.nestHost(), current.nestHost(), reasons);
        compareValue("nest members", previous.nestMembers(), current.nestMembers(), reasons);
        compareValue("permitted subclasses", previous.permittedSubclasses(), current.permittedSubclasses(), reasons);
        compareValue("record components", previous.recordComponents(), current.recordComponents(), reasons);
        compareValue("class declaration metadata", previous.declarationMetadata(), current.declarationMetadata(), reasons);
        compareMembers("field", previous.fields(), current.fields(), reasons);
        compareMembers("method", previous.methods(), current.methods(), reasons);
        return reasons.isEmpty() ? ShapeDelta.none() : new ShapeDelta(true, reasons);
    }

    /**
     * Returns whether a structural delta is eligible for enhanced redefinition.
     *
     * <p>This decision describes class shape only and does not inspect the running VM. A renamed
     * class or a superclass or interface change cannot redefine the already-loaded class identity,
     * even when enhanced redefinition is available.</p>
     *
     * @param previous the shape before compilation
     * @param current the shape after compilation
     * @return {@code true} for a structural change that preserves class identity and hierarchy
     */
    public static boolean isEnhancedRedefinitionCandidate(
        final ClassShape previous,
        final ClassShape current
    ) {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(current, "current");
        return compare(previous, current).structural()
            && previous.internalName().equals(current.internalName())
            && previous.superName().equals(current.superName())
            && previous.interfaces().equals(current.interfaces());
    }

    private static void compareValue(
        final String label,
        final Object previous,
        final Object current,
        final List<String> reasons
    ) {
        if (!previous.equals(current)) {
            reasons.add(label + " changed: " + previous + " -> " + current);
        }
    }

    private static void compareMembers(
        final String memberType,
        final List<MemberShape> previous,
        final List<MemberShape> current,
        final List<String> reasons
    ) {
        final var previousByName = groupByName(previous);
        final var currentByName = groupByName(current);
        previousByName.keySet().stream().sorted().forEach(name -> {
            final List<MemberShape> oldMembers = previousByName.get(name);
            final List<MemberShape> newMembers = currentByName.get(name);
            if (newMembers == null) {
                oldMembers.forEach(member -> reasons.add(memberType + " removed: " + describe(member)));
            } else {
                compareNamedMembers(memberType, oldMembers, newMembers, reasons);
            }
        });
        currentByName.keySet().stream().filter(name -> !previousByName.containsKey(name)).sorted()
            .forEach(name -> currentByName.get(name)
                .forEach(member -> reasons.add(memberType + " added: " + describe(member))));
    }

    private static java.util.Map<String, List<MemberShape>> groupByName(final List<MemberShape> members) {
        return members.stream().collect(Collectors.groupingBy(MemberShape::name));
    }

    private static void compareNamedMembers(
        final String memberType,
        final List<MemberShape> previous,
        final List<MemberShape> current,
        final List<String> reasons
    ) {
        final var unmatchedCurrent = new ArrayList<>(current);
        for (final MemberShape oldMember : previous) {
            if (!unmatchedCurrent.remove(oldMember)) {
                final MemberShape sameDescriptor = unmatchedCurrent.stream()
                    .filter(member -> member.descriptor().equals(oldMember.descriptor()))
                    .findFirst()
                    .orElse(null);
                if (sameDescriptor != null) {
                    unmatchedCurrent.remove(sameDescriptor);
                    compareMemberDetails(memberType, oldMember, sameDescriptor, reasons);
                } else if (!unmatchedCurrent.isEmpty()) {
                    final MemberShape newMember = unmatchedCurrent.removeFirst();
                    reasons.add(memberType + " descriptor changed: " + oldMember.name() + ' '
                        + oldMember.descriptor() + " -> " + newMember.descriptor());
                } else {
                    reasons.add(memberType + " removed: " + describe(oldMember));
                }
            }
        }
        unmatchedCurrent.forEach(member -> reasons.add(memberType + " added: " + describe(member)));
    }

    private static void compareMemberDetails(
        final String memberType,
        final MemberShape previous,
        final MemberShape current,
        final List<String> reasons
    ) {
        if (previous.accessFlags() != current.accessFlags()) {
            reasons.add(memberType + " access flags changed: " + describe(previous));
        }
        if (!previous.annotations().equals(current.annotations())) {
            reasons.add(memberType + " annotations changed: " + describe(previous));
        }
        if (!previous.declarationMetadata().equals(current.declarationMetadata())) {
            reasons.add(memberType + " declaration metadata changed: " + describe(previous));
        }
    }

    private static String describe(final MemberShape member) {
        return member.name() + ' ' + member.descriptor();
    }
}
