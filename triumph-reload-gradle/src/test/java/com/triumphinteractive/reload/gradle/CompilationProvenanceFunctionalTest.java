package com.triumphinteractive.reload.gradle;

import com.triumphinteractive.reload.engine.CompilationProvenance;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The record of a compilation is a development aid of {@code bootRun}. It must never reach an archive,
 * never fail a build, and never outlive the plugin that wrote it.
 */
final class CompilationProvenanceFunctionalTest {
    @TempDir
    Path projectDirectory;

    @Test
    void archivesNeverContainTheProvenanceMarker() throws IOException {
        writeSettings("archive-consumer", true);
        final String springBoot = ConsumerBuild.frameworkVersion("springBootVersion");
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'war'
                id 'com.triumphinteractive.reload'
                id 'org.springframework.boot' version '%s'
            }
            repositories { mavenCentral() }
            springBoot { mainClass = 'example.Application' }

            // An earlier version of the plugin wrote the marker into the class output. This puts one there
            // after the compilation, where no later task of the build removes it before the archives are made.
            def plantLegacyMarker = tasks.register('plantLegacyMarker') {
                dependsOn tasks.named('classes')
                doLast {
                    def classes = layout.buildDirectory.dir('classes/java/main').get().asFile
                    new File(classes, '%s').setText('legacy', 'UTF-8')
                    new File(classes, 'example/%s').setText('legacy', 'UTF-8')
                    new File(classes, 'control.marker').setText('control', 'UTF-8')
                }
            }
            tasks.withType(Jar).configureEach { dependsOn plantLegacyMarker }
            """.formatted(springBoot, CompilationProvenance.FILE_NAME, CompilationProvenance.FILE_NAME));
        writeSource("Application", "public static void main(String[] args) { }");

        final BuildResult result = ConsumerBuild.runner(projectDirectory,
            "jar", "bootJar", "war", "bootWar", "--stacktrace").build();

        for (final String task : List.of(":jar", ":bootJar", ":war", ":bootWar")) {
            assertEquals(TaskOutcome.SUCCESS, result.task(task).getOutcome(), task);
        }
        assertTrue(Files.isRegularFile(marker()), "the marker is kept under build/tmp");
        assertTrue(Files.isRegularFile(classOutput().resolve(CompilationProvenance.FILE_NAME)),
            "the legacy marker must have been in the class output while the archives were made");
        final List<Path> archives;
        try (var files = Files.list(projectDirectory.resolve("build/libs"))) {
            archives = files.sorted().toList();
        }
        assertEquals(4, archives.size(), archives.toString());
        for (final Path archive : archives) {
            final List<String> entries = entries(archive);
            assertTrue(entries.stream().anyMatch(entry -> entry.endsWith("example/Application.class")),
                archive + " " + entries);
            // The control file proves that a stray file in the class output does reach each archive.
            assertTrue(entries.stream().anyMatch(entry -> entry.endsWith("control.marker")), archive + " " + entries);
            assertEquals(List.of(), entries.stream()
                .filter(entry -> entry.contains("triumph-reload-provenance") || entry.contains("compilation.provenance"))
                .toList(), archive.toString());
        }
    }

    @Test
    void sourceRewrittenAfterTheCaptureDoesNotFailTheBuildAndLeavesNoMarker() throws IOException {
        writeSettings("rewritten-source-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }

            // Stands for a formatter or a code generator that the build runs before the compiler.
            def rewriteSource = tasks.register('rewriteSource') {
                mustRunAfter tasks.named('prepareTriumphReloadProvenance')
                def source = layout.projectDirectory.file('src/main/java/example/Formatted.java').asFile
                def stamp = providers.gradleProperty('rewrite')
                // Declaring the rewritten file as an output invalidates Gradle's VFS synchronously
                // before compileJava runs instead of racing macOS FSEvents.
                outputs.file(source)
                outputs.upToDateWhen { false }
                onlyIf { stamp.isPresent() }
                doLast {
                    source.setText('package example;\\npublic class Formatted { public static String stamp() { return "'
                        + stamp.get() + '"; } }\\n', 'UTF-8')
                }
            }
            tasks.named('compileJava') { dependsOn rewriteSource }
            """);
        final Path source = writeSource("Formatted", "public static String stamp() { return \"original\"; }");
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));

        final BuildResult rewritten = ConsumerBuild.runner(projectDirectory,
            "classes", "-Prewrite=first", "--info", "--stacktrace").build();

        assertEquals(TaskOutcome.SUCCESS, rewritten.task(":rewriteSource").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, rewritten.task(":compileJava").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, rewritten.task(":classes").getOutcome());
        assertTrue(Files.readString(source).contains("first"));
        assertTrue(rewritten.getOutput().contains("Triumph Reload did not certify the compiled classes, because a"
            + " source file changed after the build recorded the sources."), rewritten.getOutput());
        assertFalse(rewritten.getOutput().contains("Could not publish"), rewritten.getOutput());
        assertNoRecord();
        assertFalse(CompilationProvenance.matches(roots, classOutput(), marker()));

        // The same holds with the configuration cache, and when the cached build is reused.
        for (final String stamp : List.of("second", "third")) {
            final BuildResult cached = ConsumerBuild.runner(projectDirectory,
                "classes", "-Prewrite=" + stamp, "--configuration-cache", "--stacktrace").build();
            assertEquals(TaskOutcome.SUCCESS, cached.task(":classes").getOutcome());
            assertNoRecord();
        }

        // Once nothing rewrites a source during the build, the classes are certified again.
        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        assertFalse(Files.exists(classOutput().resolve(CompilationProvenance.FILE_NAME)));
    }

    @Test
    void disablingThePluginRemovesAPublishedMarker() throws IOException {
        writeSettings("disabled-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            triumphReload { enabled = !providers.gradleProperty('disableReload').isPresent() }
            """);
        final Path source = writeSource("Plain", "public static int value() { return 1; }");
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        // What an earlier version, and a build that failed between the capture and the classes, left behind.
        Files.writeString(classOutput().resolve(CompilationProvenance.FILE_NAME), Files.readString(marker()));
        Files.writeString(snapshot(), "stale");

        final BuildResult disabled = ConsumerBuild.runner(projectDirectory,
            "classes", "-PdisableReload=true", "--stacktrace").build();

        assertEquals(TaskOutcome.SUCCESS, disabled.task(":prepareTriumphReloadProvenance").getOutcome());
        assertNoRecord();
        assertTrue(Files.isRegularFile(classOutput().resolve("example/Plain.class")));

        // Disabled builds write nothing, also when the sources change.
        Files.writeString(source, Files.readString(source).replace("return 1", "return 2"));
        ConsumerBuild.runner(projectDirectory, "classes", "-PdisableReload=true", "--stacktrace").build();
        assertNoRecord();

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
    }

    /**
     * The sources are recorded before the compile tasks and the record is published after them. A compile
     * task that Gradle skips in between leaves the classes of the earlier sources, which must not be
     * certified for the present ones: the engine would start from classes that don't match the sources.
     */
    @Test
    void aCompilerThatDidNotRunNeverCertifiesStaleClassesForNewSources() throws IOException {
        writeSettings("skipped-compiler-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'groovy'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            if (providers.gradleProperty('skipCompile').isPresent()) {
                tasks.named('compileJava') { onlyIf { false } }
            }
            if (providers.gradleProperty('disableCompile').isPresent()) {
                tasks.named('compileJava') { enabled = false }
            }
            """);
        final Path source = writeSource("Versioned", "public static String version() { return \"A\"; }");
        final Path compiled = classOutput().resolve("example/Versioned.class");
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"),
            projectDirectory.resolve("src/main/groovy"));

        // compileGroovy has no sources here, which is no reason to withhold the record.
        final BuildResult first = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, first.task(":compileJava").getOutcome());
        assertEquals(TaskOutcome.NO_SOURCE, first.task(":compileGroovy").getOutcome());
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        final byte[] classesOfA = Files.readAllBytes(compiled);

        Files.writeString(source, Files.readString(source).replace("\"A\"", "\"B\""));
        for (final List<String> skip : List.of(
            List.of("-PskipCompile=true"),
            List.of("-PdisableCompile=true"),
            // Stored in the configuration cache and reused from it: both decide from this build's tasks.
            List.of("-PskipCompile=true", "--configuration-cache"),
            List.of("-PskipCompile=true", "--configuration-cache"))) {
            final List<String> arguments = new ArrayList<>(List.of("classes", "--info", "--stacktrace"));
            arguments.addAll(skip);
            final BuildResult skipped = ConsumerBuild.runner(projectDirectory, arguments.toArray(String[]::new)).build();

            assertEquals(TaskOutcome.SUCCESS, skipped.task(":prepareTriumphReloadProvenance").getOutcome(), skip.toString());
            assertEquals(TaskOutcome.SKIPPED, skipped.task(":compileJava").getOutcome(), skip.toString());
            assertEquals(TaskOutcome.SUCCESS, skipped.task(":classes").getOutcome(), skip.toString());
            assertArrayEquals(classesOfA, Files.readAllBytes(compiled), "the classes are still those of version A");
            assertTrue(skipped.getOutput().contains("Triumph Reload did not certify the compiled classes, because"
                + " :compileJava was skipped, because it is disabled or an onlyIf of it is false."), skipped.getOutput());
            assertNoRecord();
            assertFalse(CompilationProvenance.matches(roots, classOutput(), marker()), skip.toString());
        }
        final BuildResult reused = ConsumerBuild.runner(projectDirectory,
            "classes", "-PskipCompile=true", "--configuration-cache", "--stacktrace").build();
        assertTrue(reused.getOutput().contains("Reusing configuration cache."), reused.getOutput());
        assertNoRecord();

        // Once the compiler runs, the classes of version B are certified.
        final BuildResult compiledB = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, compiledB.task(":compileJava").getOutcome());
        assertFalse(java.util.Arrays.equals(classesOfA, Files.readAllBytes(compiled)));
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        // And they stay certified when nothing changed and the compiler is up to date.
        final BuildResult upToDate = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertEquals(TaskOutcome.UP_TO_DATE, upToDate.task(":compileJava").getOutcome());
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));

        // A compile task that is excluded from the build is not satisfied in it either.
        Files.writeString(source, Files.readString(source).replace("\"B\"", "\"C\""));
        final BuildResult excluded = ConsumerBuild.runner(projectDirectory,
            "classes", "-x", "compileGroovy", "--info", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, excluded.task(":compileJava").getOutcome());
        assertTrue(excluded.getOutput().contains("Triumph Reload did not certify the compiled classes, because this"
            + " build does not run :compileGroovy."), excluded.getOutput());
        assertNoRecord();
        // The same holds for the compiler that does have the sources.
        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        Files.writeString(source, Files.readString(source).replace("\"C\"", "\"D\""));
        ConsumerBuild.runner(projectDirectory, "classes", "-x", "compileJava", "--stacktrace").build();
        assertFalse(CompilationProvenance.matches(roots, classOutput(), marker()));

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
    }

    /**
     * In a project with only the Java plugin, compileJava is the one task that makes the build record its
     * sources. A build that excludes it records nothing, and must still remove the marker of the build
     * before it: the classes that it leaves are not those of a compiler that ran now.
     */
    @Test
    void excludingTheOnlyCompilerOfAJavaProjectRemovesThePublishedMarker() throws IOException {
        writeSettings("java-only-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            triumphReload { enabled = !providers.gradleProperty('disableReload').isPresent() }
            """);
        final Path source = writeSource("Versioned", "public static String version() { return \"A\"; }");
        final Path compiled = classOutput().resolve("example/Versioned.class");
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));

        for (final List<String> cache : List.of(
            List.<String>of(),
            // Stored in the configuration cache, and reused from it.
            List.of("--configuration-cache"),
            List.of("--configuration-cache"))) {
            final BuildResult certified = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
            assertTrue(Files.isRegularFile(marker()), "the marker is published: " + certified.getOutput());
            assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
            final byte[] classes = Files.readAllBytes(compiled);
            // What an earlier version of the plugin left in the class output.
            Files.writeString(classOutput().resolve(CompilationProvenance.FILE_NAME), Files.readString(marker()));

            final List<String> arguments = new ArrayList<>(List.of("classes", "-x", "compileJava", "--info", "--stacktrace"));
            arguments.addAll(cache);
            final BuildResult excluded = ConsumerBuild.runner(projectDirectory, arguments.toArray(String[]::new)).build();

            // Neither the compiler nor the task that records the sources is part of this build.
            assertEquals(null, excluded.task(":compileJava"), cache.toString());
            assertEquals(null, excluded.task(":prepareTriumphReloadProvenance"), cache.toString());
            assertEquals(TaskOutcome.SUCCESS, excluded.task(":classes").getOutcome(), cache.toString());
            assertArrayEquals(classes, Files.readAllBytes(compiled));
            assertTrue(excluded.getOutput().contains("Triumph Reload did not certify the compiled classes, because this"
                + " build does not run :compileJava."), excluded.getOutput());
            assertNoRecord();
        }
        final BuildResult reused = ConsumerBuild.runner(projectDirectory,
            "classes", "-x", "compileJava", "--configuration-cache", "--stacktrace").build();
        assertTrue(reused.getOutput().contains("Reusing configuration cache."), reused.getOutput());

        // The marker of an enabled build does not outlive a disabled one that runs no compiler either.
        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        ConsumerBuild.runner(projectDirectory, "classes", "-x", "compileJava", "-PdisableReload=true", "--stacktrace").build();
        assertNoRecord();

        // With the compiler, the classes of changed sources are certified again.
        Files.writeString(source, Files.readString(source).replace("\"A\"", "\"B\""));
        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
    }

    /**
     * With failOnError = false, the compilers of Gradle log a compilation error and the task succeeds.
     * In the next build, with the same broken sources, the task is even up to date. The classes are then
     * those of earlier sources, or none, and no outcome of the task tells.
     */
    @Test
    void aCompilerThatDoesNotFailOnErrorsNeverCertifiesAFailedCompilation() throws IOException {
        writeSettings("lenient-compiler-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            if (providers.gradleProperty('lenientJava').isPresent()) {
                tasks.named('compileJava') { options.failOnError = false }
            }
            if (providers.gradleProperty('lenientGroovy').isPresent()) {
                apply plugin: 'groovy'
                tasks.named('compileGroovy') { groovyOptions.failOnError = false }
            }
            """);
        final Path source = writeSource("Versioned", "public static String version() { return \"A\"; }");
        final String valid = Files.readString(source);
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        // What an earlier version of the plugin left in the class output.
        Files.writeString(classOutput().resolve(CompilationProvenance.FILE_NAME), Files.readString(marker()));

        Files.writeString(source, "package example;\npublic class Versioned { this does not compile }\n");
        final String blocked = "Triumph Reload did not certify the compiled classes, because failOnError is false for"
            + " :compileJava, so Gradle reports a failed compilation as a success.";
        for (final List<String> cache : List.of(
            List.<String>of(),
            // The task is up to date now, although its last compilation failed.
            List.<String>of(),
            // Stored in the configuration cache, and reused from it.
            List.of("--configuration-cache"),
            List.of("--configuration-cache"))) {
            final List<String> arguments = new ArrayList<>(List.of("classes", "-PlenientJava=true", "--info", "--stacktrace"));
            arguments.addAll(cache);
            // The build succeeds, which is the point: nothing but the option shows that the compilation failed.
            final BuildResult lenient = ConsumerBuild.runner(projectDirectory, arguments.toArray(String[]::new)).build();

            assertTrue(List.of(TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE).contains(lenient.task(":compileJava").getOutcome()),
                lenient.getOutput());
            assertEquals(TaskOutcome.SUCCESS, lenient.task(":classes").getOutcome());
            assertTrue(lenient.getOutput().contains(blocked), lenient.getOutput());
            assertNoRecord();
            assertFalse(CompilationProvenance.matches(roots, classOutput(), marker()), cache.toString());
        }
        final BuildResult reused = ConsumerBuild.runner(projectDirectory,
            "classes", "-PlenientJava=true", "--configuration-cache", "--stacktrace").build();
        assertTrue(reused.getOutput().contains("Reusing configuration cache."), reused.getOutput());
        assertNoRecord();

        // Without the option, the same sources fail the build, and leave no marker either.
        final BuildResult failed = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").buildAndFail();
        assertEquals(TaskOutcome.FAILED, failed.task(":compileJava").getOutcome());
        assertFalse(Files.exists(marker()));

        // Sources that compile are not certified with the option either: the task reports the same.
        Files.writeString(source, valid.replace("\"A\"", "\"B\""));
        final BuildResult compiles = ConsumerBuild.runner(projectDirectory,
            "classes", "-PlenientJava=true", "--info", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, compiles.task(":compileJava").getOutcome());
        assertTrue(compiles.getOutput().contains(blocked), compiles.getOutput());
        assertNoRecord();

        // The Groovy compiler has an option of its own, and it counts for a task without sources too.
        final BuildResult groovy = ConsumerBuild.runner(projectDirectory,
            "classes", "-PlenientGroovy=true", "--info", "--stacktrace").build();
        assertTrue(groovy.getOutput().contains("because failOnError is false for :compileGroovy, so Gradle reports a"
            + " failed compilation as a success."), groovy.getOutput());
        assertNoRecord();

        // Once every compiler fails on errors again, the classes are certified.
        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
    }

    /**
     * A build script can also set failOnError to false in an action of the compile task. The compiler
     * reads the option only then, and a build that reuses the configuration cache never looks at the
     * configuration again. The build after it finds the task up to date, and runs none of its actions.
     */
    @Test
    void aCompilerThatStopsFailingOnErrorsWhileItRunsNeverCertifiesAFailedCompilation() throws IOException {
        writeSettings("lenient-while-running-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            def lenient = providers.gradleProperty('lenient').orNull
            if (lenient != null) {
                tasks.named('compileJava') {
                    doFirst { options.failOnError = false }
                    if (lenient == 'restored') {
                        // Nothing that runs after the compiler finds the option changed then.
                        doLast { options.failOnError = true }
                    }
                }
            }
            """);
        final Path source = writeSource("Versioned", "public static String version() { return \"A\"; }");
        final String valid = Files.readString(source);
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));
        final Path strictness = strictness("compileJava");

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        assertEquals("strict", Files.readString(strictness));
        // What an earlier version of the plugin left in the class output.
        Files.writeString(classOutput().resolve(CompilationProvenance.FILE_NAME), Files.readString(marker()));

        final String whileRunning = "Triumph Reload did not certify the compiled classes, because failOnError is false"
            + " for :compileJava, so Gradle reports a failed compilation as a success.";
        final String lastCompiled = "Triumph Reload did not certify the compiled classes, because failOnError was false"
            + " when :compileJava last compiled, so Gradle reported a failed compilation as a success.";
        for (final String mode : List.of("java", "restored")) {
            final String[] cached = {"classes", "-Plenient=" + mode, "--configuration-cache", "--info", "--stacktrace"};

            // The build that stores the configuration cache entry: the task is configured to fail on errors.
            Files.writeString(source, "package example;\npublic class Versioned { " + mode + " stored does not compile }\n");
            final BuildResult stored = ConsumerBuild.runner(projectDirectory, cached).build();
            assertTrue(stored.getOutput().contains("Configuration cache entry stored."), stored.getOutput());
            assertNotCertified(stored, TaskOutcome.SUCCESS, whileRunning, roots);

            // A build that reuses the entry and compiles again: only the running task shows the option.
            Files.writeString(source, "package example;\npublic class Versioned { " + mode + " reused does not compile }\n");
            final BuildResult reused = ConsumerBuild.runner(projectDirectory, cached).build();
            assertTrue(reused.getOutput().contains("Reusing configuration cache."), reused.getOutput());
            assertNotCertified(reused, TaskOutcome.SUCCESS, whileRunning, roots);

            // The builds after it: the task is up to date and runs no action, with the cache and without.
            final BuildResult upToDate = ConsumerBuild.runner(projectDirectory, cached).build();
            assertTrue(upToDate.getOutput().contains("Reusing configuration cache."), upToDate.getOutput());
            assertNotCertified(upToDate, TaskOutcome.UP_TO_DATE, lastCompiled, roots);
            assertNotCertified(ConsumerBuild.runner(projectDirectory,
                "classes", "-Plenient=" + mode, "--info", "--stacktrace").build(), TaskOutcome.UP_TO_DATE, lastCompiled, roots);
            assertEquals("lenient", Files.readString(strictness));
        }

        // Without the action, the same sources fail the build, and leave neither a marker nor a record.
        final BuildResult failed = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").buildAndFail();
        assertEquals(TaskOutcome.FAILED, failed.task(":compileJava").getOutcome());
        assertFalse(Files.exists(marker()));
        assertFalse(Files.exists(strictness), "a compilation that failed is no evidence of a strict compiler");

        // Sources that compile are not certified with the action either, nor when the task is up to date after it.
        Files.writeString(source, valid.replace("\"A\"", "\"B\""));
        assertNotCertified(ConsumerBuild.runner(projectDirectory,
            "classes", "-Plenient=java", "--info", "--stacktrace").build(), TaskOutcome.SUCCESS, whileRunning, roots);
        assertNotCertified(ConsumerBuild.runner(projectDirectory,
            "classes", "-Plenient=java", "--info", "--stacktrace").build(), TaskOutcome.UP_TO_DATE, lastCompiled, roots);

        // Once nothing makes the compiler lenient, the task runs again, and its classes are certified.
        final BuildResult recovered = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, recovered.task(":compileJava").getOutcome());
        assertEquals("strict", Files.readString(strictness));
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        // And they stay certified when the task is up to date, with the configuration cache too.
        for (final List<String> cache : List.of(List.<String>of(), List.of("--configuration-cache"), List.of("--configuration-cache"))) {
            final List<String> arguments = new ArrayList<>(List.of("classes", "--stacktrace"));
            arguments.addAll(cache);
            final BuildResult upToDate = ConsumerBuild.runner(projectDirectory, arguments.toArray(String[]::new)).build();
            assertEquals(TaskOutcome.UP_TO_DATE, upToDate.task(":compileJava").getOutcome(), cache.toString());
            assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()), cache.toString());
        }
    }

    /**
     * The Groovy task has the option twice, and a build script can set either one while the task runs.
     */
    @Test
    void aGroovyCompilerThatStopsFailingOnErrorsWhileItRunsNeverCertifiesItsClasses() throws IOException {
        writeSettings("lenient-groovy-while-running-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'groovy'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            dependencies { implementation localGroovy() }
            triumphReload { outputDirectory = layout.buildDirectory.dir('classes/groovy/main') }
            def lenient = providers.gradleProperty('lenient').orNull
            tasks.named('compileGroovy') {
                if (lenient == 'options') {
                    doFirst { options.failOnError = false }
                }
                if (lenient == 'groovyOptions') {
                    doFirst { groovyOptions.failOnError = false }
                }
            }
            """);
        final Path source = Files.createDirectories(projectDirectory.resolve("src/main/groovy/example"))
            .resolve("Versioned.groovy");
        Files.writeString(source, "package example\nclass Versioned { static String version() { 'A' } }\n");
        final List<Path> roots = List.of(projectDirectory.resolve("src/main/java"),
            projectDirectory.resolve("src/main/resources"), projectDirectory.resolve("src/main/groovy"));
        final Path classes = projectDirectory.resolve("build/classes/groovy/main");
        final Path strictness = strictness("compileGroovy");

        final BuildResult first = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertEquals(TaskOutcome.NO_SOURCE, first.task(":compileJava").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, first.task(":compileGroovy").getOutcome());
        assertTrue(CompilationProvenance.matches(roots, classes, marker()));
        assertEquals("strict", Files.readString(strictness));
        assertFalse(Files.exists(strictness("compileJava")), "a task without sources compiled nothing");

        final String whileRunning = "Triumph Reload did not certify the compiled classes, because failOnError is false"
            + " for :compileGroovy, so Gradle reports a failed compilation as a success.";
        final String lastCompiled = "Triumph Reload did not certify the compiled classes, because failOnError was false"
            + " when :compileGroovy last compiled, so Gradle reported a failed compilation as a success.";
        int version = 0;
        for (final String option : List.of("options", "groovyOptions")) {
            final String[] cached = {"classes", "-Plenient=" + option, "--configuration-cache", "--info", "--stacktrace"};
            // Stored in the configuration cache, reused from it by a build that compiles, and then up to date.
            for (final String cacheState : List.of("Configuration cache entry stored.", "Reusing configuration cache.")) {
                // The sources compile here. The option alone withholds the certificate, as when it is configured.
                Files.writeString(source, "package example\nclass Versioned { static String version() { 'G"
                    + version++ + "' } }\n");
                final BuildResult lenient = ConsumerBuild.runner(projectDirectory, cached).build();
                assertTrue(lenient.getOutput().contains(cacheState), lenient.getOutput());
                assertEquals(TaskOutcome.SUCCESS, lenient.task(":compileGroovy").getOutcome(), lenient.getOutput());
                assertTrue(lenient.getOutput().contains(whileRunning), lenient.getOutput());
                assertFalse(Files.exists(marker()), option + " " + cacheState);
                assertFalse(CompilationProvenance.matches(roots, classes, marker()));
            }
            final BuildResult upToDate = ConsumerBuild.runner(projectDirectory, cached).build();
            assertEquals(TaskOutcome.UP_TO_DATE, upToDate.task(":compileGroovy").getOutcome(), upToDate.getOutput());
            assertTrue(upToDate.getOutput().contains(lastCompiled), upToDate.getOutput());
            assertFalse(Files.exists(marker()), option);
            assertEquals("lenient", Files.readString(strictness));
        }

        // Once nothing makes the compiler lenient, the task runs again, and its classes are certified.
        final BuildResult recovered = ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, recovered.task(":compileGroovy").getOutcome());
        assertEquals("strict", Files.readString(strictness));
        assertTrue(CompilationProvenance.matches(roots, classes, marker()));
    }

    /**
     * An action of the compile task that is the same in every build can still set failOnError to false in
     * one run and leave it alone in the next. Gradle then finds nothing changed but the sources that were
     * edited, and compiles only those: the source whose error the lenient run tolerated is not compiled
     * again, and the strict run succeeds without it. Its classes are no better than those of the lenient run.
     */
    @Test
    void anIncrementalCompilationAfterALenientOneNeverCertifiesTheClassesThatItKept() throws IOException {
        writeSettings("lenient-then-incremental-consumer", false);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            // The same action in every build, and the file is no input of the task: Gradle sees no change of it.
            def flag = layout.projectDirectory.file('lenient.flag').asFile
            tasks.named('compileJava') {
                doFirst { if (flag.exists()) { options.failOnError = false } }
            }
            """);
        final Path flag = projectDirectory.resolve("lenient.flag");
        final Path good = writeSource("Good", "public static String version() { return \"A\"; }");
        final Path broken = writeSource("Broken", "public static String version() { return \"A\"; }");
        final String validBroken = Files.readString(broken);
        final Path goodClass = classOutput().resolve("example/Good.class");
        final Path brokenClass = classOutput().resolve("example/Broken.class");
        final List<Path> roots = List.of(good.getParent().getParent(), projectDirectory.resolve("src/main/resources"));
        final Path strictness = strictness("compileJava");
        final String whileRunning = "Triumph Reload did not certify the compiled classes, because failOnError is false"
            + " for :compileJava, so Gradle reports a failed compilation as a success.";
        final String lastCompiled = "Triumph Reload did not certify the compiled classes, because failOnError was false"
            + " when :compileJava last compiled, so Gradle reported a failed compilation as a success.";
        final String[] classes = {"classes", "--info", "--stacktrace"};

        // Once with nothing compiled before the lenient run, and once with the classes of a strict compiler.
        for (final boolean compiledBefore : List.of(false, true)) {
            final String state = "compiled before: " + compiledBefore;
            if (compiledBefore) {
                assertEquals("strict", Files.readString(strictness), state);
                assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()), state);
            }
            assertEquals(compiledBefore, Files.isRegularFile(brokenClass), state);

            // The lenient run: one source does not compile, and the task succeeds.
            Files.writeString(flag, "");
            Files.writeString(broken, "package example;\npublic class Broken { " + compiledBefore + " does not compile }\n");
            assertNotCertified(ConsumerBuild.runner(projectDirectory, classes).build(), TaskOutcome.SUCCESS, whileRunning, roots);
            assertEquals("lenient", Files.readString(strictness), state);

            // The strict run: the same action, the broken source untouched, and only the other source edited.
            Files.delete(flag);
            Files.writeString(good, Files.readString(good).replace("\"A\"", "\"B\"").replace("\"C\"", "\"D\""));
            final BuildResult incremental = ConsumerBuild.runner(projectDirectory, classes).build();
            // The build succeeded with a source that does not compile, so the compiler was not given it.
            assertNotCertified(incremental, TaskOutcome.SUCCESS, lastCompiled, roots);
            assertFalse(incremental.getOutput().contains(whileRunning), incremental.getOutput());
            assertEquals("lenient", Files.readString(strictness), state);
            assertTrue(Files.isRegularFile(goodClass), state);
            // Gradle removed the class of the changed source before the lenient compiler failed on it.
            assertFalse(Files.exists(brokenClass), "the classes lack a source that the build has: " + state);
            // Nor when the task is up to date after it, with the configuration cache or without.
            assertNotCertified(ConsumerBuild.runner(projectDirectory, classes).build(), TaskOutcome.UP_TO_DATE, lastCompiled, roots);
            assertNotCertified(ConsumerBuild.runner(projectDirectory, "classes", "--configuration-cache", "--info",
                "--stacktrace").build(), TaskOutcome.UP_TO_DATE, lastCompiled, roots);

            // The source is repaired, and compiled alone. The task does not know what else the lenient run left.
            Files.writeString(broken, validBroken.replace("\"A\"", compiledBefore ? "\"E\"" : "\"C\""));
            assertNotCertified(ConsumerBuild.runner(projectDirectory, classes).build(), TaskOutcome.SUCCESS, lastCompiled, roots);
            assertEquals("lenient", Files.readString(strictness), state);

            // A strict compiler that compiles every source again makes the classes certifiable.
            final BuildResult complete = ConsumerBuild.runner(projectDirectory, "clean", "classes", "--stacktrace").build();
            assertEquals(TaskOutcome.SUCCESS, complete.task(":compileJava").getOutcome(), state);
            assertEquals("strict", Files.readString(strictness), state);
            assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()), state);
            // And an incremental compilation on top of those keeps them so.
            Files.writeString(good, Files.readString(good).replace("\"B\"", "\"C\"").replace("\"D\"", "\"A\""));
            ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
            assertEquals("strict", Files.readString(strictness), state);
            assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()), state);
        }
    }

    /**
     * Gradle takes the build cache key of a compile task before the task runs, so an action that sets
     * failOnError to false does not change it. The classes that a failed compilation left are then stored
     * under the key of a strict compiler, and a later build restores them. The record of the compiler is
     * an output of the task, so it is stored and restored with them.
     */
    @Test
    void classesRestoredFromTheBuildCacheAreCertifiedOnlyWhenAStrictCompilerProducedThem() throws IOException {
        writeSettings("build-cache-consumer", false);
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            buildCache { local { directory = file('local-build-cache') } }
            """, java.nio.file.StandardOpenOption.APPEND);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            if (providers.gradleProperty('lenient').isPresent()) {
                tasks.named('compileJava') { doFirst { options.failOnError = false } }
            }
            """);
        final Path source = writeSource("Versioned", "public static String version() { return \"A\"; }");
        final String valid = Files.readString(source);
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));
        final Path strictness = strictness("compileJava");

        // A strict compiler: its classes are certified when it ran, and when a clean build restores them.
        ConsumerBuild.runner(projectDirectory, "classes", "--build-cache", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
        final BuildResult restored = ConsumerBuild.runner(projectDirectory,
            "clean", "classes", "--build-cache", "--stacktrace").build();
        assertEquals(TaskOutcome.FROM_CACHE, restored.task(":compileJava").getOutcome());
        assertEquals("strict", Files.readString(strictness));
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));

        // A lenient compiler that failed: Gradle stores what it left, as the result of a success.
        Files.writeString(source, "package example;\npublic class Versioned { this does not compile }\n");
        final BuildResult lenient = ConsumerBuild.runner(projectDirectory,
            "classes", "-Plenient=true", "--build-cache", "--info", "--stacktrace").build();
        assertNotCertified(lenient, TaskOutcome.SUCCESS, "Triumph Reload did not certify the compiled classes, because"
            + " failOnError is false for :compileJava, so Gradle reports a failed compilation as a success.", roots);

        final BuildResult stale = ConsumerBuild.runner(projectDirectory,
            "clean", "classes", "-Plenient=true", "--build-cache", "--info", "--stacktrace").build();
        assertEquals(TaskOutcome.FROM_CACHE, stale.task(":compileJava").getOutcome(), stale.getOutput());
        assertEquals("lenient", Files.readString(strictness));
        assertTrue(stale.getOutput().contains("Triumph Reload did not certify the compiled classes, because failOnError"
            + " was false when :compileJava last compiled, so Gradle reported a failed compilation as a success."),
            stale.getOutput());
        assertFalse(Files.exists(marker()));
        assertFalse(Files.exists(snapshot()));

        // Sources that compile, and a compiler that fails on errors again.
        Files.writeString(source, valid.replace("\"A\"", "\"B\""));
        final BuildResult recovered = ConsumerBuild.runner(projectDirectory,
            "clean", "classes", "--build-cache", "--stacktrace").build();
        assertEquals(TaskOutcome.SUCCESS, recovered.task(":compileJava").getOutcome());
        assertTrue(CompilationProvenance.matches(roots, classOutput(), marker()));
    }

    /**
     * A build script can move the build directory after its plugins block applied the plugin. The tasks
     * that write the marker, bootRun that names it to the engine, and clean must then mean the same file.
     */
    @Test
    void aBuildDirectoryMovedAfterThePluginWasAppliedKeepsWriterReaderAndCleanOnOneMarker() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement { includeBuild('%s'); repositories { gradlePluginPortal(); mavenCentral() } }
            plugins { id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0' }
            includeBuild('%s')
            rootProject.name = 'moved-build-directory-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'com.triumphinteractive.reload'
                id 'org.springframework.boot' version '%s'
            }
            repositories { mavenCentral() }
            springBoot { mainClass = 'example.Application' }
            // Only now, when the plugin has long been applied.
            layout.buildDirectory = layout.projectDirectory.dir('custom-build')
            """.formatted(ConsumerBuild.frameworkVersion("springBootVersion")));
        final Path source = writeSource("Application", "public static void main(String[] args) {"
            + " System.out.println(\"TESTKIT_PROVENANCE_FILE=\" + System.getProperty(\"" + CompilationProvenance.FILE_PROPERTY
            + "\")); }");
        final List<Path> roots = List.of(source.getParent().getParent(), projectDirectory.resolve("src/main/resources"));
        final Path customMarker = projectDirectory.resolve("custom-build/tmp/triumphReload/compilation.provenance");
        final Path customClasses = projectDirectory.resolve("custom-build/classes/java/main");

        for (final String cacheState : List.of("", "Configuration cache entry stored.", "Reusing configuration cache.")) {
            final List<String> arguments = new ArrayList<>(List.of("bootRun", "--stacktrace"));
            if (!cacheState.isEmpty()) {
                arguments.add("--configuration-cache");
            }
            final String output = ConsumerBuild.runner(projectDirectory, arguments.toArray(String[]::new))
                .forwardOutput().build().getOutput();

            assertTrue(output.contains(cacheState), output);
            assertTrue(Files.isRegularFile(customMarker), "the marker is written below the moved build directory");
            final String named = output.lines().filter(line -> line.startsWith("TESTKIT_PROVENANCE_FILE="))
                .findFirst().orElseThrow().substring("TESTKIT_PROVENANCE_FILE=".length());
            // The engine reads exactly the file that the build wrote. Real paths, because the temporary
            // directory of the test can be spelled with a short Windows name.
            assertEquals(customMarker.toRealPath(), Path.of(named).toRealPath());
            assertTrue(CompilationProvenance.matches(roots, customClasses, Path.of(named)));
            assertFalse(Files.exists(projectDirectory.resolve("build")), "nothing is left in the default directory");
        }

        ConsumerBuild.runner(projectDirectory, "clean", "--stacktrace").build();
        assertFalse(Files.exists(customMarker), "clean removes the marker with the build directory");
        // Gradle may write a report of its own into the build directory once clean is done, so only
        // what the build of the application put there is asked for.
        assertFalse(Files.exists(projectDirectory.resolve("custom-build/tmp")));
        assertFalse(Files.exists(customClasses));
    }

    /** A build that succeeded, said why it certified nothing, and left no marker for the engine. */
    private void assertNotCertified(
        final BuildResult build,
        final TaskOutcome compileJava,
        final String reason,
        final List<Path> roots
    ) throws IOException {
        assertEquals(compileJava, build.task(":compileJava").getOutcome(), build.getOutput());
        assertEquals(TaskOutcome.SUCCESS, build.task(":classes").getOutcome());
        assertTrue(build.getOutput().contains(reason), build.getOutput());
        assertNoRecord();
        assertFalse(CompilationProvenance.matches(roots, classOutput(), marker()));
    }

    private Path strictness(final String compileTask) {
        return projectDirectory.resolve("build/tmp/triumphReload/" + compileTask + ".strictness");
    }

    private void assertNoRecord() throws IOException {
        assertFalse(Files.exists(marker()), "a stale marker would certify classes of other sources");
        assertFalse(Files.exists(snapshot()));
        try (var files = Files.walk(projectDirectory.resolve("build/classes"))) {
            assertEquals(List.of(), files
                .filter(path -> path.getFileName().toString().equals(CompilationProvenance.FILE_NAME)).toList());
        }
    }

    private Path marker() {
        return projectDirectory.resolve("build/tmp/triumphReload/compilation.provenance");
    }

    private Path snapshot() {
        return projectDirectory.resolve("build/tmp/triumphReload/provenance-source.snapshot");
    }

    private Path classOutput() {
        return projectDirectory.resolve("build/classes/java/main");
    }

    private Path writeSource(final String type, final String member) throws IOException {
        final Path directory = Files.createDirectories(projectDirectory.resolve("src/main/java/example"));
        return Files.writeString(directory.resolve(type + ".java"),
            "package example;\npublic class " + type + " { " + member + " }\n");
    }

    private void writeSettings(final String name, final boolean pluginPortal) throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement { includeBuild('%s'); repositories { mavenCentral()%s } }
            includeBuild('%s')
            rootProject.name = '%s'
            """.formatted(buildRoot, pluginPortal ? "; gradlePluginPortal()" : "", buildRoot, name));
    }

    private static List<String> entries(final Path archive) throws IOException {
        final List<String> entries = new ArrayList<>();
        try (JarFile jar = new JarFile(archive.toFile())) {
            jar.stream().forEach(entry -> entries.add(entry.getName()));
        }
        return entries;
    }
}
