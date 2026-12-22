package com.triumphinteractive.reload.engine;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The classes that one deleted source leaves behind.
 *
 * <p>The two parts have different owners. The engine removes the published classes itself, and never removes
 * a class of its own output only because a sibling output holds one of the same name. Sibling classes are in
 * outputs that only Gradle writes, so a class file there may be removed only while it is still the
 * exact file whose owner the engine verified.</p>
 *
 * @param published binary names of the classes in the output that the engine publishes to
 * @param siblings SHA-256 digests of the verified class files in sibling outputs, by binary class name
 */
public record RetiredClasses(Set<String> published, Map<String, Set<String>> siblings) {
    /** Copies both parts. */
    public RetiredClasses {
        published = Set.copyOf(published);
        final Map<String, Set<String>> copied = new LinkedHashMap<>();
        siblings.forEach((name, digests) -> copied.put(name, Set.copyOf(digests)));
        siblings = Map.copyOf(copied);
    }

    /** Returns the binary names of all classes, wherever they are. */
    public Set<String> names() {
        final Set<String> names = new LinkedHashSet<>(published);
        names.addAll(siblings.keySet());
        return names;
    }

    /**
     * Returns whether a class file in a sibling output is one whose owner was verified.
     *
     * @param name binary class name
     * @param classBytes current content of the file
     */
    public boolean verified(final String name, final byte[] classBytes) {
        return siblings.getOrDefault(name, Set.of()).contains(digest(classBytes));
    }

    /** Returns the digest that {@link #siblings} records for this content. */
    public static String digest(final byte[] classBytes) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Objects.requireNonNull(classBytes, "classBytes")));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Every Java platform provides SHA-256", impossible);
        }
    }
}
