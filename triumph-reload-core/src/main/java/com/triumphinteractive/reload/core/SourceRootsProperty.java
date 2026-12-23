package com.triumphinteractive.reload.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Passes the watched source roots from the build to the application JVM as one system property.
 *
 * <p>The Gradle plugin writes {@link #ENCODED_NAME}. Its roots are separated by {@code ;}, and inside a
 * root {@code %} is written as {@code %25} and {@code ;} as {@code %3B}. A semicolon is an ordinary
 * character in a POSIX file name, so a plain list can't tell a root that contains one from two roots.</p>
 *
 * <p>{@link #NAME} is the older plain list, without any escaping. It still works for launches that set it
 * by hand, and is read only when {@link #ENCODED_NAME} is absent. Because the two forms have names of
 * their own, a plain root that happens to contain {@code %3B} is never decoded. Blank entries of the
 * plain list are skipped.</p>
 *
 * <p>Neither form ever yields an empty root. {@code Path.of("")} is the working directory, so an empty
 * root would silently watch and compile everything below it.</p>
 */
public final class SourceRootsProperty {
    /** Plain roots separated by {@code ;}. Can't express a root that contains a semicolon. */
    public static final String NAME = "triumph.reload.source-roots";

    /** Escaped roots separated by {@code ;}, as {@link #encode(Collection)} writes them. */
    public static final String ENCODED_NAME = "triumph.reload.source-roots.encoded";

    private static final char SEPARATOR = ';';
    private static final char ESCAPE = '%';

    private SourceRootsProperty() {
    }

    /**
     * Encodes roots for {@link #ENCODED_NAME}.
     *
     * @param roots root paths in the order to watch them
     * @return the property value
     * @throws IllegalArgumentException when there is no root, or one is empty
     */
    public static String encode(final Collection<String> roots) {
        Objects.requireNonNull(roots, "roots");
        if (roots.isEmpty()) {
            throw new IllegalArgumentException("roots must not be empty");
        }
        final StringBuilder encoded = new StringBuilder();
        for (final String root : roots) {
            if (Objects.requireNonNull(root, "roots must not contain null").isEmpty()) {
                throw new IllegalArgumentException("roots must not contain an empty path");
            }
            if (!encoded.isEmpty()) {
                encoded.append(SEPARATOR);
            }
            for (int index = 0; index < root.length(); index++) {
                final char character = root.charAt(index);
                if (character == ESCAPE) {
                    encoded.append("%25");
                } else if (character == SEPARATOR) {
                    encoded.append("%3B");
                } else {
                    encoded.append(character);
                }
            }
        }
        return encoded.toString();
    }

    /**
     * Decodes a value of {@link #ENCODED_NAME}.
     *
     * @param encoded value written by {@link #encode(Collection)}
     * @return the roots, in order
     * @throws IllegalArgumentException when the value is not one that {@link #encode(Collection)} writes.
     *     Guessing at a damaged list could watch the wrong directory, so it is rejected instead.
     */
    public static List<String> decode(final String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        final List<String> roots = new ArrayList<>();
        final StringBuilder root = new StringBuilder();
        for (int index = 0; index < encoded.length(); index++) {
            final char character = encoded.charAt(index);
            if (character == SEPARATOR) {
                roots.add(complete(root, encoded));
            } else if (character == ESCAPE) {
                final String escape = encoded.substring(index, Math.min(encoded.length(), index + 3));
                if (escape.equals("%25")) {
                    root.append(ESCAPE);
                } else if (escape.equalsIgnoreCase("%3B")) {
                    root.append(SEPARATOR);
                } else {
                    throw new IllegalArgumentException(ENCODED_NAME + " has the invalid escape '" + escape
                        + "' at index " + index + ": " + encoded);
                }
                index += 2;
            } else {
                root.append(character);
            }
        }
        roots.add(complete(root, encoded));
        return List.copyOf(roots);
    }

    private static String complete(final StringBuilder root, final String encoded) {
        if (root.isEmpty()) {
            throw new IllegalArgumentException(ENCODED_NAME + " contains an empty source root: " + encoded);
        }
        final String completed = root.toString();
        root.setLength(0);
        return completed;
    }

    /**
     * Reads the roots of this JVM from its system properties.
     *
     * @return the roots, or empty when neither property names a root
     * @throws IllegalArgumentException when {@link #ENCODED_NAME} is damaged
     */
    public static Optional<List<String>> configured() {
        return read(System.getProperty(ENCODED_NAME), System.getProperty(NAME));
    }

    /**
     * Reads the roots that a reload launch must have.
     *
     * @return the roots, of which there is at least one and none is blank
     * @throws IllegalStateException when neither property names a root
     * @throws IllegalArgumentException when {@link #ENCODED_NAME} is damaged
     */
    public static List<String> required() {
        return configured().orElseThrow(() -> new IllegalStateException(
            "Missing required Triumph Reload property: " + ENCODED_NAME + " (or the plain " + NAME + ")"));
    }

    /**
     * Returns whether a property of this JVM names a source root, without reading the roots.
     *
     * <p>It agrees with {@link #configured()}: a value that is blank, or a plain list of only blank
     * entries such as {@code ;;;}, configures nothing. So a caller that asks before it takes over a part
     * of the launch never does so for a JVM without roots. A damaged {@link #ENCODED_NAME} does count,
     * although {@link #configured()} rejects it: the launch then reaches the reader that reports the
     * damage, instead of running on as if no reload had been asked for.</p>
     *
     * @return true when {@link #configured()} returns roots or rejects the encoded value
     */
    public static boolean isSet() {
        return isSet(System.getProperty(ENCODED_NAME), System.getProperty(NAME));
    }

    /**
     * Decides {@link #isSet()} for the two values, by the rules of {@link #read(String, String)}.
     *
     * @param encoded value of {@link #ENCODED_NAME}, or null
     * @param plain value of {@link #NAME}, or null
     * @return true when the values name a root, or the encoded one is not blank
     */
    static boolean isSet(final String encoded, final String plain) {
        if (encoded != null && !encoded.isBlank()) {
            return true;
        }
        return plain != null && !plainRoots(plain).isEmpty();
    }

    /**
     * Selects between the two forms. The encoded one wins, because only it is unambiguous.
     *
     * @param encoded value of {@link #ENCODED_NAME}, or null
     * @param plain value of {@link #NAME}, or null
     * @return the roots, or empty when both values are null or blank, or the plain value names no root.
     *     No returned root is blank
     */
    public static Optional<List<String>> read(final String encoded, final String plain) {
        if (encoded != null && !encoded.isBlank()) {
            return Optional.of(decode(encoded));
        }
        if (plain != null) {
            final List<String> roots = plainRoots(plain);
            if (!roots.isEmpty()) {
                return Optional.of(roots);
            }
        }
        return Optional.empty();
    }

    /**
     * Splits a value of {@link #NAME}. Nothing in it is decoded, so a {@code %} stays as it is.
     *
     * <p>A blank entry, as in {@code /app/src;;/app/resources} or after a trailing separator, is not a
     * root. As a path it would be the working directory, and the whole checkout would be watched and
     * compiled. A value that is written by hand often has such an entry, so it is skipped, not rejected.
     * Every reader of the property gets its roots from here, so they all skip the same entries.</p>
     *
     * @param plain value of {@link #NAME}
     * @return the entries that name a root, unchanged and in order
     */
    static List<String> plainRoots(final String plain) {
        return Arrays.stream(plain.split(String.valueOf(SEPARATOR), -1))
            .filter(root -> !root.isBlank())
            .toList();
    }
}
