package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.core.FileLockRetry;
import com.triumphinteractive.reload.engine.RetiredClasses;
import com.triumphinteractive.reload.engine.SiblingClassOutputs;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Takes the {@code compileJava} classes of deleted Java sources out of the output for one rebuild.
 *
 * <p>The engine publishes to, and deletes from, the Groovy output only. Without this step, the class
 * Gradle compiled into {@code classes/java/main} would stay loadable and discoverable after its source
 * is gone.</p>
 *
 * <p>Every file is checked before the first one moves, and it must still be the file whose owner the
 * engine verified. Another build may have replaced it with a class of another source. Files move to a staging directory beside the
 * output and are deleted only after the rebuild succeeds, so a failed rebuild can move them back. A
 * class that Gradle generated again in the meantime is never overwritten, and it rejects the rebuild.</p>
 */
final class RetiredJavaClasses {
    private static final System.Logger LOGGER = System.getLogger(RetiredJavaClasses.class.getName());
    private static final Path JAVA_OUTPUT = Path.of("classes", "java", "main");

    private final List<Path> stagingDirectories = new ArrayList<>();
    private final List<Retired> retired = new ArrayList<>();
    /** Classes that were already gone, by file. Nothing is staged for them, but they must stay away too. */
    private final Map<Path, Absent> absent = new LinkedHashMap<>();

    /** A class file that passed every check, with the content that was checked. */
    private record Candidate(Path output, byte[] bytes) {
    }

    /** The class that was missing, and the source it belonged to. */
    private record Absent(String name, RetiredClasses classes) {
    }

    /** One class file, where it is staged, and the bytes a restoration must reproduce. */
    private record Retired(Path output, Path classFile, Path backup, byte[] bytes) {
    }

    /**
     * Moves the owned classes of every deleted Java source out of the output.
     *
     * @param sources changed sources of the batch
     * @param ownership classes by deleted source, or null when the caller has no verified ownership
     * @param outputDirectories application class outputs
     * @throws IOException when ownership is unknown or a file is unsafe to move; {@link #restore} undoes a
     *     move that failed part way
     */
    void retire(
        final List<Path> sources,
        final Map<Path, RetiredClasses> ownership,
        final List<Path> outputDirectories
    ) throws IOException {
        final List<Path> javaOutputs = outputDirectories.stream()
            .map(output -> output.toAbsolutePath().normalize())
            .filter(output -> output.endsWith(JAVA_OUTPUT))
            .toList();
        final boolean outputExists = javaOutputs.stream()
            .anyMatch(output -> Files.exists(output, LinkOption.NOFOLLOW_LINKS));
        final Map<Path, Candidate> owned = new LinkedHashMap<>();
        for (final Path source : sources) {
            final Path normalized = source.toAbsolutePath().normalize();
            if (javaOutputs.isEmpty() || !normalized.toString().endsWith(".java") || Files.exists(normalized)) {
                continue;
            }
            final RetiredClasses classes = ownership == null ? null : ownership.get(normalized);
            if (classes == null && !outputExists) {
                continue;
            }
            if (classes == null) {
                throw new IOException("The classes of the deleted source " + normalized
                    + " are not known, so they were not removed; JVM restart required");
            }
            for (final Path output : javaOutputs) {
                for (final String name : classes.names()) {
                    final Path classFile = output.resolve(name.replace('.', '/') + ".class").normalize();
                    if (classFile.startsWith(output) && !Files.exists(classFile, LinkOption.NOFOLLOW_LINKS)) {
                        // The class belongs to the engine's own output, which the engine already updated, or
                        // another build removed it. Either way nothing may write it while the application starts.
                        absent.put(classFile, new Absent(name, classes));
                        continue;
                    }
                    SiblingClassOutputs.requireContained(output, classFile);
                    final byte[] bytes = Files.readAllBytes(classFile);
                    if (!classes.verified(name, bytes)) {
                        throw new IOException(classFile + " is not the class that was verified for the deleted source "
                            + normalized + "; another build may own it now");
                    }
                    owned.put(classFile, new Candidate(output, bytes));
                }
            }
        }
        final Map<Path, Path> staging = new LinkedHashMap<>();
        for (final Map.Entry<Path, Candidate> entry : owned.entrySet()) {
            final Path output = entry.getValue().output();
            Path directory = staging.get(output);
            if (directory == null) {
                // A sibling of the output is on the same volume, so each move can be atomic.
                directory = Files.createTempDirectory(output.getParent(), ".triumph-retired-");
                staging.put(output, directory);
                stagingDirectories.add(directory);
            }
            final Path classFile = entry.getKey();
            final Path backup = directory.resolve(retired.size() + ".class");
            retired.add(new Retired(output, classFile, backup, entry.getValue().bytes()));
            FileLockRetry.run(classFile, () -> Files.move(classFile, backup, StandardCopyOption.ATOMIC_MOVE));
            final byte[] moved = Files.readAllBytes(backup);
            if (!Arrays.equals(moved, entry.getValue().bytes())) {
                // Restoring must bring back the file that was moved, not the one that was checked.
                retired.set(retired.size() - 1, new Retired(output, classFile, backup, moved));
                throw new IOException(classFile + " was replaced by another build while it was removed");
            }
        }
    }

