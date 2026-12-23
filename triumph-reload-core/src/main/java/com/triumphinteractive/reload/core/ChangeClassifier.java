package com.triumphinteractive.reload.core;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import org.objectweb.asm.ClassReader;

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
        "gradle.properties", "pom.xml");

    private static final String VERSION_CATALOG = "libs.versions.toml";

    private static final List<String> GRADLE_EXTENSIONS = List.of(".gradle", ".gradle.kts", ".toml", ".lockfile");

    private static final Set<String> GRADLE_FILENAMES = Set.of(
        "gradle-wrapper.properties", "gradle-daemon-jvm.properties", "verification-metadata.xml",
        "verification-keyring.keys", "verification-keyring.gpg");

    private static final List<String> CODE_EXTENSIONS = List.of(".class", ".java", ".groovy", ".kt");

    private static final Set<String> SOURCE_SET_DIRECTORIES = Set.of("java", "groovy", "kotlin", "resources");

    private static final List<String> PRESENTATION_EXTENSIONS = List.of(
        ".gsp", ".gson", ".html", ".htm", ".ftlh", ".ftl", ".mustache", ".peb",
        ".css", ".js", ".png", ".jpg", ".jpeg",
        ".gif", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".map");

    /**
     * Configuration and source extensions that a presentation directory name never downgrades to a
     * published resource. The running context or a framework may already have read such a
     * configuration file, wherever it sits.
     *
     * <p>The source extensions are a guard of this classifier alone. The engine hands {@code .java} and
     * {@code .groovy} sources to its compiler before it asks for a resource tier, so for them this list
     * changes nothing in a running application. It decides only for a caller that classifies such a
     * path as a resource, and for the sources that the engine does not compile.</p>
     */
    private static final List<String> CONTEXT_EXTENSIONS = List.of(
        ".yml", ".yaml", ".properties", ".xml", ".json", ".toml",
        ".groovy", ".java", ".kt", ".kts", ".scala");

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
        return classify(changeSet, ignored -> false);
    }

    /**
     * Classifies every change, trusting the caller where it has proved that an edit left class
     * initializers and constructors alone.
     *
     * <p>Two compilers can order equivalent generated initializer code differently. A caller that
     * compared one compiler against itself can answer that question better than the raw bytes can.
     * The answer never affects declaration changes.</p>
     *
     * @param changeSet the batch to classify
     * @param initializersUnchanged accepts a modified class whose initializer code is proved unchanged
     * @return a non-null reload tier selected without consulting runtime capabilities
     */
    public ReloadTier classify(final ChangeSet changeSet, final Predicate<FileChange> initializersUnchanged) {
        return classify(changeSet, initializersUnchanged, ignored -> null);
    }

    /**
     * Classifies every change with access to classes outside the batch.
     *
     * <p>Groovy compiles a closure into its own class. Whether a changed closure runs only while its
     * enclosing class initializes is visible in the enclosing class, which often did not change.</p>
     *
     * @param changeSet the batch to classify
     * @param initializersUnchanged accepts a modified class whose initializer code is proved unchanged
     * @param classBytes current bytes by binary class name, or null where unknown
     * @return a non-null reload tier selected without consulting runtime capabilities
     */
    public ReloadTier classify(
        final ChangeSet changeSet,
        final Predicate<FileChange> initializersUnchanged,
        final Function<String, byte[]> classBytes
    ) {
        Objects.requireNonNull(changeSet, "changeSet");
        Objects.requireNonNull(initializersUnchanged, "initializersUnchanged");
        Objects.requireNonNull(classBytes, "classBytes");
        final Map<String, byte[]> batch = new HashMap<>();
        for (final FileChange change : changeSet.changes()) {
            if (change.kind() == ChangeKind.MODIFIED && change.currentBytes() != null) {
                try {
                    batch.put(new ClassReader(change.currentBytes()).getClassName().replace('/', '.'),
                        change.currentBytes());
                } catch (final RuntimeException notAClass) {
                    // Classifying this change below fails upward on the same bytes.
                }
            }
        }
        final Function<String, byte[]> lookup = name -> {
            final byte[] changed = batch.get(name);
            return changed == null ? classBytes.apply(name) : changed;
        };
        ReloadTier tier = ReloadTier.RESOURCE;
        for (final FileChange change : changeSet.changes()) {
            tier = higher(tier, classifyChange(change, initializersUnchanged, lookup));
        }
        return tier;
    }

    private static ReloadTier classifyChange(
        final FileChange change,
        final Predicate<FileChange> initializersUnchanged,
        final Function<String, byte[]> classBytes
    ) {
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
            case MODIFIED -> classifyModifiedClass(change, initializersUnchanged, classBytes);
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

    /**
     * Recognises presentation files by extension, or by a presentation directory for other content
     * such as text templates, images, and fonts.
     *
     * <p>The directory alone is not enough for configuration or source. A {@code templates/mail.yml}
     * or {@code static/routes.properties} may hold values that beans have already read, so it keeps
     * the rebuild tier. Message bundles are recognised before this method is asked.</p>
     */
    private static boolean isPresentationResource(final Path path, final String filename) {
        if (hasPresentationExtension(filename)) {
            return true;
        }
        if (CONTEXT_EXTENSIONS.stream().anyMatch(filename::endsWith)) {
            return false;
        }
        return hasDirectory(path, "views")
            || hasDirectory(path, "templates")
            || hasDirectory(path, "static")
            || hasDirectory(path, "assets")
            || hasDirectory(path, "public");
    }

    private static boolean hasPresentationExtension(final String filename) {
        return PRESENTATION_EXTENSIONS.stream().anyMatch(filename::endsWith);
    }

    private static ReloadTier classifyModifiedClass(
        final FileChange change,
        final Predicate<FileChange> initializersUnchanged,
        final Function<String, byte[]> classBytes
    ) {
        final byte[] previousBytes = change.previousBytes();
        final byte[] currentBytes = change.currentBytes();
        if (previousBytes == null || currentBytes == null) {
            return ReloadTier.CONTEXT_REBUILD;
        }
        try {
            if (ShapeComparator.compare(
                ClassShapeReader.read(previousBytes), ClassShapeReader.read(currentBytes)).structural()) {
                return ReloadTier.CONTEXT_REBUILD;
            }
            // Redefinition never reruns <clinit> or <init>, so existing state would stay stale.
            return InitializerComparator.changed(change, classBytes) && !initializersUnchanged.test(change)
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
            // A build can keep its catalog anywhere, but below a source or resource root it is content.
            || filename.equals(VERSION_CATALOG) && !belowApplicationRoot(path, path.getNameCount() - 1)
            || isGradleMetadata(path, filename);
    }

    /**
     * Recognises files in a build's own {@code gradle} directory, such as the wrapper, version
     * catalogs, and script plugins.
     *
     * <p>A package or resource folder named {@code gradle} is application content. Anything below a
     * source, resource, or compiled class root is therefore excluded. Every file directly in a
     * {@code gradle} or {@code gradle/wrapper} directory counts, and so does recognized build metadata
     * deeper down, such as {@code gradle/scripts/publishing.gradle}, a version catalog, or a dependency
     * lock file. Other files deeper down do not, because the whole checkout may sit below a folder named
     * {@code gradle}. In a relative path, other files count only when {@code gradle} is the first segment.</p>
     */
    private static boolean isGradleMetadata(final Path path, final String filename) {
        if (CODE_EXTENSIONS.stream().anyMatch(filename::endsWith) || hasPresentationExtension(filename)) {
            return false;
        }
        final int last = path.getNameCount() - 1;
        if (belowApplicationRoot(path, last)) {
            return false;
        }
        final boolean recognized = GRADLE_EXTENSIONS.stream().anyMatch(filename::endsWith)
            || GRADLE_FILENAMES.contains(filename);
        for (int index = 0; index < last; index++) {
            if (!path.getName(index).toString().equalsIgnoreCase("gradle")) {
                continue;
            }
            final boolean wrapper = index + 2 == last
                && path.getName(index + 1).toString().equalsIgnoreCase("wrapper");
            if (recognized || wrapper || (path.isAbsolute() ? index + 1 == last : index == 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean belowApplicationRoot(final Path path, final int limit) {
        for (int index = 0; index < limit; index++) {
            final String name = path.getName(index).toString();
            if (name.equalsIgnoreCase("grails-app")) {
                return true;
            }
            if (index + 1 < limit) {
                final String next = path.getName(index + 1).toString();
                // A bare "src" is often a checkout ancestor, so it needs a source set below it.
                if (name.equalsIgnoreCase("src")
                    && (next.equalsIgnoreCase("main") || next.equalsIgnoreCase("test")
                        || index + 2 < limit && SOURCE_SET_DIRECTORIES.contains(
                            path.getName(index + 2).toString().toLowerCase(Locale.ROOT)))) {
                    return true;
                }
                if (name.equalsIgnoreCase("build")
                    && (next.equalsIgnoreCase("classes") || next.equalsIgnoreCase("resources"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Matches a directory name only on segments relative to the owning project, not on checkout
     * ancestors. A checkout under {@code .../static/} or {@code .../public/} must not downgrade
     * {@code application.yml} to a resource change.
     *
     * <p>{@link FileChange} carries no source root. Absolute paths are anchored on the last
     * conventional marker ({@code src/main}, {@code src/test}, {@code grails-app},
     * {@code build/classes}). Relative paths, which tests and any caller
     * that already relativized use, match every segment. An absolute path with no marker fails
     * upward: presentation and localisation names do not match.</p>
     */
    private static boolean hasDirectory(final Path path, final String directory) {
        final int start = relativeSegmentStart(path);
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

    private static int relativeSegmentStart(final Path path) {
        if (path.getRoot() == null) {
            return 0;
        }
        return lastProjectMarker(path);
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
