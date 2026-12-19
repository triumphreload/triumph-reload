package com.triumphinteractive.reload.core;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Selects the minimum safe reload tier for a batch of file changes.
 *
 * <p>This is the safety boundary of the reload engine: class-byte uncertainty and malformed
 * input must fail upward to context rebuild, never downward to in-place reload. Classification
 * deliberately stays runtime-agnostic so identical class shapes receive the same conservative
 * answer on every VM. The engine may only downgrade that answer after separately detecting a
 * runtime capability.</p>
 */
public final class ChangeClassifier {

    private static final Set<String> BUILD_FILENAMES = Set.of(
        "build.gradle", "build.gradle.kts",
        "settings.gradle", "settings.gradle.kts",
        "gradle.properties", "libs.versions.toml",
        "pom.xml");

    private static final List<String> PRESENTATION_EXTENSIONS = List.of(
        ".gsp", ".gson", ".html", ".htm", ".ftlh", ".ftl", ".mustache", ".peb",
        ".css", ".js", ".png", ".jpg", ".jpeg",
        ".gif", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".map");

    /**
     * Classifies every change and returns the highest required reload tier.
     *
     * @param changeSet the batch to classify
     * <p>Newly created classes can never use enhanced redefinition and always require context
     * rebuild because redefining a class cannot register a new framework component or Grails
     * artefact.</p>
     *
     * @return a non-null reload tier selected without consulting runtime capabilities
     */
    public ReloadTier classify(final ChangeSet changeSet) {
        Objects.requireNonNull(changeSet, "changeSet");
        ReloadTier tier = ReloadTier.RESOURCE;
        for (final FileChange change : changeSet.changes()) {
            tier = higher(tier, classifyChange(change));
        }
        return tier;
    }

    private static ReloadTier classifyChange(final FileChange change) {
        final Path path = change.path();
        final String filename = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (isBuildInput(path, filename)) {
            return ReloadTier.JVM_RESTART;
        }
        if (filename.equals("module-info.class")) {
            return ReloadTier.JVM_RESTART;
        }
        if (!filename.endsWith(".class")) {
            return classifyNonClassFile(path, filename);
        }
        return switch (change.kind()) {
            case CREATED, DELETED -> ReloadTier.CONTEXT_REBUILD;
            case MODIFIED -> classifyModifiedClass(change);
        };
    }

    /**
     * Classifies a file that is not compiled bytecode.
     *
     * <p>Only files positively recognised as presentation or localisation resources may be
     * downgraded to {@link ReloadTier#RESOURCE}. Everything else - configuration in particular -
     * defaults to {@link ReloadTier#CONTEXT_REBUILD}, because an unrecognised file may carry
     * bean definitions, property values, or mappings that the running context has already read.
     * Treating an unknown file as a harmless resource would be a downward failure, which this
     * classifier must never do.</p>
     */
    private static ReloadTier classifyNonClassFile(final Path path, final String filename) {
        if (isLocalisationResource(path, filename)) {
            return ReloadTier.RESOURCE;
        }
        if (isPresentationResource(path, filename)) {
            return ReloadTier.RESOURCE;
        }
        return ReloadTier.CONTEXT_REBUILD;
    }

    private static boolean isLocalisationResource(final Path path, final String filename) {
        return filename.endsWith(".properties")
            && (filename.startsWith("messages")
                || hasDirectory(path, "i18n")
                || hasDirectory(path, "messages"));
    }

    private static boolean isPresentationResource(final Path path, final String filename) {
        for (final String extension : PRESENTATION_EXTENSIONS) {
            if (filename.endsWith(extension)) {
                return true;
            }
        }
        return hasDirectory(path, "views")
            || hasDirectory(path, "templates")
            || hasDirectory(path, "static")
            || hasDirectory(path, "assets")
            || hasDirectory(path, "public");
    }

    private static ReloadTier classifyModifiedClass(final FileChange change) {
        final byte[] previousBytes = change.previousBytes();
        final byte[] currentBytes = change.currentBytes();
        if (previousBytes == null || currentBytes == null) {
            return ReloadTier.CONTEXT_REBUILD;
        }
        try {
            return ShapeComparator.compare(ClassShapeReader.read(previousBytes), ClassShapeReader.read(currentBytes)).structural()
                ? ReloadTier.CONTEXT_REBUILD
                : ReloadTier.IN_PLACE;
        } catch (final RuntimeException exception) {
            return ReloadTier.CONTEXT_REBUILD;
        }
    }

    /**
     * Recognises inputs that change the classpath or the build itself, which no in-JVM reload can
     * absorb. The Kotlin DSL variants and the Gradle version catalog are included because omitting
     * them would let a dependency change be mistaken for an ordinary edit.
     */
    private static boolean isBuildInput(final Path path, final String filename) {
        return BUILD_FILENAMES.contains(filename)
            || filename.endsWith(".jar")
            || hasDirectory(path, "gradle");
    }

    /**
     * Matches a directory name only on segments relative to the owning project, not on checkout
     * ancestors. A project checked out under {@code .../gradle/...} must not force a JVM restart,
     * and a checkout under {@code .../static/} or {@code .../public/} must not downgrade
     * {@code application.yml} to a resource change.
     *
     * <p>{@link FileChange} carries no source root. Absolute paths are anchored on the last
     * conventional marker ({@code src/main}, {@code src/test}, {@code grails-app},
     * {@code build/classes}, {@code gradle/wrapper}). Relative paths, which tests and any caller
     * that already relativized use, match every segment. An absolute path with no marker fails
     * upward: build-input names still match, presentation and localisation names do not.</p>
     */
    private static boolean hasDirectory(final Path path, final String directory) {
        final int start = relativeSegmentStart(path, directory);
        if (start < 0) {
            return false;
        }
        int index = 0;
        for (final Path part : path) {
            if (index >= start && part.toString().equalsIgnoreCase(directory)) {
                return true;
            }
            index++;
        }
        return false;
    }

    private static int relativeSegmentStart(final Path path, final String directory) {
        if (path.getRoot() == null) {
            return 0;
        }
        final int marker = lastProjectMarker(path);
        if (marker >= 0) {
            return marker;
        }
        return "gradle".equalsIgnoreCase(directory) ? 0 : -1;
    }

    private static int lastProjectMarker(final Path path) {
        int index = 0;
        int best = -1;
        String previous = null;
        for (final Path part : path) {
            final String name = part.toString();
            if (previous != null) {
                if (previous.equalsIgnoreCase("src")
                    && (name.equalsIgnoreCase("main") || name.equalsIgnoreCase("test"))) {
                    best = Math.max(best, index - 1);
                }
                if (previous.equalsIgnoreCase("build") && name.equalsIgnoreCase("classes")) {
                    best = Math.max(best, index - 1);
                }
                if (previous.equalsIgnoreCase("gradle") && name.equalsIgnoreCase("wrapper")) {
                    best = Math.max(best, index - 1);
                }
            }
            if (name.equalsIgnoreCase("grails-app")) {
                best = Math.max(best, index);
            }
            previous = name;
            index++;
        }
        return best;
    }

    private static ReloadTier higher(final ReloadTier left, final ReloadTier right) {
        return left.atLeast(right) ? left : right;
    }
}
