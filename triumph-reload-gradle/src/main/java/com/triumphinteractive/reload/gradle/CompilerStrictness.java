package com.triumphinteractive.reload.gradle;

import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Task;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

/**
 * Watches the {@code failOnError} options of a compile task while the task runs, and records beside its
 * classes whether the compiler that produced them failed on errors.
 *
 * <p>A build script can set the option in an action of the task, for example in a {@code doFirst}.
 * The compiler reads it only then, so what the task was configured with says nothing, and with the
 * configuration cache the configuration is not even looked at again. Gradle still reports the task as a
 * success when its compilation failed.</p>
 *
 * <p>So this action runs before the first action of the task, after its last one, and between every two
 * of them, see {@link #watch}. No action can then set the option for the compiler and restore it unseen,
 * wherever the compiler is among the actions.</p>
 *
 * <p>The record is a declared output of the task, written by this action of it. Gradle therefore keeps
 * it together with the classes: a task that is up to date has the record of the run that produced its
 * classes, a task that is restored from the build cache gets the record of the run that was stored, and
 * a task whose record was removed runs again. The record is a plain task output and no certificate, so
 * it is written whether the plugin is enabled or not.</p>
 *
 * <p>A run that fails on errors says strict only of the sources that it compiled. When Gradle knows
 * which sources changed, the compiler gets those alone, and the other classes stay what an earlier run
 * left. So a run may record strict only when it starts from a record that says strict, or from none.
 * It finds none when it is to compile every source: before Gradle runs a compile task without knowing
 * what changed, it removes the outputs of the task, and the record with them. That is so after
 * {@code clean}, after a change of the task or of its compiler arguments, and after a run that failed
 * and left other outputs than the run before it. A run that finds any other record leaves it as it is,
 * also when the run itself fails on errors.</p>
 *
 * <p>A record that says strict of classes that are no longer those of a strict compiler must not stay,
 * because a later build that finds the task up to date would believe it. When such a record can be
 * neither replaced nor removed, the task fails. Gradle then neither finds the task up to date with that
 * record nor stores it in the build cache. That is the one case in which the record fails a build.</p>
 *
 * <p>The class is named, and no lambda, because Gradle neither caches a task nor finds it up to date
 * when one of its actions is a lambda. It is not final, so that a test can make the file operations
 * fail as they do for a file that another process holds.</p>
 */
class CompilerStrictness implements Action<Task> {
    /** What a compile task recorded about the compiler that produced its classes. */
    enum Evidence {
        /** Every sample of its last run found {@code failOnError} true, and so did the runs that left classes before it. */
        STRICT,
        /** A sample of a run found {@code failOnError} false, and no run has compiled every source since. */
        LENIENT,
        /** There is no record, so nothing is known about that run. */
        MISSING
    }

    private static final String STRICT = "strict";
    private static final String LENIENT = "lenient";

    private final String path;
    private final Provider<RegularFile> record;
    private final Provider<CompileTaskOutcomes> outcomes;
    private final boolean first;
    private final boolean last;

    CompilerStrictness(
        final String path,
        final Provider<RegularFile> record,
        final Provider<CompileTaskOutcomes> outcomes,
        final boolean first,
        final boolean last
    ) {
        this.path = path;
        this.record = record;
        this.outcomes = outcomes;
        this.first = first;
        this.last = last;
    }

    /**
     * Samples the options of a compile task around each of the actions that it has now.
     *
     * <p>To be called once, when the tasks of the build are known. A {@code doFirst} or {@code doLast}
     * that is added later runs outside of the samples, and so is seen by them too.</p>
     *
     * @param task a compile task of the main source set
     * @param path its build tree path, as Gradle reports the task
     * @param record where the task keeps the record, resolved when the task runs
     * @param outcomes the service that collects what the samples saw in this build
     */
    static void watch(
        final Task task,
        final String path,
        final Provider<RegularFile> record,
        final Provider<CompileTaskOutcomes> outcomes
    ) {
        final List<Action<? super Task>> actions = task.getActions();
        final int count = actions.size();
        // From the end, so that the positions of the actions before an insertion stay valid.
        for (int index = count; index >= 0; index--) {
            actions.add(index, new CompilerStrictness(path, record, outcomes, index == 0, index == count));
        }
    }

