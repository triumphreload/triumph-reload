package com.triumphinteractive.reload.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.Directory;
import org.gradle.api.internal.TaskInternal;
import org.gradle.api.internal.project.ProjectInternal;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TriumphReloadPluginTest {
    @Test
    void appliesWithDocumentedDefaultsAndRegistersTasks() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);

        final TriumphReloadExtension extension = project.getExtensions().getByType(TriumphReloadExtension.class);
        assertTrue(extension.getEnabled().get());
        assertEquals(JavaLanguageVersion.of(21), extension.getJbrVersion().get());
        assertEquals(List.of("src/main/java", "src/main/resources"), extension.getSourceRoots().get().stream()
            .map(directory -> project.getProjectDir().toPath().relativize(directory.getAsFile().toPath()).toString()
                .replace('\\', '/')).toList());
        assertEquals(Duration.ofMillis(300), extension.getPollInterval().get());
        assertEquals(Duration.ofMillis(75), extension.getQuietPeriod().get());
        assertEquals(Set.of(), extension.getAdditionalWatchedExtensions().get());
        assertEquals(8080, extension.getPort().get());
        assertEquals("java", extension.getFramework().get());
        assertEquals("launcher", extension.getAttach().get());
        final JavaExec runTask = assertInstanceOf(JavaExec.class, project.getTasks().getByName("triumphReloadRun"));
        assertEquals(TriumphReloadLauncher.class.getName(), runTask.getMainClass().get());
        assertTrue(runTask.getJvmArgs().contains("-XX:TieredStopAtLevel=1"));
        assertInstanceOf(TriumphReloadInfoTask.class, project.getTasks().getByName("triumphReloadInfo"));
    }

    @Test
    void launcherKeepsSourceRootsThatDoNotExistYet(@TempDir final Path directory) {
        final String property = "triumph.reload.source-roots";
        final String previous = System.getProperty(property);
        final Path missing = directory.resolve("missing");
        try {
            System.setProperty(property, directory + ";" + missing);
            assertEquals(List.of(directory, missing), TriumphReloadLauncher.sourceRoots());
            System.setProperty(property, missing.toString());
            assertThrows(IllegalStateException.class, TriumphReloadLauncher::sourceRoots);
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void leavesUnrelatedJavaExecTasksInert() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);

        final JavaExec unrelated = project.getTasks().register("unrelated", JavaExec.class).get();

        assertTrue(unrelated.getJvmArgumentProviders().isEmpty());
        assertFalse(unrelated.getJvmArgs().contains("-XX:+AllowEnhancedClassRedefinition"));
        assertFalse(unrelated.getJvmArgs().contains("-XX:TieredStopAtLevel=1"));
    }

    @Test
    void acceptsSupportedJbrRuntimeWithExactlyThePluginAgentAndEnhancedFlag() {
        TriumphReloadPlugin.validateRuntime(
            ":triumphReloadRun",
            "JetBrains s.r.o.",
            21,
            "test-jbr-21",
            List.of("-XX:+AllowEnhancedClassRedefinition", "-javaagent:test-agent.jar"),
            "test-agent.jar");
    }

    @Test
    void runtimeGuardExplainsVendorVersionFlagAndAgentFailures() {
        final GradleException vendor = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
            ":bootRun", "Eclipse Adoptium", 21, "stock-21",
            List.of("-XX:+AllowEnhancedClassRedefinition", "-javaagent:test-agent.jar"), "test-agent.jar"));
        assertTrue(vendor.getMessage().contains("requires JetBrains Runtime 21 or 25"));
        assertTrue(vendor.getMessage().contains("foojay-resolver-convention"));

        final GradleException version = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
            ":bootRun", "JetBrains s.r.o.", 22, "jbr-22",
            List.of("-XX:+AllowEnhancedClassRedefinition", "-javaagent:test-agent.jar"), "test-agent.jar"));
        assertTrue(version.getMessage().contains("requires JBR 21 or JBR 25"));

        final GradleException flag = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
            ":bootRun", "JetBrains s.r.o.", 25, "jbr-25", List.of("-javaagent:test-agent.jar"),
            "test-agent.jar"));
        assertTrue(flag.getMessage().contains("requires -XX:+AllowEnhancedClassRedefinition"));

        final GradleException agent = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
            ":bootRun", "JetBrains s.r.o.", 25, "jbr-25",
            List.of("-XX:+AllowEnhancedClassRedefinition", "-javaagent:test-agent.jar", "-javaagent:other.jar"),
            "test-agent.jar"));
        assertTrue(agent.getMessage().contains("third-party Java agents"));
        assertTrue(agent.getMessage().contains("allowThirdPartyAgents"));
    }

    @Test
    void allowsDuplicateEnhancedFlagIdeDebuggerAgentsAndOptInThirdPartyAgents() {
        TriumphReloadPlugin.validateRuntime(
            ":bootRun", "JetBrains s.r.o.", 21, "jbr-21",
            List.of(
                "-XX:+AllowEnhancedClassRedefinition",
                "-XX:+AllowEnhancedClassRedefinition",
                "-javaagent:/Applications/IntelliJ IDEA.app/Contents/lib/idea_rt.jar=54321",
                "-javaagent:C:\\Users\\dev\\.m2\\debugger-agent.jar=file:/tmp/capture.props",
                "-javaagent:test-agent.jar"),
            "test-agent.jar",
            false);

        TriumphReloadPlugin.validateRuntime(
            ":bootRun", "JetBrains s.r.o.", 21, "jbr-21",
            List.of(
                "-XX:+AllowEnhancedClassRedefinition",
                "-javaagent:opentelemetry-javaagent.jar",
                "-javaagent:test-agent.jar"),
            "test-agent.jar",
            true);
    }

    @Test
    void alwaysRejectsCompetingReloadAgentsEvenWhenThirdPartyAgentsOptedIn() {
        for (final String competing : List.of(
            "-javaagent:/opt/jrebel/jrebel.jar",
            "-javaagent:springloaded-1.2.8.jar",
            "-javaagent:hotswap-agent-2.0.1.jar",
            "-javaagent:/grails/gragent.jar",
            "-javaagent:/manual/triumph-reload-agent-1.0.0.jar"
        )) {
            final GradleException rejected = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
                ":bootRun", "JetBrains s.r.o.", 21, "jbr-21",
                List.of("-XX:+AllowEnhancedClassRedefinition", "-javaagent:test-agent.jar", competing),
                "test-agent.jar",
                true));
            assertTrue(rejected.getMessage().contains("competing reload agents"), rejected.getMessage());
        }
    }

    @Test
    void evaluatesWithoutProjectRepositories() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);

        assertDoesNotThrow(() -> ((ProjectInternal) project).evaluate());
        assertTrue(project.getRepositories().isEmpty());
    }

    @Test
    void describesWhetherTheBootRunRuntimeSupportsEnhancedRedefinition() {
        final List<String> jbr = TriumphReloadInfoTask.describeRuntime(
            "/jdks/jbr/bin/java", "JetBrains", "21.0.9+1-b1", 21);
        assertEquals("bootRun JVM: /jdks/jbr/bin/java", jbr.get(0));
        assertEquals("bootRun JVM vendor: JetBrains", jbr.get(1));
        assertEquals("bootRun JVM version: 21.0.9+1-b1", jbr.get(2));
        assertEquals("bootRun JVM is JetBrains Runtime: true", jbr.get(3));
        assertTrue(jbr.get(4).startsWith("enhanced class redefinition: true"), jbr::toString);

        final List<String> other = TriumphReloadInfoTask.describeRuntime(
            "/jdks/other/bin/java", "Amazon Corretto", "21.0.9+1", 21);
        assertEquals("bootRun JVM is JetBrains Runtime: false", other.get(3));
        assertTrue(other.get(4).startsWith("enhanced class redefinition: false"), other::toString);

        final List<String> unsupportedMajor = TriumphReloadInfoTask.describeRuntime(
            "/jdks/jbr17/bin/java", "JetBrains", "17.0.9+1", 17);
        assertEquals("bootRun JVM is JetBrains Runtime: true", unsupportedMajor.get(3));
        assertTrue(unsupportedMajor.get(4).startsWith("enhanced class redefinition: false"),
            unsupportedMajor::toString);
    }

    @Test
    void skipsTasksWhenDisabled() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);
        final TriumphReloadExtension extension = project.getExtensions().getByType(TriumphReloadExtension.class);
        extension.getEnabled().set(false);

        final Task runTask = project.getTasks().getByName("triumphReloadRun");
        final Task infoTask = project.getTasks().getByName("triumphReloadInfo");
        final TaskInternal internalRunTask = (TaskInternal) runTask;
        final TaskInternal internalInfoTask = (TaskInternal) infoTask;
        assertFalse(internalRunTask.getOnlyIf().isSatisfiedBy(internalRunTask));
        assertFalse(internalInfoTask.getOnlyIf().isSatisfiedBy(internalInfoTask));
    }

    @Test
    void honoursCustomExtensionValues() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);
        final TriumphReloadExtension extension = project.getExtensions().getByType(TriumphReloadExtension.class);
        final Directory customSource = project.getLayout().getProjectDirectory().dir("custom/source");
        final Directory customOutput = project.getLayout().getProjectDirectory().dir("custom/output");
        extension.getSourceRoots().set(List.of(customSource));
        extension.getOutputDirectory().set(customOutput);
        extension.getPollInterval().set(Duration.ofSeconds(1));
        extension.getQuietPeriod().set(Duration.ofMillis(50));
        extension.getAdditionalWatchedExtensions().addAll("json", ".SQL");
        extension.getPort().set(9090);
        extension.getMainClass().set("example.Application");

        final TriumphReloadInfoTask infoTask = (TriumphReloadInfoTask) project.getTasks()
            .getByName("triumphReloadInfo");
        assertEquals(List.of(customSource), infoTask.getSourceRoots().get());
        assertEquals(customOutput.getAsFile().getAbsolutePath(), infoTask.getOutputDirectory().get());
        assertEquals(Duration.ofSeconds(1), infoTask.getPollInterval().get());
        assertEquals(Duration.ofMillis(50), infoTask.getQuietPeriod().get());
        assertEquals(Set.of("json", ".SQL"), infoTask.getAdditionalWatchedExtensions().get());
        assertEquals(9090, infoTask.getPort().get());
        assertEquals("example.Application", infoTask.getMainClass().get());
        assertEquals("java", infoTask.getFramework().get());
        assertEquals("launcher", infoTask.getAttach().get());
        final JavaExec runTask = project.getTasks().named("triumphReloadRun", JavaExec.class).get();
        assertEquals(TriumphReloadLauncher.class.getName(), runTask.getMainClass().get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bootRun", "triumphReloadRun"})
    void infoTaskReportsTheWatchedExtensionsOfTheTaskThatRunsTheApplication(final String taskName) {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);
        final TriumphReloadExtension extension = project.getExtensions().getByType(TriumphReloadExtension.class);
        final JavaExec other = project.getTasks().named("triumphReloadRun", JavaExec.class).get();
        other.systemProperty("triumph.reload.additionalWatchedExtensions", "other");
        final JavaExec runTask = project.getTasks().maybeCreate(taskName, JavaExec.class);
        final TriumphReloadInfoTask infoTask = (TriumphReloadInfoTask) project.getTasks()
            .getByName("triumphReloadInfo");

        runTask.systemProperty("triumph.reload.additionalWatchedExtensions", "json,.SQL");
        assertEquals(Set.of("json", ".SQL"), infoTask.getAdditionalWatchedExtensions().get());
        runTask.jvmArgs("-Dtriumph.reload.additionalWatchedExtensions=webp");
        assertEquals(Set.of("webp"), infoTask.getAdditionalWatchedExtensions().get());

        extension.getAdditionalWatchedExtensions().add("txt");
        assertEquals(Set.of("txt"), infoTask.getAdditionalWatchedExtensions().get(),
            "the argument from the extension replaces the property of the task");
    }

    @Test
    void grailsSourceRootsIncludeStandardGrailsUtilities() {
        final Project project = ProjectBuilder.builder().build();
        assertEquals(
            List.of(
                "grails-app/init",
                "grails-app/controllers",
                "grails-app/domain",
                "grails-app/services",
                "grails-app/commands",
                "grails-app/taglib",
                "grails-app/utils",
                "grails-app/conf",
                "grails-app/views",
                "grails-app/i18n",
                "src/main/resources"),
            TriumphReloadPlugin.grailsSourceRoots(project.getLayout().getProjectDirectory()).stream()
                .map(directory -> project.getProjectDir().toPath().relativize(directory.getAsFile().toPath())
                    .toString().replace('\\', '/'))
                .toList());
    }

    @Test
    void mainSourceRootsIncludeCustomGeneratedGroovyAndResourceDirectories() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply("java");
        final SourceSet main = project.getExtensions().getByType(JavaPluginExtension.class)
            .getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        main.getJava().srcDir("src/generated/java");
        main.getJava().srcDir("src/main/groovy");
        main.getResources().srcDir("src/generated/resources");

        final List<String> roots = TriumphReloadPlugin.mainSourceRoots(project, main).stream()
            .map(directory -> project.getProjectDir().toPath().relativize(directory.getAsFile().toPath())
                .toString().replace('\\', '/'))
            .toList();

        assertTrue(roots.contains("src/main/java"));
        assertTrue(roots.contains("src/main/groovy"));
        assertTrue(roots.contains("src/generated/java"));
        assertTrue(roots.contains("src/main/resources"));
        assertTrue(roots.contains("src/generated/resources"));
    }

    @Test
    void grailsSourceRootsAlsoIncludeJvmHelpersOutsideGrailsApp() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply("java");
        final SourceSet main = project.getExtensions().getByType(JavaPluginExtension.class)
            .getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        main.getJava().srcDir("src/support/java");

        final List<String> roots = TriumphReloadPlugin.grailsSourceRoots(project, main).stream()
            .map(directory -> project.getProjectDir().toPath().relativize(directory.getAsFile().toPath())
                .toString().replace('\\', '/'))
            .toList();

        assertTrue(roots.contains("grails-app/controllers"));
        assertTrue(roots.contains("src/main/java"));
        assertTrue(roots.contains("src/support/java"));
    }

    @Test
    void rejectsMismatchedPublishedCoordinatesWhenImplementationVersionIsPresent() {
        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);
        project.getRepositories().mavenCentral();
        project.getDependencies().add("triumphReloadAgent", "com.triumphinteractive.reload:triumph-reload-agent:0.0.0-mismatch");

        if (TriumphReloadPlugin.class.getPackage().getImplementationVersion() == null
            || TriumphReloadPlugin.class.getPackage().getImplementationVersion().isBlank()) {
            ((ProjectInternal) project).evaluate();
            return;
        }

        final GradleException exception = assertThrows(GradleException.class,
            () -> ((ProjectInternal) project).evaluate());
        assertNotNull(exception.getCause());
        assertTrue(exception.getCause().getMessage().contains("Triumph Reload mixed-version is rejected"),
            exception.getCause().getMessage());
        assertTrue(exception.getCause().getMessage().contains("com.triumphinteractive.reload:triumph-reload-agent:0.0.0-mismatch"),
            exception.getCause().getMessage());
    }
}
