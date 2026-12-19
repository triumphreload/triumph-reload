package com.triumphinteractive.reload.gradle;

import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import com.triumphinteractive.reload.engine.CompilationProvenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TriumphReloadPluginFunctionalTest {
    @TempDir
    Path projectDirectory;

    @Test
    void capturesGeneratedSourcesAfterTheirProducerOnCleanAndRegeneratedBuilds() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement { includeBuild('%s'); repositories { mavenCentral(); gradlePluginPortal() } }
            includeBuild('%s')
            rootProject.name = 'generated-provenance-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            import org.gradle.api.file.DirectoryProperty
            import org.gradle.api.provider.Property
            import org.gradle.api.tasks.Input
            import org.gradle.api.tasks.OutputDirectory
            import org.gradle.api.tasks.TaskAction

            plugins { id 'java'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }

            abstract class GenerateJavaSource extends DefaultTask {
                @Input abstract Property<String> getValue()
                @OutputDirectory abstract DirectoryProperty getOutputDirectory()

                @TaskAction
                void generate() {
                    def source = outputDirectory.file('example/GeneratedType.java').get().asFile
                    source.parentFile.mkdirs()
                    source.setText('package example; public class GeneratedType { public String value() { return "'
                        + value.get() + '"; } }\\n', 'UTF-8')
                }
            }

            def generateJava = tasks.register('generateJava', GenerateJavaSource) {
                value = providers.gradleProperty('generatedValue').orElse('one')
                outputDirectory = layout.buildDirectory.dir('generated/sources/main/java')
                shouldRunAfter(tasks.named('prepareTriumphReloadProvenance'))
            }
            sourceSets.main.java.srcDir(generateJava.flatMap { it.outputDirectory })
            """);
        final Path generatedRoot = projectDirectory.resolve("build/generated/sources/main/java");
        final Path output = projectDirectory.resolve("build/classes/java/main");

        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(List.of(generatedRoot), output));

        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "-PgeneratedValue=two", "--stacktrace").build();
        assertTrue(CompilationProvenance.matches(List.of(generatedRoot), output));
    }

    @Test
    void publishesCompilationProvenanceWhenCompilerOutputsAreRestoredFromCache() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement { includeBuild('%s'); repositories { mavenCentral(); gradlePluginPortal() } }
            includeBuild('%s')
            buildCache { local { directory = file('local-build-cache') } }
            rootProject.name = 'cached-provenance-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'groovy'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            dependencies { implementation 'org.apache.groovy:groovy:4.0.32' }
            """);
        final Path javaRoot = projectDirectory.resolve("src/main/java");
        final Path groovyRoot = projectDirectory.resolve("src/main/groovy");
        Files.createDirectories(javaRoot.resolve("example"));
        Files.createDirectories(groovyRoot.resolve("example"));
        Files.writeString(javaRoot.resolve("example/JavaType.java"),
            "package example; public class JavaType {}\n");
        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType {}\n");

        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "--build-cache", "--stacktrace").build();
        deleteTree(projectDirectory.resolve("build"));

        final var cachedBuild = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "--build-cache", "--stacktrace").build();

        assertEquals(TaskOutcome.FROM_CACHE, cachedBuild.task(":compileJava").getOutcome());
        assertEquals(TaskOutcome.FROM_CACHE, cachedBuild.task(":compileGroovy").getOutcome());
        assertTrue(CompilationProvenance.matches(
            List.of(javaRoot, groovyRoot), projectDirectory.resolve("build/classes/java/main")));
    }

    @Test
    void directCompileJavaCannotCertifyUncompiledGroovySourceButClassesCan() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement { includeBuild('%s'); repositories { mavenCentral(); gradlePluginPortal() } }
            includeBuild('%s')
            rootProject.name = 'provenance-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins { id 'groovy'; id 'com.triumphinteractive.reload' }
            repositories { mavenCentral() }
            dependencies { implementation 'org.apache.groovy:groovy:4.0.32' }
            """);
        final Path javaRoot = projectDirectory.resolve("src/main/java");
        final Path groovyRoot = projectDirectory.resolve("src/main/groovy");
        Files.createDirectories(javaRoot.resolve("example"));
        Files.createDirectories(groovyRoot.resolve("example"));
        Files.writeString(javaRoot.resolve("example/JavaType.java"),
            "package example; public class JavaType {}\n");
        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType {}\n");

        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("compileJava", "--configuration-cache", "--stacktrace").build();

        final Path output = projectDirectory.resolve("build/classes/java/main");
        assertFalse(Files.exists(output.resolve(CompilationProvenance.FILE_NAME)));
        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType { int afterDirectJavaCompile }\n");

        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "--configuration-cache", "--stacktrace").build();

        assertTrue(CompilationProvenance.matches(List.of(javaRoot, groovyRoot), output));

        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType {\n");
        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "--configuration-cache", "--stacktrace").buildAndFail();
        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType { int fixedAfterFailedCompile }\n");

        GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("classes", "--configuration-cache", "--stacktrace").build();

        assertTrue(CompilationProvenance.matches(List.of(javaRoot, groovyRoot), output));
    }

    @Test
    void infoTaskPrintsResolvedConfiguration() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
                repositories {
                    gradlePluginPortal()
                    mavenCentral()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            includeBuild('%s')
            rootProject.name = 'functional-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload'
            }
            repositories {
                mavenCentral()
            }
            triumphReload {
                mainClass = 'example.Application'
                port = 9191
            }
            tasks.register('verifySingleAgentArtifact') {
                doLast {
                    assert configurations.triumphReloadAgentClasspath.files.size() == 1
                }
            }
            """);
        final Path sourceDirectory = projectDirectory.resolve("src/main/java/example");
        Files.createDirectories(sourceDirectory);
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            /** Verifies that the Gradle launcher invokes the configured application main class. */
            public final class Application {
                public static void main(String[] args) {
                    System.out.println("application main invoked");
                    final var inputArguments = java.lang.management.ManagementFactory.getRuntimeMXBean()
                        .getInputArguments();
                    System.out.println("TESTKIT_JAVA_HOME=" + System.getProperty("java.home"));
                    System.out.println("TESTKIT_JAVA_VENDOR=" + System.getProperty("java.vendor"));
                    System.out.println("TESTKIT_JAVA_VERSION=" + Runtime.version().feature());
                    System.out.println("TESTKIT_ENHANCED_FLAG_COUNT=" + inputArguments.stream()
                        .filter("-XX:+AllowEnhancedClassRedefinition"::equals).count());
                    System.out.println("TESTKIT_AGENT_COUNT=" + inputArguments.stream()
                        .filter(argument -> argument.startsWith("-javaagent:")).count());
                }
            }
            """);

        final String output = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("verifySingleAgentArtifact", "triumphReloadInfo", "--stacktrace")
            .forwardOutput().build().getOutput();

        assertTrue(output.contains("Triumph Reload configuration:"));
        assertTrue(output.contains("port: 9191"));
        assertTrue(output.contains("agent jar:"));
        assertTrue(output.contains("enhanced class redefinition:"));
        assertFalse(output.contains("application main invoked"), "the informational task must not launch the application");

        final String runOutput = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("triumphReloadRun", "--stacktrace").forwardOutput().build().getOutput();
        assertTrue(runOutput.contains("[triumph] watching source roots with the Gradle development launcher"));
        assertTrue(runOutput.contains("application main invoked"));
        assertTrue(runOutput.contains("TESTKIT_JAVA_VENDOR=JetBrains"), runOutput);
        assertTrue(runOutput.contains("TESTKIT_JAVA_VERSION=21"), runOutput);
        assertTrue(runOutput.contains("TESTKIT_ENHANCED_FLAG_COUNT=1"), runOutput);
        assertTrue(runOutput.contains("TESTKIT_AGENT_COUNT=1"), runOutput);
        assertFalse(runOutput.contains("-XX:HotswapAgent"), runOutput);

        final String jbr25RunOutput = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("triumphReloadRun", "-Ptriumph.reload.jbr-version=25", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(jbr25RunOutput.contains("TESTKIT_JAVA_VENDOR=JetBrains"), jbr25RunOutput);
        assertTrue(jbr25RunOutput.contains("TESTKIT_JAVA_VERSION=25"), jbr25RunOutput);
        assertTrue(jbr25RunOutput.contains("TESTKIT_ENHANCED_FLAG_COUNT=1"), jbr25RunOutput);
        assertTrue(jbr25RunOutput.contains("TESTKIT_AGENT_COUNT=1"), jbr25RunOutput);
    }

    @Test
    void bootRunUsesProvisionedJbrAndPreservesSpringBootMainWhenTriumphIsAppliedFirst() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        final String springBoot = property("springBootVersion");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
                repositories {
                    gradlePluginPortal()
                    mavenCentral()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            includeBuild('%s')
            rootProject.name = 'boot-run-jbr-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'com.triumphinteractive.reload'
                id 'org.springframework.boot' version '%s'
            }
            repositories {
                mavenCentral()
            }
            dependencies {
                implementation platform('org.springframework.boot:spring-boot-dependencies:%s')
                implementation 'org.springframework.boot:spring-boot-starter'
            }
            triumphReload {
                enabled = !providers.gradleProperty('disableReload').isPresent()
            }
            if (providers.gradleProperty('stripReloadArguments').isPresent()) {
                gradle.projectsEvaluated {
                    tasks.named('bootRun', JavaExec).get().jvmArgumentProviders.clear()
                }
            }
            """.formatted(springBoot, springBoot));
        final Path sourceDirectory = projectDirectory.resolve("src/main/java/example");
        Files.createDirectories(sourceDirectory);
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            import java.lang.management.ManagementFactory;
            import org.springframework.boot.SpringApplication;
            import org.springframework.boot.autoconfigure.SpringBootApplication;
            @SpringBootApplication
            public class Application {
                public static void main(String[] args) {
                    final var inputArguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
                    System.out.println("TESTKIT_BOOT_MAIN_INVOKED=example.Application");
                    System.out.println("TESTKIT_BOOT_JAVA_HOME=" + System.getProperty("java.home"));
                    System.out.println("TESTKIT_BOOT_JAVA_VENDOR=" + System.getProperty("java.vendor"));
                    System.out.println("TESTKIT_BOOT_JAVA_VERSION=" + Runtime.version().feature());
                    System.out.println("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=" + inputArguments.stream()
                        .filter("-XX:+AllowEnhancedClassRedefinition"::equals).count());
                    System.out.println("TESTKIT_BOOT_AGENT_COUNT=" + inputArguments.stream()
                        .filter(argument -> argument.startsWith("-javaagent:")).count());
                    final var context = SpringApplication.run(Application.class, args);
                    context.close();
                }
            }
            """);

        final String bootOutput = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("bootRun", "--stacktrace").forwardOutput().build().getOutput();
        assertTrue(bootOutput.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_JAVA_VENDOR=JetBrains"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_JAVA_VERSION=21"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=1"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_AGENT_COUNT=1"), bootOutput);
        assertTrue(bootOutput.contains("[triumph] attached Spring reload engine"), bootOutput);
        assertFalse(bootOutput.contains("-XX:HotswapAgent"), bootOutput);

        final String jbr25 = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("bootRun", "-Ptriumph.reload.jbr-version=25", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(jbr25.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_JAVA_VENDOR=JetBrains"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_JAVA_VERSION=25"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=1"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_AGENT_COUNT=1"), jbr25);
        assertTrue(jbr25.contains("[triumph] attached Spring reload engine"), jbr25);

        final String disabled = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("bootRun", "-PdisableReload=true", "-Ptriumph.reload.jbr-version=99", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(disabled.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), disabled);
        assertTrue(disabled.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=0"), disabled);
        assertTrue(disabled.contains("TESTKIT_BOOT_AGENT_COUNT=0"), disabled);
        assertFalse(disabled.contains("[triumph] attached Spring reload engine"), disabled);

        final String guardFailure = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("bootRun", "-PstripReloadArguments=true", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(guardFailure.contains("requires exactly one -XX:+AllowEnhancedClassRedefinition"), guardFailure);
        assertFalse(guardFailure.contains("TESTKIT_BOOT_MAIN_INVOKED"), guardFailure);
    }

    @Test
    void infoTaskSupportsAnUnsetMainClassWithConfigurationCache() throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
            }
            includeBuild('%s')
            rootProject.name = 'java-only-consumer'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'com.triumphinteractive.reload'
            }
            repositories {
                mavenCentral()
            }
            """);

        final String firstOutput = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("triumphReloadInfo", "--configuration-cache", "--stacktrace").build().getOutput();
        final String secondOutput = GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments("triumphReloadInfo", "--configuration-cache", "--stacktrace").build().getOutput();

        assertTrue(firstOutput.contains("Configuration cache entry stored."));
        assertTrue(secondOutput.contains("Reusing configuration cache."));
        assertTrue(secondOutput.contains("main class: <not configured>"));
    }

    @Test
    void reloadsALoadedClassBodyInThePluginOwnedProcess() throws Exception {
        final Path buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent();

        final ReloadLifecycleFixture.Observation observation = ReloadLifecycleFixture.run(projectDirectory, buildRoot);

        assertTrue(observation.pid() > 0L);
        assertTrue(observation.tierOneApplied());
        assertTrue(observation.sourceRestored());
        assertTrue(observation.processCleanedUp());

        System.out.printf("[triumph-test] pid=%d watcher=true behavior=before->after tier=IN_PLACE applied=true "
            + "source-restored=true process-cleanup=true%n", observation.pid());
    }

    @Test
    void forcedLifecycleFailureRestoresSourceAndCleansPluginProcesses() throws Exception {
        final Path buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent();

        final ReloadLifecycleFixture.Observation observation =
            ReloadLifecycleFixture.runWithForcedFailure(projectDirectory, buildRoot);

        assertFalse(observation.tierOneApplied());
        assertTrue(observation.sourceRestored());
        assertTrue(observation.processCleanedUp());
        assertFalse(ProcessHandle.of(observation.pid()).map(ProcessHandle::isAlive).orElse(false));
        assertFalse(Files.exists(projectDirectory.resolve(".gradle")));
    }

    @Test
    void mavenLocalConsumerReloadsALoadedClassBody() throws Exception {
        final Path buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent();
        final String repo = System.getProperty("triumph.testMavenRepo");
        assertNotNull(repo);
        final Path isolated = Path.of(repo).toAbsolutePath().normalize();
        final Path userMaven = Path.of(System.getProperty("user.home"), ".m2").toAbsolutePath().normalize();
        assertFalse(isolated.startsWith(userMaven), isolated.toString());

        final ReloadLifecycleFixture.Observation observation =
            ReloadLifecycleFixture.runFromMavenLocal(projectDirectory, buildRoot, isolated);

        assertTrue(observation.pid() > 0L);
        assertTrue(observation.tierOneApplied());
        assertTrue(observation.sourceRestored());
        assertTrue(observation.processCleanedUp());
        System.out.printf("[triumph-test] maven-local pid=%d watcher=true behavior=before->after "
            + "tier=IN_PLACE applied=true source-restored=true process-cleanup=true%n", observation.pid());

    }

    private static String property(final String name) throws IOException {
        final Path properties = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize()
            .getParent().resolve("gradle.properties");
        for (final String line : Files.readAllLines(properties)) {
            if (line.startsWith(name + "=")) {
                return line.substring(name.length() + 1).trim();
            }
        }
        throw new IOException("gradle.properties does not declare " + name + ".");
    }

    private static void deleteTree(final Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
