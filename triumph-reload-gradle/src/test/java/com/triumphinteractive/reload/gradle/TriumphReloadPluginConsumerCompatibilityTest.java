package com.triumphinteractive.reload.gradle;

import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TriumphReloadPluginConsumerCompatibilityTest {
    @TempDir
    Path projectDirectory;

    @Test
    void publishedAgentIsASingleArtifactWithoutAsmOrTransitiveDependencies() throws IOException {
        final Path jar = publishedJar(isolatedMavenRepo(), "triumph-reload-agent", publishedVersion());
        try (var archive = new java.util.jar.JarFile(jar.toFile())) {
            assertTrue(archive.getEntry("com/triumphinteractive/reload/agent/TriumphAgent.class") != null);
            assertFalse(archive.stream().anyMatch(entry -> entry.getName().contains("/shaded/asm/")));
            assertFalse(archive.stream().anyMatch(entry -> entry.getName().startsWith("org/objectweb/asm/")));
        }
        try (var files = Files.list(jar.getParent())) {
            for (final Path metadata : files.filter(path -> path.toString().endsWith(".pom")
                || path.toString().endsWith(".module")).toList()) {
                assertFalse(Files.readString(metadata).contains("org.ow2.asm"), metadata.toString());
            }
        }
    }

    @Test
    void includedBuildConsumerResolvesAgentAndEngineArtifacts() throws IOException {
        writeConsumer("consumer-compatible");

        final String runtime = ConsumerBuild.runner(projectDirectory,
            "dependencies", "--configuration", "triumphReloadRuntimeClasspath", "--stacktrace")
            .forwardOutput().build().getOutput();
        final String agent = ConsumerBuild.runner(projectDirectory,
            "dependencies", "--configuration", "triumphReloadAgentClasspath", "--stacktrace")
            .forwardOutput().build().getOutput();

        assertTrue(runtime.contains("triumph-reload-engine"), runtime);
        assertTrue(agent.contains("triumph-reload-agent"), agent);
        assertFalse(runtime.toLowerCase().contains("unresolved"), runtime);
        assertFalse(agent.toLowerCase().contains("unresolved"), agent);
    }

    @Test
    void includedTriumphBuildResolvesTheFrameworkVersionsOfThisBuild() throws IOException {
        writeConsumer("consumer-framework-versions");

        assertIncludedBuildResolves("triumph-reload-spring", "runtimeClasspath",
            "org.springframework.boot", "springBootVersion");
        assertIncludedBuildResolves("triumph-reload-grails", "runtimeClasspath", "org.apache.grails", "grailsVersion");
        assertIncludedBuildResolves("triumph-reload-engine", "testRuntimeClasspath",
            "org.apache.groovy", "groovyVersion");
    }

    private void assertIncludedBuildResolves(final String module, final String configuration, final String group,
                                             final String property) {
        // Gradle names an included build after its directory, which can differ from the root project name.
        final String includedBuild = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .getFileName().toString();
        ConsumerBuild.assertResolves(ConsumerBuild.runner(projectDirectory,
            ":" + includedBuild + ":" + module + ":dependencies", "--configuration", configuration, "--stacktrace")
            .build().getOutput(), group, property);
    }

    @Test
    void includedBuildConsumerPrintsInfoWithoutLaunchingTheApplication() throws IOException {
        writeConsumer("consumer-info");

        final String output = ConsumerBuild.runner(projectDirectory, "triumphReloadInfo", "--stacktrace")
            .forwardOutput().build().getOutput();

        assertTrue(output.contains("Triumph Reload configuration:"));
        assertTrue(output.contains("agent jar:"));
        assertFalse(output.contains("application main invoked"));
    }

    @Test
    void mavenLocalConsumerResolvesPublishedAgentAndEngineCoordinates() throws IOException {
        writeMavenLocalConsumer("consumer-maven-local");

        mavenLocalRunner("assertTriumphMavenLocalCoordinates", "--stacktrace").build();
        final String output = mavenLocalRunner("triumphReloadInfo", "--stacktrace").build().getOutput();

        assertTrue(output.contains("Triumph Reload configuration:"));
        assertTrue(output.contains("agent jar:"));
        assertFalse(output.contains("application main invoked"));
    }

    @Test
    void mavenLocalConsumerLaunchesWithPublishedAgentAttached() throws IOException {
        writeMavenLocalRunConsumer("consumer-maven-local-run");

        final String output = mavenLocalRunner("triumphReloadRun", "--stacktrace").build().getOutput();

        assertTrue(output.contains("[triumph] watching source roots with the Gradle development launcher"), output);
        assertTrue(output.contains("application main invoked"), output);
        assertTrue(output.contains("TESTKIT_JAVAAGENT_ARGUMENT=-javaagent:"), output);
        assertTrue(output.contains("triumph-reload-agent"), output);
        assertFalse(output.toLowerCase().contains("unresolved"), output);
    }

    @Test
    void mavenLocalConsumerRejectsMismatchedAgentVersion() throws IOException {
        writeMavenLocalMixedVersionConsumer("consumer-maven-local-mixed");
        assertMixedVersionRejected();
    }

    @Test
    void mavenLocalConsumerRejectsMismatchedAgentConstraint() throws IOException {
        writeMavenLocalMixedConstraintConsumer("consumer-maven-local-mixed-constraint");
        assertMixedVersionRejected();
    }

    private void assertMixedVersionRejected() throws IOException {
        final String output = mavenLocalRunner("triumphReloadInfo", "--stacktrace").buildAndFail().getOutput();

        assertTrue(output.contains("Triumph Reload mixed-version is rejected"), output);
        assertTrue(output.contains("Plugin Implementation-Version is " + publishedVersion()), output);
        assertTrue(output.contains("com.triumphinteractive.reload:triumph-reload-agent:0.0.0-mismatch"), output);
        assertFalse(output.contains("application main invoked"), output);
    }

    @Test
    void mavenLocalRepositoryContainsPublishedSpringAndGrailsAdapters() throws IOException {
        final Path repo = isolatedMavenRepo();
        final String version = publishedVersion();
        final Path legacyGroup = repo.resolve("org/triumphreload");
        assertFalse(Files.exists(legacyGroup), legacyGroup.toString());
        assertTrue(Files.exists(publishedJar(repo, "triumph-reload-spring", version)),
            publishedJar(repo, "triumph-reload-spring", version).toString());
        assertTrue(Files.exists(publishedJar(repo, "triumph-reload-grails", version)),
            publishedJar(repo, "triumph-reload-grails", version).toString());
        assertTrue(Files.exists(publishedJar(repo, "triumph-reload-browser", version)),
            publishedJar(repo, "triumph-reload-browser", version).toString());
    }

    @Test
    void mavenLocalSpringConsumerResolvesPublishedAdapterAndAutoAttaches() throws IOException {
        writeMavenLocalSpringConsumer("consumer-maven-local-spring");

        final String runtime = mavenLocalRunner(
            "dependencies", "--configuration", "triumphReloadRuntimeClasspath", "--stacktrace")
            .build().getOutput();
        assertTrue(runtime.contains("triumph-reload-spring"), runtime);
        ConsumerBuild.assertResolves(runtime, "org.springframework.boot", "springBootVersion");
        assertFalse(runtime.toLowerCase().contains("unresolved"), runtime);

        final String info = mavenLocalRunner("triumphReloadInfo", "--stacktrace").build().getOutput();
        assertTrue(info.contains("framework: spring"), info);
        assertTrue(info.contains("attach: auto"), info);

        final String launched = mavenLocalRunner("triumphReloadRun", "--stacktrace").build().getOutput();
        assertTrue(launched.contains("[triumph] deferring engine start until the application context is ready"), launched);
        assertTrue(launched.contains("[triumph] attached Spring reload engine"), launched);
        assertTrue(launched.contains("application main invoked"), launched);
        assertFalse(launched.contains("[triumph] watching source roots with the Gradle development launcher")
            && launched.indexOf("[triumph] watching source roots with the Gradle development launcher")
            != launched.lastIndexOf("[triumph] watching source roots with the Gradle development launcher"),
            launched);

        final String bootRun = mavenLocalRunner("bootRun", "--stacktrace").build().getOutput();
        assertTrue(bootRun.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), bootRun);
        assertTrue(bootRun.contains("TESTKIT_BOOT_JAVA_VENDOR=JetBrains"), bootRun);
        assertTrue(bootRun.contains("TESTKIT_BOOT_JAVA_VERSION=21"), bootRun);
        assertTrue(bootRun.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=1"), bootRun);
        assertTrue(bootRun.contains("TESTKIT_BOOT_AGENT_COUNT=1"), bootRun);
        assertTrue(bootRun.contains("[triumph] attached Spring reload engine"), bootRun);

        final String jbr25 = mavenLocalRunner("bootRun", "-Ptriumph.reload.jbr-version=25", "--stacktrace")
            .build().getOutput();
        assertTrue(jbr25.contains("TESTKIT_BOOT_MAIN_INVOKED=example.Application"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_JAVA_VENDOR=JetBrains"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_JAVA_VERSION=25"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=1"), jbr25);
        assertTrue(jbr25.contains("TESTKIT_BOOT_AGENT_COUNT=1"), jbr25);
        assertTrue(jbr25.contains("[triumph] attached Spring reload engine"), jbr25);
    }

    @Test
    void includedBuildSpringConsumerResolvesAdapterAndAutoAttaches() throws IOException {
        writeSpringConsumer("consumer-spring-auto-attach");

        final String runtime = ConsumerBuild.runner(projectDirectory,
            "dependencies", "--configuration", "triumphReloadRuntimeClasspath", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(runtime.contains("triumph-reload-spring"), runtime);
        ConsumerBuild.assertResolves(runtime, "org.springframework.boot", "springBootVersion");
        assertFalse(runtime.toLowerCase().contains("unresolved"), runtime);

        final String info = ConsumerBuild.runner(projectDirectory, "triumphReloadInfo", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(info.contains("framework: spring"), info);
        assertTrue(info.contains("attach: auto"), info);

        final String launched = ConsumerBuild.runner(projectDirectory, "triumphReloadRun", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(launched.contains("[triumph] deferring engine start until the application context is ready"), launched);
        assertTrue(launched.contains("[triumph] attached Spring reload engine"), launched);
        assertTrue(launched.contains("application main invoked"), launched);
        assertFalse(launched.contains("[triumph] watching source roots with the Gradle development launcher")
            && launched.indexOf("[triumph] watching source roots with the Gradle development launcher")
            != launched.lastIndexOf("[triumph] watching source roots with the Gradle development launcher"),
            launched);
    }

    @Test
    void includedBuildGrailsConsumerResolvesAdapterAndConfiguresAutoAttach() throws IOException {
        writeGrailsConsumer("consumer-grails-auto-attach", "org.apache.grails.gradle.grails-app");

        final String runtime = ConsumerBuild.runner(projectDirectory,
            "dependencies", "--configuration", "triumphReloadRuntimeClasspath", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(runtime.contains("triumph-reload-grails"), runtime);
        ConsumerBuild.assertResolves(runtime, "org.apache.grails", "grailsVersion");
        assertFalse(runtime.toLowerCase().contains("unresolved"), runtime);

        final String info = ConsumerBuild.runner(projectDirectory, "triumphReloadInfo", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(info.contains("framework: grails"), info);
        assertTrue(info.contains("attach: auto"), info);
        assertTrue(info.contains("grails-app"), info);
        assertFalse(info.contains("application main invoked"), info);
    }

    @Test
    void includedBuildGrailsWebConsumerResolvesAdapterAndConfiguresAutoAttach() throws IOException {
        writeGrailsConsumer("consumer-grails-web-auto-attach", "org.apache.grails.gradle.grails-web");

        final String runtime = ConsumerBuild.runner(projectDirectory,
            "dependencies", "--configuration", "triumphReloadRuntimeClasspath", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(runtime.contains("triumph-reload-grails"), runtime);
        ConsumerBuild.assertResolves(runtime, "org.apache.grails", "grailsVersion");
        assertFalse(runtime.toLowerCase().contains("unresolved"), runtime);

        final String info = ConsumerBuild.runner(projectDirectory, "triumphReloadInfo", "--stacktrace")
            .forwardOutput().build().getOutput();
        assertTrue(info.contains("framework: grails"), info);
        assertTrue(info.contains("attach: auto"), info);
        assertTrue(info.contains("classes" + File.separator + "groovy" + File.separator + "main")
            || info.contains("classes/groovy/main"), info);
        assertTrue(info.contains("grails-app"), info);
        assertFalse(info.contains("application main invoked"), info);
    }

    private void writeConsumer(final String name) throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
            }
            includeBuild('%s')
            rootProject.name = '%s'
            """.formatted(buildRoot, buildRoot, name));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload'
            }
            repositories {
                mavenCentral()
            }
            """);
    }

    private void writeGrailsConsumer(final String name, final String grailsPluginId) throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        final String grails = ConsumerBuild.frameworkVersion("grailsVersion").replace("'", "\\'");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
                repositories {
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            includeBuild('%s')
            rootProject.name = '%s'
            """.formatted(buildRoot, buildRoot, name));
        Files.writeString(projectDirectory.resolve("gradle.properties"), "grailsVersion=" + grails + "\n");
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id '%s' version '%s'
                id 'com.triumphinteractive.reload'
            }
            ext.grailsVersion = '%s'
            repositories {
                mavenCentral()
            }
            """.formatted(grailsPluginId, grails, grails));
    }

    private void writeSpringConsumer(final String name) throws IOException {
        final String buildRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent()
            .toString().replace("\\", "\\\\");
        final String springBoot = ConsumerBuild.frameworkVersion("springBootVersion").replace("'", "\\'");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
                repositories {
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            includeBuild('%s')
            rootProject.name = '%s'
            """.formatted(buildRoot, buildRoot, name));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'org.springframework.boot' version '%s'
                id 'com.triumphinteractive.reload'
            }
            repositories {
                mavenCentral()
            }
            dependencies {
                implementation platform('org.springframework.boot:spring-boot-dependencies:%s')
                implementation 'org.springframework.boot:spring-boot-starter'
            }
            triumphReload {
                mainClass = 'example.Application'
            }
            """.formatted(springBoot, springBoot));
        final Path sourceDirectory = projectDirectory.resolve("src/main/java/example");
        Files.createDirectories(sourceDirectory);
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            import org.springframework.boot.SpringApplication;
            import org.springframework.boot.autoconfigure.SpringBootApplication;
            /** Finite Spring Boot consumer that only applies the Triumph plugin. */
            @SpringBootApplication
            public class Application {
                public static void main(String[] args) {
                    final var context = SpringApplication.run(Application.class, args);
                    System.out.println("application main invoked");
                    final var inputArguments = java.lang.management.ManagementFactory.getRuntimeMXBean()
                        .getInputArguments();
                    System.out.println("TESTKIT_BOOT_MAIN_INVOKED=example.Application");
                    System.out.println("TESTKIT_BOOT_JAVA_VENDOR=" + System.getProperty("java.vendor"));
                    System.out.println("TESTKIT_BOOT_JAVA_VERSION=" + Runtime.version().feature());
                    System.out.println("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=" + inputArguments.stream()
                        .filter("-XX:+AllowEnhancedClassRedefinition"::equals).count());
                    System.out.println("TESTKIT_BOOT_AGENT_COUNT=" + inputArguments.stream()
                        .filter(argument -> argument.startsWith("-javaagent:")).count());
                    context.close();
                }
            }
            """);
    }

    private void writeMavenLocalSpringConsumer(final String name) throws IOException {
        final String version = publishedVersion().replace("\\", "\\\\").replace("'", "\\'");
        final String springBoot = ConsumerBuild.frameworkVersion("springBootVersion").replace("'", "\\'");
        isolatedMavenRepo();
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                repositories {
                    mavenLocal()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            rootProject.name = '%s'
            """.formatted(name));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'org.springframework.boot' version '%s'
                id 'com.triumphinteractive.reload' version '%s'
            }
            version = 'unspecified'
            repositories {
                mavenLocal()
                mavenCentral()
            }
            dependencies {
                implementation platform('org.springframework.boot:spring-boot-dependencies:%s')
                implementation 'org.springframework.boot:spring-boot-starter'
            }
            triumphReload {
                mainClass = 'example.Application'
            }
            """.formatted(springBoot, version, springBoot));
        final Path sourceDirectory = projectDirectory.resolve("src/main/java/example");
        Files.createDirectories(sourceDirectory);
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            import org.springframework.boot.SpringApplication;
            import org.springframework.boot.autoconfigure.SpringBootApplication;
            /** Finite published-plugin Spring consumer that only applies the Triumph plugin. */
            @SpringBootApplication
            public class Application {
                public static void main(String[] args) {
                    final var context = SpringApplication.run(Application.class, args);
                    System.out.println("application main invoked");
                    final var inputArguments = java.lang.management.ManagementFactory.getRuntimeMXBean()
                        .getInputArguments();
                    System.out.println("TESTKIT_BOOT_MAIN_INVOKED=example.Application");
                    System.out.println("TESTKIT_BOOT_JAVA_VENDOR=" + System.getProperty("java.vendor"));
                    System.out.println("TESTKIT_BOOT_JAVA_VERSION=" + Runtime.version().feature());
                    System.out.println("TESTKIT_BOOT_ENHANCED_FLAG_COUNT=" + inputArguments.stream()
                        .filter("-XX:+AllowEnhancedClassRedefinition"::equals).count());
                    System.out.println("TESTKIT_BOOT_AGENT_COUNT=" + inputArguments.stream()
                        .filter(argument -> argument.startsWith("-javaagent:")).count());
                    context.close();
                }
            }
            """);
    }

    private void writeMavenLocalConsumer(final String name) throws IOException {
        final String version = publishedVersion().replace("\\", "\\\\").replace("'", "\\'");
        isolatedMavenRepo();
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                repositories {
                    mavenLocal()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            rootProject.name = '%s'
            """.formatted(name));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload' version '%s'
            }
            version = 'unspecified'
            repositories {
                mavenLocal()
                mavenCentral()
            }
            tasks.register('assertTriumphMavenLocalCoordinates') {
                doLast {
                    def expectedByConfiguration = [
                        triumphReloadRuntimeClasspath: 'com.triumphinteractive.reload:triumph-reload-engine:%s',
                        triumphReloadAgentClasspath: 'com.triumphinteractive.reload:triumph-reload-agent:%s'
                    ]
                    def failures = []
                    expectedByConfiguration.each { configurationName, coordinate ->
                        def resolution = configurations.getByName(configurationName).incoming.resolutionResult
                        def resolvedCoordinates = []
                        resolution.allComponents.each { component ->
                            if (component.id instanceof org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                                resolvedCoordinates << "${component.id.group}:${component.id.module}:${component.id.version}".toString()
                            }
                        }
                        resolution.allDependencies.findAll {
                            it instanceof org.gradle.api.artifacts.result.UnresolvedDependencyResult
                        }.each { unresolved ->
                            failures << "${configurationName} could not resolve ${unresolved.attempted}: ${unresolved.failure.message}"
                        }
                        if (!(coordinate in resolvedCoordinates)) {
                            failures << "${configurationName} did not resolve ${coordinate}. Resolved: ${resolvedCoordinates.unique().sort()}"
                        }
                    }
                    if (!failures.empty) {
                        throw new GradleException(failures.join('\\n'))
                    }
                }
            }
            """.formatted(version, version, version));
    }

    private void writeMavenLocalRunConsumer(final String name) throws IOException {
        writeMavenLocalConsumer(name);
        final String version = publishedVersion().replace("\\", "\\\\").replace("'", "\\'");
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload' version '%s'
            }
            version = 'unspecified'
            repositories {
                mavenLocal()
                mavenCentral()
            }
            triumphReload {
                mainClass = 'example.Application'
            }
            """.formatted(version));
        final Path sourceDirectory = projectDirectory.resolve("src/main/java/example");
        Files.createDirectories(sourceDirectory);
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            import java.lang.management.ManagementFactory;
            /** Finite published-plugin consumer that reports whether -javaagent is on this JVM. */
            public final class Application {
                public static void main(String[] args) {
                    System.out.println("application main invoked");
                    final String agent = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                        .filter(argument -> argument.startsWith("-javaagent:"))
                        .findFirst()
                        .orElse("none");
                    System.out.println("TESTKIT_JAVAAGENT_ARGUMENT=" + agent);
                }
            }
            """);
    }

    private void writeMavenLocalMixedVersionConsumer(final String name) throws IOException {
        writeMavenLocalConsumer(name);
        final String version = publishedVersion().replace("\\", "\\\\").replace("'", "\\'");
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload' version '%s'
            }
            version = 'unspecified'
            repositories {
                mavenLocal()
                mavenCentral()
            }
            dependencies {
                triumphReloadAgent 'com.triumphinteractive.reload:triumph-reload-agent:0.0.0-mismatch'
            }
            """.formatted(version));
    }

    private void writeMavenLocalMixedConstraintConsumer(final String name) throws IOException {
        writeMavenLocalConsumer(name);
        final String version = publishedVersion().replace("\\", "\\\\").replace("'", "\\'");
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload' version '%s'
            }
            version = 'unspecified'
            repositories {
                mavenLocal()
                mavenCentral()
            }
            dependencies {
                constraints {
                    triumphReloadAgent('com.triumphinteractive.reload:triumph-reload-agent') {
                        version { strictly '0.0.0-mismatch' }
                    }
                }
            }
            """.formatted(version));
    }

    private GradleRunner mavenLocalRunner(final String... arguments) throws IOException {
        final java.util.List<String> command = new java.util.ArrayList<>();
        command.add("-Dmaven.repo.local=" + isolatedMavenRepo());
        command.addAll(java.util.List.of(arguments));
        return ConsumerBuild.runner(projectDirectory, command.toArray(String[]::new)).forwardOutput();
    }

    private static String publishedVersion() throws IOException {
        final Path properties = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize()
            .getParent().resolve("gradle.properties");
        for (final String line : Files.readAllLines(properties)) {
            if (line.startsWith("version=")) {
                return line.substring("version=".length()).trim();
            }
        }
        throw new IOException("gradle.properties does not declare version.");
    }

    private static Path publishedJar(final Path repo, final String artifact, final String version) throws IOException {
        final Path directory = repo.resolve("com/triumphinteractive/reload/" + artifact + "/" + version);
        final String versionPattern = version.endsWith("-SNAPSHOT")
            ? java.util.regex.Pattern.quote(version.substring(0, version.length() - "SNAPSHOT".length()))
                + "(?:SNAPSHOT|[0-9]{8}\\.[0-9]{6}-[0-9]+)"
            : java.util.regex.Pattern.quote(version);
        try (var files = Files.list(directory)) {
            final var jars = files.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().matches(
                    java.util.regex.Pattern.quote(artifact + "-") + versionPattern + "\\.jar"))
                .toList();
            if (jars.size() != 1) {
                throw new IOException("Expected exactly one implementation jar in " + directory + ": " + jars);
            }
            return jars.getFirst();
        }
    }

    private static Path isolatedMavenRepo() throws IOException {
        final String repo = System.getProperty("triumph.testMavenRepo");
        if (repo == null || repo.isBlank()) {
            throw new IOException("triumph.testMavenRepo is not set.");
        }
        final Path isolated = Path.of(repo).toAbsolutePath().normalize();
        final Path userMaven = Path.of(System.getProperty("user.home"), ".m2").toAbsolutePath().normalize();
        if (isolated.startsWith(userMaven)) {
            throw new IOException("triumph.testMavenRepo must not be under ~/.m2: " + isolated);
        }
        return isolated;
    }
}
