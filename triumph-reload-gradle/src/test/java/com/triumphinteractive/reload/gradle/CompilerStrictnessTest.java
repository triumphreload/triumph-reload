package com.triumphinteractive.reload.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The record of a compile task says strict only of classes that a strict compiler is known to have
 * produced, all of them. A record that says so of other classes never stays for a later build.
 */
final class CompilerStrictnessTest {
    private static final String TASK = ":compileJava";

    @TempDir
    Path directory;

    private JavaCompile task;
    private Provider<RegularFile> record;
    private Provider<CompileTaskOutcomes> outcomes;
    private Path file;

    @BeforeEach
    void createTask() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply("java");
        task = (JavaCompile) project.getTasks().getByName("compileJava");
        file = directory.resolve("tmp/triumphReload/compileJava.strictness");
        record = project.getLayout().file(project.provider(file::toFile));
        outcomes = project.getGradle().getSharedServices()
            .registerIfAbsent("outcomes", CompileTaskOutcomes.class, spec -> { });
    }

    /**
     * Gradle removes the record with the other outputs before a run that compiles every source. A run
     * that still finds one compiles only what changed, and so vouches for no more than that record does.
     */
    @Test
    void aRunRecordsStrictOnlyOnTopOfClassesThatAStrictCompilerLeft() throws IOException {
        // No record: the task compiles every source.
        run(() -> assertFalse(Files.exists(file)));
        assertEquals("strict", Files.readString(file));

        // On top of those, an incremental run. The record of the earlier run is gone while it compiles.
        run(() -> assertFalse(Files.exists(file), "a run that fails must leave no record of the run before it"));
        assertEquals("strict", Files.readString(file));

        // A run that tolerates errors, with the option restored before the last action.
        outcomes.get().forget(List.of(TASK));
        sample(true, false).execute(task);
        task.getOptions().setFailOnError(false);
        sample(false, false).execute(task);
        assertEquals("lenient", Files.readString(file));
        task.getOptions().setFailOnError(true);
        sample(false, true).execute(task);
        assertEquals("lenient", Files.readString(file));

        // Strict runs on top of that keep the record: they don't compile what the lenient run left.
        for (int runs = 0; runs < 2; runs++) {
            run(() -> assertEquals("lenient", read()));
            assertEquals("lenient", Files.readString(file));
        }

        // A damaged record is not strict either, and it is not taken for an absent one.
        Files.writeString(file, "stri");
        run(() -> { });
        assertEquals("stri", Files.readString(file));
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(file));
        Files.write(file, new byte[] {(byte) 0xC3, (byte) 0x28});
        run(() -> { });
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(file));

        // Once Gradle removed it, for a run that compiles every source, the record is strict again.
        Files.delete(file);
        run(() -> { });
        assertEquals("strict", Files.readString(file));

        // A task that is configured to tolerate errors says so from its first sample on.
        task.getOptions().setFailOnError(false);
        run(() -> assertEquals("lenient", read()));
        assertEquals("lenient", Files.readString(file));
    }

    /** The last sample alone vouches for nothing: it does not know what the task started from. */
    @Test
    void aRunWhoseStartWasNotSeenRecordsNothing() throws IOException {
        outcomes.get().forget(List.of(TASK));
        sample(false, true).execute(task);
        assertFalse(Files.exists(file));

        // Nor when the service of the build can't be used. A lenient compiler is still recorded then.
        final Project project = task.getProject();
        final Provider<CompileTaskOutcomes> unavailable = project.provider(() -> {
            throw new IllegalStateException("no service");
        });
        new CompilerStrictness(TASK, record, unavailable, true, false).execute(task);
        new CompilerStrictness(TASK, record, unavailable, false, true).execute(task);
        assertFalse(Files.exists(file));

        Files.createDirectories(file.getParent());
        Files.writeString(file, "strict");
        new CompilerStrictness(TASK, record, unavailable, true, false).execute(task);
        assertFalse(Files.exists(file), "the record of the earlier run is removed without the service too");
        task.getOptions().setFailOnError(false);
        new CompilerStrictness(TASK, record, unavailable, false, false).execute(task);
        assertEquals("lenient", Files.readString(file));
        task.getOptions().setFailOnError(true);
        new CompilerStrictness(TASK, record, unavailable, true, false).execute(task);
        new CompilerStrictness(TASK, record, unavailable, false, true).execute(task);
        assertEquals("lenient", Files.readString(file));
    }

    /**
     * A file that another process holds can be neither written nor deleted. A record in it that says
     * strict would outlive the run, and a later build that finds the task up to date, or takes it from
     * the build cache, would believe it. So the task fails, and Gradle keeps neither.
     */
    @Test
    void aStrictRecordThatCanBeNeitherReplacedNorRemovedFailsTheTask() throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "strict");

        // A run that fails on errors: it changes classes, and can fail and leave them changed.
        final GradleException strictRun = assertThrows(GradleException.class,
            () -> held(true, false, true, true).execute(task));
        assertTrue(strictRun.getMessage().contains(file.toString()), strictRun.getMessage());
        assertTrue(strictRun.getMessage().contains(TASK), strictRun.getMessage());
        assertInstanceOf(AccessDeniedException.class, strictRun.getCause());

        // A run that tolerates errors from its first sample on.
        task.getOptions().setFailOnError(false);
        assertThrows(GradleException.class, () -> held(true, false, true, true).execute(task));
        // The record did survive, which is why the task must not succeed with it.
        assertEquals("strict", Files.readString(file));

        // Removing it is enough when it can't be replaced, but the lenient run still has to be recorded.
        final GradleException unrecorded = assertThrows(GradleException.class,
            () -> held(true, false, true, false).execute(task));
        assertTrue(unrecorded.getMessage().contains("failOnError is false for " + TASK), unrecorded.getMessage());
        assertFalse(Files.exists(file));
    }

    /** The option can change after the first sample, when the record of the earlier run is already gone. */
    @Test
    void aLenientRunThatCanNotBeRecordedFailsTheTask() throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "strict");
        outcomes.get().forget(List.of(TASK));
        sample(true, false).execute(task);
        assertFalse(Files.exists(file));

        task.getOptions().setFailOnError(false);
        for (final boolean last : List.of(false, true)) {
            final GradleException failure = assertThrows(GradleException.class,
                () -> held(false, last, true, true).execute(task));
            assertInstanceOf(AccessDeniedException.class, failure.getCause());
        }
        // Without a record, the next run would be taken for one that starts from classes of a strict compiler.
        assertFalse(Files.exists(file));

        // A record that already says lenient needs no write, so a file that is held then fails nothing.
        Files.writeString(file, "lenient");
        held(false, true, true, true).execute(task);
        held(true, true, true, true).execute(task);
        assertEquals("lenient", Files.readString(file));
    }

    /** A record that can't be read can say strict. It is replaced, or the task fails. */
    @Test
    void aRecordThatCanNotBeReadIsNeitherBelievedNorRemoved() throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "strict");
        outcomes.get().forget(List.of(TASK));

        final GradleException failure = assertThrows(GradleException.class, () -> unreadable(true).execute(task));
        assertInstanceOf(AccessDeniedException.class, failure.getCause());
        assertEquals("strict", Files.readString(file));

        unreadable(false).execute(task);
        assertEquals("lenient", Files.readString(file));
        sample(false, true).execute(task);
        assertEquals("lenient", Files.readString(file), "the run did not start from classes of a strict compiler");
    }

    /** Failing to write strict loses the certificate of this build, and no more. */
    @Test
    void aStrictRecordThatCanNotBeWrittenFailsNothing() {
        outcomes.get().forget(List.of(TASK));
        sample(true, false).execute(task);

        held(false, true, true, false).execute(task);

        assertFalse(Files.exists(file));
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(file));
    }

    /** A run of the task as the samples see it: before its first action and after its last one. */
    private void run(final Runnable compiler) {
        outcomes.get().forget(List.of(TASK));
        sample(true, false).execute(task);
        compiler.run();
        sample(false, true).execute(task);
    }

    private String read() {
        try {
            return Files.readString(file);
        } catch (final IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private CompilerStrictness sample(final boolean first, final boolean last) {
        return new CompilerStrictness(TASK, record, outcomes, first, last);
    }

    /** A sample whose record is held by another process, as an open file is on Windows. */
    private CompilerStrictness held(final boolean first, final boolean last, final boolean noWrite, final boolean noDelete) {
        return new CompilerStrictness(TASK, record, outcomes, first, last) {
            @Override
            void writeRecord(final Path target, final String content) throws IOException {
                if (noWrite) {
                    throw new AccessDeniedException(target.toString());
                }
                super.writeRecord(target, content);
            }

            @Override
            void deleteRecord(final Path target) throws IOException {
                if (noDelete) {
                    throw new AccessDeniedException(target.toString());
                }
                super.deleteRecord(target);
            }
        };
    }

    /** A first sample whose record can't be read, and perhaps not written either. */
    private CompilerStrictness unreadable(final boolean noWrite) {
        return new CompilerStrictness(TASK, record, outcomes, true, false) {
            @Override
            byte[] readRecord(final Path target) throws IOException {
                throw new AccessDeniedException(target.toString());
            }

            @Override
            void writeRecord(final Path target, final String content) throws IOException {
                if (noWrite) {
                    throw new AccessDeniedException(target.toString());
                }
                super.writeRecord(target, content);
            }
        };
    }
}
