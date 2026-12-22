package com.triumphinteractive.reload.grails;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Tells whether a class path location belongs to the application that is reloaded.
 *
 * <p>A dependency can share the package of the application, for example {@code com.acme.lib} in a jar next to
 * {@code com.acme.Application}. Its classes must stay available after a rebuild. A class that comes from an
 * output directory of the application must not, because the parent loader would return the old version.</p>
 */
final class ApplicationOutputs {
    private final List<Path> directories;

    ApplicationOutputs(final Collection<Path> directories) {
        this.directories = Objects.requireNonNull(directories, "directories").stream()
            .map(directory -> directory.toAbsolutePath().normalize())
            .distinct()
            .toList();
    }

    /** Returns the outputs named by the URLs of a class loader. A URL that is not a file names no output. */
    static ApplicationOutputs of(final Collection<URL> urls) {
        final List<Path> directories = new ArrayList<>();
        for (final URL url : urls) {
            final Path path = "file".equalsIgnoreCase(url.getProtocol()) ? path(url.toExternalForm()) : null;
            if (path != null) {
                directories.add(path);
            }
        }
        return new ApplicationOutputs(directories);
    }

    /**
     * Returns whether a location is outside every application output directory.
     *
     * <p>The location is compared as written and with its links and junctions resolved. A file location that
     * cannot be read counts as application output, so an unclear case never brings an old class back.</p>
     *
     * @param location class resource or code source, may be null
     */
    boolean isExternal(final URL location) {
        if (location == null) {
            return false;
        }
        String text = location.toExternalForm();
        final boolean archive = text.toLowerCase(Locale.ROOT).startsWith("jar:");
        if (archive) {
            text = text.substring("jar:".length());
            final int entry = text.indexOf("!/");
            text = entry < 0 ? text : text.substring(0, entry);
        }
        if (!text.toLowerCase(Locale.ROOT).startsWith("file:")) {
            // Runtime images and nested archives are never a compiler output directory.
            return true;
        }
        final Path path = path(text);
        if (path == null) {
            return false;
        }
        final Path normalized = path.toAbsolutePath().normalize();
        final Path real;
        try {
            real = normalized.toRealPath();
        } catch (final IOException | RuntimeException unreadable) {
            return false;
        }
        for (final Path directory : directories) {
            if (normalized.startsWith(directory) || real.startsWith(directory)) {
                return false;
            }
            try {
                final Path realDirectory = directory.toRealPath();
                if (normalized.startsWith(realDirectory) || real.startsWith(realDirectory)) {
                    return false;
                }
            } catch (final IOException missing) {
                // Nothing can be inside a directory that does not exist.
                continue;
            }
        }
        return true;
    }

    private static Path path(final String fileUrl) {
        try {
            return Path.of(new URI(fileUrl));
        } catch (final URISyntaxException | IllegalArgumentException | FileSystemNotFoundException notEncoded) {
            try {
                // File.toURL and some launchers leave spaces and other characters unescaped.
                return new File(fileUrl.substring("file:".length())).toPath();
            } catch (final InvalidPathException invalid) {
                return null;
            }
        }
    }
}
