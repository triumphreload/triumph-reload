package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What a publisher really wrote to, or deleted from, the runtime output for each source.
 *
 * <p>The engine compares sources with this content after a watcher overflow. Only the publisher knows it: a file
 * that is created and deleted again while it is published looks absent both before and after the publication,
 * although the runtime output has it. A source that the publisher does not report counts as changed.</p>
 */
public final class PublishedContent {
    private static final PublishedContent UNKNOWN = new PublishedContent(Map.of());

    /** SHA-256 of the published bytes, or nothing when the runtime file was deleted. */
    private final Map<Path, Optional<String>> digests;

    private PublishedContent(final Map<Path, Optional<String>> digests) {
        this.digests = Map.copyOf(digests);
    }

    /** Returns content that says nothing about any source. */
    public static PublishedContent unknown() {
        return UNKNOWN;
    }

    /** Returns a builder for one publication. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns whether the publisher reported the source. */
    public boolean knows(final Path source) {
        return digests.containsKey(normalized(source));
    }

    /**
     * Returns the SHA-256 of the bytes that were published for a known source.
     *
     * @param source source path that this content {@link #knows(Path)}
     * @return lower-case hexadecimal digest, or empty when the runtime file was deleted
     */
    public Optional<String> sha256(final Path source) {
        final Optional<String> digest = digests.get(normalized(source));
        if (digest == null) {
            throw new IllegalArgumentException("The publisher did not report " + source);
        }
        return digest;
    }

    java.util.Set<Path> sources() {
        return digests.keySet();
    }

    /** Returns this content, updated with a later publication of the same reload. */
    PublishedContent then(final PublishedContent later) {
        final Map<Path, Optional<String>> combined = new LinkedHashMap<>(digests);
        combined.putAll(later.digests);
        return new PublishedContent(combined);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Every Java platform provides SHA-256", impossible);
        }
    }

    private static Path normalized(final Path source) {
        return Objects.requireNonNull(source, "source").toAbsolutePath().normalize();
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof PublishedContent content && digests.equals(content.digests);
    }

    @Override
    public int hashCode() {
        return digests.hashCode();
    }

    @Override
    public String toString() {
        return "PublishedContent" + digests;
    }

    /** Records one publication. The last report for a source wins. */
    public static final class Builder {
        private final Map<Path, Optional<String>> digests = new LinkedHashMap<>();

        private Builder() {
        }

        /** Records the exact bytes that were written for a source. */
        public Builder written(final Path source, final byte[] bytes) {
            digests.put(normalized(source), Optional.of(HexFormat.of().formatHex(sha256().digest(bytes))));
            return this;
        }

        /** Records that the runtime file of a source no longer exists. */
        public Builder deleted(final Path source) {
            digests.put(normalized(source), Optional.empty());
            return this;
        }

        /** Returns the content recorded so far. */
        public PublishedContent build() {
            return new PublishedContent(digests);
        }
    }
}
