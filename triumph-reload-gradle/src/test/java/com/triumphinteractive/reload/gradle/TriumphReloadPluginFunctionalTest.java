package com.triumphinteractive.reload.gradle;

import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

        ConsumerBuild.runner(projectDirectory, "classes", "--stacktrace").build();
        assertTrue(certified(List.of(generatedRoot), output));

        ConsumerBuild.runner(projectDirectory, "classes", "-PgeneratedValue=two", "--stacktrace").build();
        assertTrue(certified(List.of(generatedRoot), output));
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

        ConsumerBuild.runner(projectDirectory, "classes", "--build-cache", "--stacktrace").build();
        deleteTree(projectDirectory.resolve("build"));

        final var cachedBuild = ConsumerBuild.runner(projectDirectory,
            "classes", "--build-cache", "--stacktrace").build();

        assertEquals(TaskOutcome.FROM_CACHE, cachedBuild.task(":compileJava").getOutcome());
        assertEquals(TaskOutcome.FROM_CACHE, cachedBuild.task(":compileGroovy").getOutcome());
        assertTrue(certified(List.of(javaRoot, groovyRoot), projectDirectory.resolve("build/classes/java/main")));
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

        ConsumerBuild.runner(projectDirectory, "compileJava", "--configuration-cache", "--stacktrace").build();

        final Path output = projectDirectory.resolve("build/classes/java/main");
        assertFalse(Files.exists(output.resolve(CompilationProvenance.FILE_NAME)));
        assertFalse(Files.exists(marker()));
        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType { int afterDirectJavaCompile }\n");

        ConsumerBuild.runner(projectDirectory, "classes", "--configuration-cache", "--stacktrace").build();

        assertTrue(certified(List.of(javaRoot, groovyRoot), output));

        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType {\n");
        ConsumerBuild.runner(projectDirectory, "classes", "--configuration-cache", "--stacktrace").buildAndFail();
        Files.writeString(groovyRoot.resolve("example/GroovyType.groovy"),
            "package example\nclass GroovyType { int fixedAfterFailedCompile }\n");

        ConsumerBuild.runner(projectDirectory, "classes", "--configuration-cache", "--stacktrace").build();

        assertTrue(certified(List.of(javaRoot, groovyRoot), output));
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
                additionalWatchedExtensions = ['txt', '.JSON', 'sql']
            }
            if (providers.gradleProperty('invalidExtension').isPresent()) {
                triumphReload.additionalWatchedExtensions.add('kt')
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
                    System.out.println("TESTKIT_EXTENSIONS="
                        + System.getProperty("triumph.reload.additionalWatchedExtensions"));
                    System.out.println("TESTKIT_ENHANCED_FLAG_COUNT=" + inputArguments.stream()
                        .filter("-XX:+AllowEnhancedClassRedefinition"::equals).count());
                    System.out.println("TESTKIT_AGENT_COUNT=" + inputArguments.stream()
                        .filter(argument -> argument.startsWith("-javaagent:")).count());
                }
            }
            """);

        final String output = ConsumerBuild.runner(projectDirectory,
            "verifySingleAgentArtifact", "triumphReloadInfo", "--stacktrace")
            .forwardOutput().build().getOutput();

        assertTrue(output.contains("Triumph Reload configuration:"));
        assertTrue(output.contains("port: 9191"));
        assertTrue(output.contains("watched extensions: [css, ftl, "), output);
        assertTrue(output.contains(" json, map, "), output);
        assertTrue(output.contains("agent jar:"));
        assertTrue(output.contains("bootRun JVM vendor: JetBrains"), output);
        assertTrue(output.contains("bootRun JVM version: 21"), output);
        assertTrue(output.contains("bootRun JVM is JetBrains Runtime: true"), output);
        assertTrue(output.contains("enhanced class redefinition: true"), output);
        assertTrue(output.contains("Gradle daemon JVM (runs the build, not the application): "), output);
        assertFalse(output.contains("application main invoked"), "the informational task must not launch the application");

        final String runOutput = ConsumerBuild.runner(projectDirectory,
            "triumphReloadRun", "--stacktrace").forwardOutput().build().getOutput();
        assertTrue(runOutput.contains("[triumph] watching source roots with the Gradle development launcher"));
        assertTrue(runOutput.contains("application main invoked"));
        assertTrue(runOutput.contains("TESTKIT_EXTENSIONS=json,sql,txt"), runOutput);
        final String invalidOutput = ConsumerBuild.runner(projectDirectory,
            "triumphReloadRun", "-PinvalidExtension=true").buildAndFail().getOutput();
        assertTrue(invalidOutput.contains("triumphReload.additionalWatchedExtensions: Triumph Reload can't watch .kt files"),
            invalidOutput);
        assertTrue(Path.of(reported(output, "bootRun JVM: ")).startsWith(reported(runOutput, "TESTKIT_JAVA_HOME=")),
            "the info task must report the runtime that actually runs the application");
        assertTrue(runOutput.contains("TESTKIT_JAVA_VENDOR=JetBrains"), runOutput);
        assertTrue(runOutput.contains("TESTKIT_JAVA_VERSION=21"), runOutput);
        assertTrue(runOutput.contains("TESTKIT_ENHANCED_FLAG_COUNT=1"), runOutput);
        assertTrue(runOutput.contains("TESTKIT_AGENT_COUNT=1"), runOutput);
        assertFalse(runOutput.contains("-XX:HotswapAgent"), runOutput);

        final String jbr25RunOutput = ConsumerBuild.runner(projectDirectory,
            "triumphReloadRun", "-Ptriumph.reload.jbr-version=25", "--stacktrace")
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
        final String springBoot = ConsumerBuild.frameworkVersion("springBootVersion");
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
                if (providers.gradleProperty('extensionWins').isPresent()) {
                    additionalWatchedExtensions = ['sql']
                }
            }
            tasks.named('bootRun') {
                systemProperty 'triumph.reload.additionalWatchedExtensions', 'webp,.JSON'
                if (providers.gradleProperty('argumentWins').isPresent()) {
                    jvmArgs '-Dtriumph.reload.additionalWatchedExtensions=csv'
                }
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
                    System.out.println("TESTKIT_BOOT_EXTENSIONS="
                        + System.getProperty("triumph.reload.additionalWatchedExtensions"));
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

        final String bootOutput = ConsumerBuild.runner(projectDirectory,
            "bootRun", "--stacktrace").forwardOutput().build().getOutput();
        assertTrue(bootOutput.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_JAVA_VENDOR=JetBrains"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_JAVA_VERSION=21"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=1"), bootOutput);
        assertTrue(bootOutput.contains("TESTKIT_BOOT_AGENT_COUNT=1"), bootOutput);
        assertTrue(bootOutput.contains("[triumph] attached Spring reload engine"), bootOutput);
        assertFalse(bootOutput.contains("-XX:HotswapAgent"), bootOutput);
        assertTrue(Files.isDirectory(projectDirectory.resolve("build/resources/main")),
            "a resource that is added while the application runs needs an output directory on the class path");
        assertTrue(bootOutput.contains("TESTKIT_BOOT_EXTENSIONS=webp,.JSON"), bootOutput);

        for (final String cacheState : List.of("Configuration cache entry stored.", "Reusing configuration cache.")) {
            final String info = ConsumerBuild.runner(projectDirectory,
                "triumphReloadInfo", "--configuration-cache", "--stacktrace").build().getOutput();
            assertTrue(info.contains(cacheState), info);
            final String watched = reported(info, "watched extensions: ");
            assertTrue(watched.contains(" json, ") && watched.contains(" webp, "), info);
        }
        final String argumentInfo = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "bootRun", "-PargumentWins=true", "--stacktrace").build().getOutput();
        assertTrue(argumentInfo.contains("TESTKIT_BOOT_EXTENSIONS=csv"), argumentInfo);
        final String fromArgument = reported(argumentInfo, "watched extensions: ");
        assertTrue(fromArgument.contains(" csv, ") || fromArgument.startsWith("[csv, "), argumentInfo);
        assertFalse(fromArgument.contains("webp"), argumentInfo);
        final String extensionInfo = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "bootRun", "-PextensionWins=true", "-PargumentWins=true", "--stacktrace").build().getOutput();
        assertTrue(extensionInfo.contains("TESTKIT_BOOT_EXTENSIONS=sql"), extensionInfo);
        final String watched = reported(extensionInfo, "watched extensions: ");
        assertTrue(watched.contains(" sql, ") && !watched.contains("webp"), extensionInfo);

        final String jbr25 = ConsumerBuild.runner(projectDirectory,
            "bootRun", "-Ptriumph.reload.jbr-version=25", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(jbr25.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_JAVA_VENDOR=JetBrains"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_JAVA_VERSION=25"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=1"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_AGENT_COUNT=1"), jbr25);
        assertTrue(jbr25.contains("[triumph] attached Spring reload engine"), jbr25);

        final String disabled = ConsumerBuild.runner(projectDirectory,
            "bootRun", "-PdisableReload=true", "-Ptriumph.reload.jbr-version=99", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(disabled.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), disabled);
        assertTrue(disabled.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=0"), disabled);
        assertTrue(disabled.contains("TESTKIT_BOOT_AGENT_COUNT=0"), disabled);
        assertFalse(disabled.contains("[triumph] attached Spring reload engine"), disabled);

        final String guardFailure = ConsumerBuild.runner(projectDirectory,
            "bootRun", "-PstripReloadArguments=true", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(guardFailure.contains("requires -XX:+AllowEnhancedClassRedefinition"), guardFailure);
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

        final String firstOutput = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "--configuration-cache", "--stacktrace").build().getOutput();
        final String secondOutput = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "--configuration-cache", "--stacktrace").build().getOutput();

        assertTrue(firstOutput.contains("Configuration cache entry stored."));
        assertTrue(secondOutput.contains("Reusing configuration cache."));
        assertTrue(secondOutput.contains("main class: <not configured>"));
        assertTrue(firstOutput.contains("bootRun JVM: "), firstOutput);
        assertEquals(reported(firstOutput, "bootRun JVM: "), reported(secondOutput, "bootRun JVM: "));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void settingsRepositoriesResolveTheRuntimeWhenProjectRepositoriesAreForbidden(final boolean enabled)
        throws IOException {
        writeSettingsRepositoryConsumer("mavenCentral()", enabled);

        final String output = ConsumerBuild.runner(projectDirectory,
            "resolveTriumphRuntime", "triumphReloadInfo", "--stacktrace").build().getOutput();

        assertTrue(output.contains("triumph-reload-spring") || output.contains("triumph-reload-engine"), output);
        assertEquals(enabled, output.contains("Triumph Reload configuration"), output);
    }

    @Test
    void missingRepositoriesReportTheRealResolutionFailure() throws IOException {
        writeSettingsRepositoryConsumer("", true);

        final String output = ConsumerBuild.runner(projectDirectory,
            "resolveTriumphRuntime").buildAndFail().getOutput();

        assertTrue(output.contains("because no repositories are defined"), output);
        assertFalse(output.contains("Add `repositories"), output);
    }

    @Test
    void infoTaskReportsAnUnresolvedBootRunRuntimeWithoutFailing() throws IOException {
        writeSettingsRepositoryConsumer("mavenCentral()", true);
        Files.writeString(projectDirectory.resolve("gradle.properties"), """
            org.gradle.java.installations.auto-detect=false
            org.gradle.java.installations.auto-download=false
            """);
        Files.writeString(projectDirectory.resolve("build.gradle"), """

            triumphReload.jbrVersion = JavaLanguageVersion.of(25)
            """, java.nio.file.StandardOpenOption.APPEND);

        final String output = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "--stacktrace").build().getOutput();

        assertTrue(output.contains("bootRun JVM: not resolved: "), output);
        assertTrue(output.contains("enhanced class redefinition: unknown"), output);
        assertTrue(output.contains("Gradle daemon JVM (runs the build, not the application): "), output);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void infoTaskReportsTheFinalBootRunLauncher(final boolean realizeTasksEarly) throws IOException {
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
            rootProject.name = 'boot-run-launcher-override'
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'com.triumphinteractive.reload'
                id 'org.springframework.boot' version '%s' apply false
            }
            if (%s) {
                tasks.configureEach { }
                tasks.getByName('triumphReloadInfo')
            }
            apply plugin: 'org.springframework.boot'
            repositories {
                mavenCentral()
            }
            if (providers.gradleProperty('overrideLauncher').isPresent()) {
                gradle.projectsEvaluated {
                    tasks.named('bootRun', JavaExec) {
                        javaLauncher = javaToolchains.launcherFor {
                            languageVersion = JavaLanguageVersion.of(25)
                            vendor = JvmVendorSpec.JETBRAINS
                        }
                    }
                }
            }
            """.formatted(ConsumerBuild.frameworkVersion("springBootVersion"), realizeTasksEarly));
        final Path sourceDirectory = Files.createDirectories(projectDirectory.resolve("src/main/java/example"));
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            public class Application {
                public static void main(String[] args) {
                    System.out.println("TESTKIT_BOOT_JAVA_HOME=" + System.getProperty("java.home"));
                }
            }
            """);

        final String pluginLauncher = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "--stacktrace").build().getOutput();
        assertTrue(pluginLauncher.contains("bootRun JVM version: 21"), pluginLauncher);

        final String stored = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "-PoverrideLauncher=true", "--configuration-cache", "--stacktrace")
            .build().getOutput();
        final String reused = ConsumerBuild.runner(projectDirectory,
            "triumphReloadInfo", "-PoverrideLauncher=true", "--configuration-cache", "--stacktrace")
            .build().getOutput();
        assertTrue(reused.contains("Reusing configuration cache."), reused);
        for (final String output : List.of(stored, reused)) {
            assertTrue(output.contains("bootRun JVM version: 25"), output);
            assertTrue(output.contains("enhanced class redefinition: true"), output);
        }

        final String run = ConsumerBuild.runner(projectDirectory,
            "bootRun", "-PoverrideLauncher=true", "--stacktrace").build().getOutput();
        assertTrue(Path.of(reported(stored, "bootRun JVM: ")).startsWith(reported(run, "TESTKIT_BOOT_JAVA_HOME=")),
            "the info task must report the runtime that actually runs bootRun");
    }

    /** The record of the compilation, which the plugin keeps outside the class output. */
    private Path marker() {
        return projectDirectory.resolve("build/tmp/triumphReload/compilation.provenance");
    }

    private boolean certified(final List<Path> sourceRoots, final Path output) throws IOException {
        try (var classOutputs = Files.walk(projectDirectory.resolve("build/classes"))) {
            assertEquals(List.of(), classOutputs
                .filter(path -> path.getFileName().toString().equals(CompilationProvenance.FILE_NAME)).toList(),
                "the class output must hold nothing but what the compiler wrote");
        }
        return CompilationProvenance.matches(sourceRoots, output, marker());
    }

    private static String reported(final String output, final String label) {
        return output.lines().map(String::strip).filter(line -> line.startsWith(label)).findFirst().orElseThrow()
            .substring(label.length());
    }

    private void writeSettingsRepositoryConsumer(final String repositories, final boolean enabled)
        throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { %s }
            }
            includeBuild('%s')
            rootProject.name = 'settings-repositories-consumer'
            """.formatted(buildRoot, repositories, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload'
            }
            triumphReload {
                enabled = %s
            }
            tasks.register('resolveTriumphRuntime') {
                doLast {
                    configurations.triumphReloadRuntimeClasspath.files.each { println it.name }
                }
            }
            """.formatted(enabled));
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

    private static void deleteTree(final Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