    /**
     * Checks that no class of a deleted source is in the output after the application started.
     *
     * @throws IOException when another build wrote one of the files again
     */
    void requireAbsent() throws IOException {
        final List<Path> expected = new ArrayList<>(absent.keySet());
        retired.forEach(entry -> expected.add(entry.classFile()));
        for (final Path classFile : expected) {
            if (!Files.notExists(classFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Another build wrote " + classFile
                    + " again although its source is deleted");
            }
        }
    }

    /**
     * Moves every class back and checks the result.
     *
     * @return one problem per class whose original content is not in the output, and per class that another
     *     build added; empty when the output matches the previous application
     */
    List<String> restore() {
        final List<String> problems = new ArrayList<>();
        Throwable fatal = null;
        for (final Retired entry : retired) {
            try {
                restore(entry);
            } catch (final IOException | RuntimeException | Error failure) {
                if (FatalErrors.isFatal(failure)) {
                    fatal = FatalErrors.combine(fatal, failure);
                }
                final String problem = entry.classFile() + " could not be restored ("
                    + Objects.requireNonNullElse(failure.getMessage(), failure.getClass().getName()) + ")"
                    + (Files.exists(entry.backup()) ? "; the previous class is kept at " + entry.backup() : "");
                LOGGER.log(System.Logger.Level.WARNING,
                    "[triumph] " + problem + "; run a Gradle build before restarting", failure);
                problems.add(problem);
            }
        }
        for (final Map.Entry<Path, Absent> entry : absent.entrySet()) {
            try {
                requireAbsentOrVerified(entry.getKey(), entry.getValue());
            } catch (final IOException | RuntimeException | Error failure) {
                if (FatalErrors.isFatal(failure)) {
                    fatal = FatalErrors.combine(fatal, failure);
                }
                problems.add(entry.getKey() + " changed during the rebuild ("
                    + Objects.requireNonNullElse(failure.getMessage(), failure.getClass().getName()) + ")");
            }
        }
        FatalErrors.rethrow(fatal);
        if (problems.isEmpty()) {
            discard();
        }
        return List.copyOf(problems);
    }

    /** Deletes the staged classes once the application runs without them. */
    void discard() {
        for (final Path directory : stagingDirectories) {
            try {
                for (final Retired entry : retired) {
                    if (entry.backup().startsWith(directory)) {
                        Files.deleteIfExists(entry.backup());
                    }
                }
                Files.deleteIfExists(directory);
            } catch (final IOException failure) {
                // The directory is outside every class path, so a leftover cannot be loaded.
                LOGGER.log(System.Logger.Level.WARNING, "[triumph] could not delete " + directory, failure);
            }
        }
        retired.clear();
        absent.clear();
        stagingDirectories.clear();
    }

    /** The previous application may run without the class, or with exactly the class that was verified. */
    private static void requireAbsentOrVerified(final Path classFile, final Absent expected) throws IOException {
        if (Files.notExists(classFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isRegularFile(classFile, LinkOption.NOFOLLOW_LINKS)
            || !expected.classes().verified(expected.name(), Files.readAllBytes(classFile))) {
            throw new IOException("another build wrote a different class in the meantime");
        }
    }

    private static void restore(final Retired entry) throws IOException {
        SiblingClassOutputs.requireContained(entry.output(), entry.classFile());
        if (!Files.exists(entry.classFile(), LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(entry.backup(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("the staged class is missing");
            }
            // Without REPLACE_EXISTING, a class that appears right now fails the move instead of being lost.
            FileLockRetry.run(entry.classFile(), () -> Files.move(entry.backup(), entry.classFile()));
        }
        if (!Arrays.equals(entry.bytes(), Files.readAllBytes(entry.classFile()))) {
            throw new IOException("another build wrote a different class in the meantime");
        }
    }
}