    @Override
    public void execute(final Task task) {
        final boolean now = TriumphReloadPlugin.toleratesCompilationErrors(task);
        final Path file = record.get().getAsFile().toPath();
        // Before anything else, and not inside the try below: a record that can't be dealt with fails the task.
        final boolean strictClasses = first && startsFromStrictClasses(file);
        boolean lenient = now;
        boolean strict = false;
        try {
            final CompileTaskOutcomes seen = outcomes.get();
            lenient = seen.toleratedErrors(path, now);
            if (first) {
                seen.started(path, strictClasses);
            }
            strict = last && !lenient && seen.startedFromStrictClasses(path);
        } catch (final RuntimeException unavailable) {
            // Then no outcome of the task arrives either, and no build certifies classes without a record.
        }
        if (lenient) {
            recordLenient(file);
        } else if (strict) {
            try {
                writeRecord(file, STRICT);
            } catch (final IOException failure) {
                task.getLogger().info("Triumph Reload could not record that {} fails on compilation errors."
                    + " Its classes are not certified.", path, failure);
                try {
                    deleteRecord(file);
                } catch (final IOException ignored) {
                    // The run started without a record, so what is left is at most a part of this one.
                }
            }
        }
    }

    /**
     * Looks at the record that the task has before its first action, and removes one that says strict:
     * it says nothing about this run, also when this run fails.
     *
     * @param file the record of the task
     * @return whether the classes that the task starts from are all those of a compiler that failed on
     *     errors. That is so with a record that says strict, and without a record, when the task is to
     *     compile every source
     * @throws GradleException when a record that says strict, or can say it, can't be taken away
     */
    private boolean startsFromStrictClasses(final Path file) {
        final byte[] content;
        try {
            content = readRecord(file);
        } catch (final NoSuchFileException absent) {
            return true;
        } catch (final IOException unreadable) {
            // It can say strict or lenient. So it is neither believed nor removed, but replaced.
            recordLenient(file);
            return false;
        }
        if (!STRICT.equals(text(content))) {
            // What an earlier run left is not known to be compiled again. Kept, whatever this run does.
            return false;
        }
        try {
            deleteRecord(file);
        } catch (final IOException failure) {
            throw new GradleException("Triumph Reload could not remove " + file + ", which records that " + path
                + " compiled with failOnError. The task changes its classes now, and a later build would believe"
                + " the record of the earlier ones. Remove the file, or the build directory, and run the build"
                + " again.", failure);
        }
        return true;
    }

    /**
     * Makes the record say lenient. Without it, a later build would take the classes of this run for
     * those of a compiler that failed on errors, so the task fails when the record can't be written.
     */
    private void recordLenient(final Path file) {
        try {
            if (LENIENT.equals(text(readRecord(file)))) {
                return;
            }
        } catch (final IOException absentOrUnreadable) {
            // Then it is written.
        }
        try {
            writeRecord(file, LENIENT);
        } catch (final IOException failure) {
            throw new GradleException("Triumph Reload could not record in " + file + " that failOnError is false"
                + " for " + path + ". Without that record, a later build would take its classes for those of a"
                + " compiler that fails on errors. Remove the file, or the build directory, and run the build"
                + " again.", failure);
        }
    }

    /**
     * Reads what a compile task recorded.
     *
     * @param file the record of the task
     * @return its content, or {@link Evidence#MISSING} for a record that is absent or unreadable
     */
    static Evidence read(final Path file) {
        try {
            final String content = Files.readString(file).strip();
            return STRICT.equals(content) ? Evidence.STRICT
                : LENIENT.equals(content) ? Evidence.LENIENT : Evidence.MISSING;
        } catch (final IOException | RuntimeException unreadable) {
            return Evidence.MISSING;
        }
    }

    /** As text, without failing on bytes that are none: a damaged record says something, only not strict. */
    private static String text(final byte[] content) {
        return new String(content, StandardCharsets.UTF_8).strip();
    }

    byte[] readRecord(final Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    void writeRecord(final Path file, final String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    void deleteRecord(final Path file) throws IOException {
        Files.deleteIfExists(file);
    }
}
