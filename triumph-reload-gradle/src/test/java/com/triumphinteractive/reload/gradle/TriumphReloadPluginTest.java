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
    void launcherNeverTakesABlankPlainSourceRootForTheWorkingDirectory(@TempDir final Path directory) {
        final String plain = com.triumphinteractive.reload.core.SourceRootsProperty.NAME;
        final String encoded = com.triumphinteractive.reload.core.SourceRootsProperty.ENCODED_NAME;
        final String previousPlain = System.getProperty(plain);
        final String previousEncoded = System.getProperty(encoded);
        final Path resources = directory.resolve("resources");
        try {
            System.clearProperty(encoded);
            // Path.of("") is the working directory, which exists: it would be watched and compiled.
            System.setProperty(plain, ";" + directory + ";; ;" + resources + ";");
            assertEquals(List.of(directory, resources), TriumphReloadLauncher.sourceRoots());
            // Without any root the launch stops, although the working directory is a directory.
            System.setProperty(plain, ";; ;");
            assertThrows(IllegalStateException.class, TriumphReloadLauncher::sourceRoots);
        } finally {
            restore(plain, previousPlain);
            restore(encoded, previousEncoded);
        }
    }

    @Test
    void launcherReadsTheEncodedSourceRootsThatThePluginPasses(@TempDir final Path directory) {
        final String encoded = com.triumphinteractive.reload.core.SourceRootsProperty.ENCODED_NAME;
        final String plain = com.triumphinteractive.reload.core.SourceRootsProperty.NAME;
        final String previousEncoded = System.getProperty(encoded);
        final String previousPlain = System.getProperty(plain);
        // A semicolon is an ordinary character in a directory name. The plain list would split it in two.
        final String semicolon = directory.resolve("src;main").toString();
        final String percent = directory.resolve("100%25 done").toString();
        try {
            System.setProperty(plain, directory.resolve("ignored").toString());
            System.setProperty(encoded, com.triumphinteractive.reload.core.SourceRootsProperty.encode(
                List.of(directory.toString(), semicolon, percent)));
            assertEquals(List.of(directory.toString(), semicolon, percent),
                TriumphReloadLauncher.sourceRoots().stream().map(Path::toString).toList());
        } finally {
            restore(encoded, previousEncoded);
            restore(plain, previousPlain);
        }
    }

    private static void restore(final String property, final String previous) {
        if (previous == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, previous);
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
                "-javaagent:test-agent.jar",
                "-javaagent:/Applications/IntelliJ IDEA.app/Contents/lib/idea_rt.jar=54321",
                "-javaagent:C:\\Users\\dev\\.m2\\debugger-agent.jar=file:/tmp/capture.props"),
            "test-agent.jar",
            false);

        TriumphReloadPlugin.validateRuntime(
            ":bootRun", "JetBrains s.r.o.", 21, "jbr-21",
            List.of(
                "-XX:+AllowEnhancedClassRedefinition",
                "-javaagent:test-agent.jar",
                "-javaagent:opentelemetry-javaagent.jar"),
            "test-agent.jar",
            true);
    }

    @Test
    void rejectsEveryAgentThatPrecedesTheTriumphAgent() {
        for (final List<String> earlier : List.of(
            List.of("-javaagent:/Applications/IntelliJ IDEA.app/Contents/lib/idea_rt.jar=54321"),
            List.of("-javaagent:C:\\Users\\dev\\.m2\\debugger-agent.jar=file:/tmp/capture.props"),
            List.of("-javaagent:opentelemetry-javaagent.jar"),
            List.of("-javaagent:debugger-agent.jar", "-javaagent:opentelemetry-javaagent.jar")
        )) {
            final List<String> arguments = new java.util.ArrayList<>(List.of("-XX:+AllowEnhancedClassRedefinition"));
            arguments.addAll(earlier);
            arguments.add("-javaagent:test-agent.jar");
            arguments.add("-javaagent:idea_rt.jar");
            final GradleException rejected = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
                ":bootRun", "JetBrains s.r.o.", 21, "jbr-21", arguments, "test-agent.jar", true));
            // An agent is named by its path. Its options can be credentials, so the message hides them.
            final List<String> named = earlier.stream()
                .map(agent -> agent.contains("=") ? agent.substring(0, agent.indexOf('=')) + "=<hidden>" : agent).toList();
            assertTrue(rejected.getMessage().contains(
                ":bootRun requires the Triumph Reload agent to be the first -javaagent, but " + named + " precede it."),
                rejected.getMessage());
            assertTrue(rejected.getMessage().contains("the plugin adds it in the first position itself"),
                rejected.getMessage());
            assertFalse(rejected.getMessage().contains("idea_rt.jar]"), "a later agent is not blamed");
            assertFalse(rejected.getMessage().contains("54321"), rejected.getMessage());
            assertFalse(rejected.getMessage().contains("capture.props"), rejected.getMessage());
        }
    }

    @Test
    void guardMessagesNeverRepeatTheOptionsOfAnAgent() {
        final String secret = "super-secret";
        final String flag = "-XX:+AllowEnhancedClassRedefinition";
        for (final List<String> arguments : List.of(
            // Another agent first, the Triumph agent twice, a competing agent, and a third-party agent.
            List.of(flag, "-javaagent:/opt/tracer.jar=token=" + secret, "-javaagent:test-agent.jar"),
            List.of(flag, "-javaagent:test-agent.jar", "-javaagent:test-agent.jar", "-javaagent:/opt/tracer.jar=" + secret),
            List.of(flag, "-javaagent:test-agent.jar", "-javaagent:/opt/jrebel.jar=license=" + secret),
            List.of(flag, "-javaagent:test-agent.jar", "-javaagent:/opt/tracer.jar=token=" + secret))) {
            final GradleException rejected = assertThrows(GradleException.class, () -> TriumphReloadPlugin.validateRuntime(
                ":bootRun", "JetBrains s.r.o.", 21, "jbr-21", arguments, "test-agent.jar", false), arguments.toString());
            assertFalse(rejected.getMessage().contains(secret), rejected.getMessage());
            assertTrue(rejected.getMessage().contains(".jar=<hidden>"), rejected.getMessage());
        }
    }

    /**
     * Gradle starts the JVM with the jvmArgs of the task before the arguments of its providers, while
     * getAllJvmArgs() lists the providers first. The guard must judge the order that the JVM gets.
     */
    @Test
    void guardJudgesTheCommandLineOrderInWhichProvidersFollowTheJvmArgs() {
        final Project project = ProjectBuilder.builder().build();
        final JavaExec task = project.getTasks().register("run", JavaExec.class).get();
        task.systemProperty("example.property", "value");
        task.jvmArgs("-Xmx64m", "-javaagent:test-agent.jar");
        task.getJvmArgumentProviders().add(
            () -> List.of("-XX:+AllowEnhancedClassRedefinition", "-javaagent:debugger-agent.jar"));
        task.getJvmArgumentProviders().add(() -> List.of("-Dfrom.provider=2"));

        final List<String> launch = TriumphReloadPlugin.launchJvmArguments(task);

        assertEquals(List.of("-Xmx64m", "-javaagent:test-agent.jar", "-XX:+AllowEnhancedClassRedefinition",
            "-javaagent:debugger-agent.jar", "-Dfrom.provider=2"), launch.subList(0, 5), launch.toString());
        assertTrue(launch.contains("-Dexample.property=value"), launch.toString());
        // The same arguments as Gradle lists, each once, only in the order of the command line.
        assertEquals(task.getAllJvmArgs().stream().sorted().toList(), launch.stream().sorted().toList());
        assertTrue(task.getAllJvmArgs().indexOf("-javaagent:debugger-agent.jar")
            < task.getAllJvmArgs().indexOf("-javaagent:test-agent.jar"),
            "getAllJvmArgs() lists the agent of the provider first: " + task.getAllJvmArgs());

        // So an allowed agent from a provider is accepted, although getAllJvmArgs() puts it first.
        assertTrue(guardAccepts(launch, "test-agent.jar", false), launch.toString());
        assertFalse(guardAccepts(task.getAllJvmArgs(), "test-agent.jar", false));
        // An agent from a provider still needs to be permitted.
        task.getJvmArgumentProviders().add(() -> List.of("-javaagent:opentelemetry-javaagent.jar"));
        assertFalse(guardAccepts(TriumphReloadPlugin.launchJvmArguments(task), "test-agent.jar", false));
        assertTrue(guardAccepts(TriumphReloadPlugin.launchJvmArguments(task), "test-agent.jar", true));
    }

    @Test
    void launchCheckRejectsAgentsThatChangeAfterTheGuardAndIgnoresOtherArguments() {
        final Project project = ProjectBuilder.builder().build();
        final JavaExec task = project.getTasks().register("run", JavaExec.class).get();
        final TriumphReloadPlugin.AgentOrderCheck check = new TriumphReloadPlugin.AgentOrderCheck(task);
        task.getJvmArgumentProviders().add(check);
        task.jvmArgs("-javaagent:debugger-agent.jar");

        // Before the guard ran, the provider judges nothing: an IDE may still be listing the arguments.
        assertEquals(List.of(), check.asArguments());
        TriumphReloadPlugin.placeAgentFirst(task, "test-agent.jar");
        check.agentsChecked();
        assertEquals(List.of(), check.asArguments());

        // What Spring Boot does inside the task action: other arguments may still be added.
        task.setJvmArgs(task.getJvmArgs());
        task.jvmArgs("-XX:TieredStopAtLevel=1", "-Xmx64m");
        assertEquals(List.of(), check.asArguments());
        assertEquals(List.of("-javaagent:test-agent.jar", "-javaagent:debugger-agent.jar", "-XX:TieredStopAtLevel=1",
            "-Xmx64m"), task.getJvmArgs());

        // An action that ran after the guard replaced the arguments, and the Triumph agent with them.
        final List<String> ordered = task.getJvmArgs();
        task.setJvmArgs(List.of("-Xms64m"));
        final GradleException dropped = assertThrows(GradleException.class, check::asArguments);
        assertTrue(dropped.getMessage().contains(":run: the Java agents of the task changed after Triumph Reload"
            + " put its agent first and checked them, from [-javaagent:test-agent.jar, -javaagent:debugger-agent.jar]"
            + " to []."), dropped.getMessage());
        assertTrue(dropped.getMessage().contains("registered before the Triumph Reload plugin was applied"),
            dropped.getMessage());

        // Or it put another agent in front, with an option that the message must not repeat.
        final List<String> prepended = new java.util.ArrayList<>(List.of("-javaagent:/opt/tracer.jar=token=super-secret"));
        prepended.addAll(ordered);
        task.setJvmArgs(prepended);
        final GradleException reordered = assertThrows(GradleException.class, check::asArguments);
        assertTrue(reordered.getMessage().contains("to [-javaagent:/opt/tracer.jar=<hidden>, -javaagent:test-agent.jar,"
            + " -javaagent:debugger-agent.jar]."), reordered.getMessage());
        assertFalse(reordered.getMessage().contains("super-secret"), reordered.getMessage());

        task.setJvmArgs(ordered);
        assertEquals(List.of(), check.asArguments());

        // Or it added an argument provider with an agent, which the guard never judged. A provider
        // without an agent changes nothing.
        task.getJvmArgumentProviders().add(() -> List.of("-Dfeature=on"));
        assertEquals(List.of(), check.asArguments());
        task.getJvmArgumentProviders().add(() -> List.of("-javaagent:/opt/late.jar=token=super-secret"));
        final GradleException added = assertThrows(GradleException.class, check::asArguments);
        assertTrue(added.getMessage().contains("to [-javaagent:test-agent.jar, -javaagent:debugger-agent.jar,"
            + " -javaagent:/opt/late.jar=<hidden>]."), added.getMessage());
        assertFalse(added.getMessage().contains("super-secret"), added.getMessage());
    }

    /**
     * setAllJvmArgs(...) removes the argument providers of a task, and the check among them. The check
     * before the launch is a task action, which that call can't remove, and it runs after every doFirst
     * action, also one that was registered before the plugin was applied.
     */
    @Test
    void theCheckBeforeTheLaunchSurvivesAnActionThatRemovesTheArgumentProviders() {
        final String flag = "-XX:+AllowEnhancedClassRedefinition";
        final java.util.function.Consumer<List<String>> rules = arguments -> TriumphReloadPlugin.validateRuntime(
            ":run", "JetBrains s.r.o.", 21, "jbr-21", arguments, "test-agent.jar", false);
        final Project project = ProjectBuilder.builder().build();

        // Nothing changed after the guard: the check compares, and the launch goes on.
        final JavaExec unchanged = guarded(project, "unchanged", flag);
        TriumphReloadPlugin.checkAgentsBeforeLaunch(unchanged, rules);

        // The providers are there, and an agent was put first: the message of the comparison.
        final JavaExec reordered = guarded(project, "reordered", flag);
        reordered.setJvmArgs(List.of("-javaagent:debugger-agent.jar", "-javaagent:test-agent.jar"));
        final GradleException changed = assertThrows(GradleException.class,
            () -> TriumphReloadPlugin.checkAgentsBeforeLaunch(reordered, rules));
        assertTrue(changed.getMessage().contains("the Java agents of the task changed after Triumph Reload put its"
            + " agent first and checked them"), changed.getMessage());

        // setAllJvmArgs drops the Triumph agent, the arguments of the engine, and the check.
        final JavaExec dropped = guarded(project, "dropped", flag);
        setAllJvmArgs(dropped, List.of("-Xms64m"));
        assertEquals(List.of(), dropped.getJvmArgumentProviders());
        final GradleException removed = assertThrows(GradleException.class,
            () -> TriumphReloadPlugin.checkAgentsBeforeLaunch(dropped, rules));
        assertTrue(removed.getMessage().contains(":dropped: the JVM argument providers of the task were removed after"
            + " Triumph Reload checked its Java agents, as setAllJvmArgs(...) and jvmArgumentProviders.clear() do"),
            removed.getMessage());
        assertTrue(removed.getMessage().contains("registered before the Triumph Reload plugin was applied"),
            removed.getMessage());
        assertTrue(removed.getMessage().contains("requires " + flag), removed.getMessage());

        // It keeps the arguments, and puts another agent with a secret option in front of them.
        final JavaExec prepended = guarded(project, "prepended", flag);
        final List<String> withEarlierAgent = new java.util.ArrayList<>(List.of("-javaagent:/opt/tracer.jar=super-secret"));
        withEarlierAgent.addAll(prepended.getAllJvmArgs());
        setAllJvmArgs(prepended, withEarlierAgent);
        final GradleException earlier = assertThrows(GradleException.class,
            () -> TriumphReloadPlugin.checkAgentsBeforeLaunch(prepended, rules));
        assertTrue(earlier.getMessage().contains("as setAllJvmArgs(...) and jvmArgumentProviders.clear() do"),
            earlier.getMessage());
        assertTrue(earlier.getMessage().contains("requires the Triumph Reload agent to be the first -javaagent, but"
            + " [-javaagent:/opt/tracer.jar=<hidden>] precede it."), earlier.getMessage());
        assertFalse(earlier.getMessage().contains("super-secret"), earlier.getMessage());

        // It keeps every argument and only adds one that is no agent: still a reload launch. The check
        // is put back, for what the task action itself changes after this.
        final JavaExec kept = guarded(project, "kept", flag);
        final List<String> withHeap = new java.util.ArrayList<>(kept.getAllJvmArgs());
        withHeap.add("-Xms64m");
        setAllJvmArgs(kept, withHeap);
        assertEquals(List.of(), kept.getJvmArgumentProviders());
        TriumphReloadPlugin.checkAgentsBeforeLaunch(kept, rules);
        final TriumphReloadPlugin.AgentOrderCheck restored =
            assertInstanceOf(TriumphReloadPlugin.AgentOrderCheck.class, kept.getJvmArgumentProviders().get(0));
        assertTrue(restored.guarded());
        assertEquals(List.of(), restored.asArguments());
        kept.jvmArgs("-javaagent:/opt/late.jar");
        assertThrows(GradleException.class, restored::asArguments);
    }

    /** A task as the guard leaves it: the agent first, the arguments of the engine, and the check armed. */
    private static JavaExec guarded(final Project project, final String name, final String flag) {
        final JavaExec task = project.getTasks().register(name, JavaExec.class).get();
        final TriumphReloadPlugin.AgentOrderCheck check = new TriumphReloadPlugin.AgentOrderCheck(task);
        task.getJvmArgumentProviders().add(check);
        task.getJvmArgumentProviders().add(() -> List.of(flag, "-Dtriumph.reload.port=8080"));
        TriumphReloadPlugin.placeAgentFirst(task, "test-agent.jar");
        check.agentsChecked();
        return task;
    }

    /** Deprecated by Gradle, and still what an init script or an old convention plugin can call. */
    @SuppressWarnings("deprecation")
    private static void setAllJvmArgs(final JavaExec task, final List<String> arguments) {
        task.setAllJvmArgs(arguments);
    }

    @Test
    void thePluginPutsItsCheckDirectlyBeforeTheActionThatStartsTheJvm() {
        final Project project = ProjectBuilder.builder().build();
        // Registered before the plugin is applied, as a root project does for its subprojects.
        project.getTasks().withType(JavaExec.class).configureEach(task -> {
            task.doFirst("early first", ignored -> { });
            task.doLast("early last", ignored -> { });
        });
        project.getPluginManager().apply(TriumphReloadPlugin.class);
        final JavaExec run = (JavaExec) project.getTasks().getByName("triumphReloadRun");
        run.doFirst("late first", ignored -> { });

        final List<String> names = run.getActions().stream()
            .map(action -> ((org.gradle.api.Describable) action).getDisplayName()).toList();
        final int launch = TriumphReloadPlugin.launchActionIndex(run.getActions());

        assertEquals("Execute exec", names.get(launch), names.toString());
        assertEquals(1, names.stream().filter("Execute exec"::equals).count(), names.toString());
        // Every doFirst action is before the check, the early one included, and nothing is between
        // the check and the launch.
        assertTrue(names.indexOf("Execute early first") < launch - 1, names.toString());
        assertTrue(names.indexOf("Execute late first") < launch - 1, names.toString());
        assertEquals("Execute unnamed action", names.get(launch - 1), names.toString());
        assertEquals(launch + 1, names.indexOf("Execute early last"), names.toString());

        // A task without that action gets the check in front, where it does no harm.
        assertEquals(0, TriumphReloadPlugin.launchActionIndex(project.getTasks().getByName("classes").getActions()));
    }

    /**
     * The JVM replaces an argument file among its arguments by the options in it. An agent there is
     * an agent of the launch, in the position of the file.
     */
    @Test
    void anAgentInAnArgumentFileIsJudgedLikeOneOfTheTask(@TempDir final Path directory) throws Exception {
        final String flag = "-XX:+AllowEnhancedClassRedefinition";
        final Project project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        java.nio.file.Files.writeString(directory.resolve("benign.txt"), "# heap\n-Xmx512m \"-Dexample.name=two words\"\n");
        java.nio.file.Files.writeString(directory.resolve("tracer.txt"), "-javaagent:/opt/tracer.jar=token=super-secret\n");
        java.nio.file.Files.writeString(directory.resolve("ide.txt"), "'-javaagent:/opt/idea/debugger-agent.jar=54321'\n");
        java.nio.file.Files.writeString(directory.resolve("competing.txt"), "-Xmx1g\n-javaagent:/opt/jrebel.jar\n");
        java.nio.file.Files.writeString(directory.resolve("hotswap.txt"), "-XX:HotswapAgent=fatjar\n");
        java.nio.file.Files.writeString(directory.resolve("own.txt"), "-javaagent:test-agent.jar\n");

        // A file without an agent changes nothing, and its options are those of the launch.
        final JavaExec benign = argumentFileTask(project, "benign", flag, "@benign.txt");
        final List<String> launch = TriumphReloadPlugin.launchJvmArguments(benign);
        assertEquals(List.of("-javaagent:test-agent.jar", "-Xmx512m", "-Dexample.name=two words", flag),
            launch.subList(0, 4), launch.toString());
        assertTrue(guardAccepts(launch, "test-agent.jar", false), launch.toString());

        // An agent of the IDE in a file is allowed like one among the jvmArgs, and comes after the Triumph agent.
        final JavaExec ide = argumentFileTask(project, "ide", flag, "@" + directory.resolve("ide.txt"));
        assertEquals(List.of("-javaagent:test-agent.jar", "-javaagent:/opt/idea/debugger-agent.jar=54321", flag),
            TriumphReloadPlugin.launchJvmArguments(ide).subList(0, 3));
        assertTrue(guardAccepts(TriumphReloadPlugin.launchJvmArguments(ide), "test-agent.jar", false));

        // A third-party agent needs the opt-in, and the message names the file but not the options.
        final JavaExec tracer = argumentFileTask(project, "tracer", flag, "@tracer.txt");
        assertTrue(guardAccepts(TriumphReloadPlugin.launchJvmArguments(tracer), "test-agent.jar", true));
        final GradleException thirdParty = assertThrows(GradleException.class, () -> guard(tracer, false));
        assertTrue(thirdParty.getMessage().contains("found third-party Java agents alongside Triumph Reload:"
            + " [-javaagent:/opt/tracer.jar=<hidden>]"), thirdParty.getMessage());
        assertTrue(thirdParty.getMessage().contains("Java agent options come from @tracer.txt."), thirdParty.getMessage());
        assertFalse(thirdParty.getMessage().contains("super-secret"), thirdParty.getMessage());

        // A competing agent is rejected even with the opt-in.
        final JavaExec competing = argumentFileTask(project, "competing", flag, "@competing.txt");
        final GradleException rejected = assertThrows(GradleException.class, () -> guard(competing, true));
        assertTrue(rejected.getMessage().contains("does not permit competing reload agents: [-javaagent:/opt/jrebel.jar]"),
            rejected.getMessage());
        assertTrue(rejected.getMessage().contains("Java agent options come from @competing.txt."), rejected.getMessage());

        final JavaExec hotswap = argumentFileTask(project, "hotswap", flag, "@hotswap.txt");
        final GradleException hotswapAgent = assertThrows(GradleException.class, () -> guard(hotswap, true));
        assertTrue(hotswapAgent.getMessage().contains("does not load HotswapAgent"), hotswapAgent.getMessage());

        // A file before the Triumph agent that the build names itself puts its agent first.
        final JavaExec earlier = project.getTasks().register("earlier", JavaExec.class).get();
        earlier.jvmArgs(flag, "@ide.txt", "-javaagent:test-agent.jar");
        final GradleException preceded = assertThrows(GradleException.class, () -> guard(earlier, true));
        assertTrue(preceded.getMessage().contains("requires the Triumph Reload agent to be the first -javaagent, but"
            + " [-javaagent:/opt/idea/debugger-agent.jar=<hidden>] precede it."), preceded.getMessage());
        assertFalse(preceded.getMessage().contains("54321"), preceded.getMessage());

        // The Triumph agent in a file is a second one, next to that of the plugin.
        final JavaExec twice = argumentFileTask(project, "twice", flag, "@own.txt");
        final GradleException duplicate = assertThrows(GradleException.class, () -> guard(twice, true));
        assertTrue(duplicate.getMessage().contains("requires the plugin-owned Triumph Reload agent exactly once"),
            duplicate.getMessage());

        // A file from an argument provider is read too.
        final JavaExec provided = argumentFileTask(project, "provided", flag);
        provided.getJvmArgumentProviders().add(() -> List.of("@tracer.txt"));
        assertThrows(GradleException.class, () -> guard(provided, false));
        guard(provided, true);

        // The launcher does not expand these: an escaped name, a single @, and a name after --disable-@files.
        final JavaExec literal = argumentFileTask(project, "literal", flag, "@@tracer.txt", "@", "--disable-@files",
            "@tracer.txt");
        assertEquals(List.of("-javaagent:test-agent.jar", "@tracer.txt", "@", "--disable-@files", "@tracer.txt", flag),
            TriumphReloadPlugin.launchJvmArguments(literal).subList(0, 6));

        // A file that can't be read fails the launch, as it fails the JVM.
        final JavaExec missing = argumentFileTask(project, "missing", flag, "@no-such-file.txt");
        final GradleException unreadable = assertThrows(GradleException.class,
            () -> TriumphReloadPlugin.launchJvmArguments(missing));
        assertTrue(unreadable.getMessage().contains(":missing: Triumph Reload can't check the JVM argument file"
            + " @no-such-file.txt, because it can't be read"), unreadable.getMessage());
    }

    /**
     * The check after the guard reads the argument files again. An action that ran after the guard can
     * name a file with an agent, and a file can change.
     */
    @Test
    void theCheckAfterTheGuardAlsoReadsArgumentFiles(@TempDir final Path directory) throws Exception {
        final Project project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        final Path file = java.nio.file.Files.writeString(directory.resolve("extra.txt"), "-Xmx512m\n");
        final JavaExec task = project.getTasks().register("run", JavaExec.class).get();
        final TriumphReloadPlugin.AgentOrderCheck check = new TriumphReloadPlugin.AgentOrderCheck(task);
        task.getJvmArgumentProviders().add(check);
        task.jvmArgs("@extra.txt");
        TriumphReloadPlugin.placeAgentFirst(task, "test-agent.jar");
        check.agentsChecked();
        assertEquals(List.of(), check.asArguments());

        java.nio.file.Files.writeString(file, "-Xmx512m\n-javaagent:/opt/late.jar=token=super-secret\n");
        final GradleException changed = assertThrows(GradleException.class, check::asArguments);
        assertTrue(changed.getMessage().contains("from [-javaagent:test-agent.jar] to [-javaagent:test-agent.jar,"
            + " -javaagent:/opt/late.jar=<hidden>]."), changed.getMessage());
        assertFalse(changed.getMessage().contains("super-secret"), changed.getMessage());

        java.nio.file.Files.writeString(file, "-Xmx512m\n");
        assertEquals(List.of(), check.asArguments());
        task.jvmArgs("@missing.txt");
        assertThrows(GradleException.class, check::asArguments);
    }

    private static JavaExec argumentFileTask(
        final Project project,
        final String name,
        final String flag,
        final String... jvmArguments
    ) {
        final JavaExec task = project.getTasks().register(name, JavaExec.class).get();
        task.jvmArgs((Object[]) jvmArguments);
        task.getJvmArgumentProviders().add(() -> List.of(flag));
        TriumphReloadPlugin.placeAgentFirst(task, "test-agent.jar");
        return task;
    }

    /** What the guard does with the launch of a task: the rules, and where a rejected agent comes from. */
    private static void guard(final JavaExec task, final boolean thirdPartyAgents) {
        final JvmArgumentFiles.Expansion launch = JvmArgumentFiles.expand(
            task.getPath(), rawLaunchArguments(task), task.getWorkingDir().toPath());
        try {
            TriumphReloadPlugin.validateRuntime(":bootRun", "JetBrains s.r.o.", 21, "jbr-21", launch.arguments(),
                "test-agent.jar", thirdPartyAgents);
        } catch (final GradleException invalid) {
            throw launch.explain(invalid);
        }
    }

    private static List<String> rawLaunchArguments(final JavaExec task) {
        final List<String> arguments = new java.util.ArrayList<>(task.getJvmArgs());
        task.getJvmArgumentProviders().forEach(provider -> provider.asArguments().forEach(arguments::add));
        return arguments;
    }

    @Test
    void classesAreCertifiedOnlyWhenEveryCompileTaskWasSatisfiedInTheBuild() {
        final var current = CompileTaskOutcomes.Outcome.CLASSES_CURRENT;
        final var noSource = CompileTaskOutcomes.Outcome.NO_SOURCE;
        final var skipped = CompileTaskOutcomes.Outcome.SKIPPED;

        // A Java project, a Grails project that compiles everything with Groovy, and one with both.
        assertEquals(null, blocker(List.of(), List.of(),
            outcomes(":compileJava", current)));
        assertEquals(null, blocker(List.of(), List.of(),
            outcomes(":compileJava", noSource, ":compileGroovy", current)));
        assertEquals(null, blocker(List.of(), List.of(),
            outcomes(":compileJava", current, ":compileGroovy", current)));

        // onlyIf { false } and enabled = false: the classes are those of earlier sources.
        assertEquals(":compileJava was skipped, because it is disabled or an onlyIf of it is false",
            blocker(List.of(), List.of(), outcomes(":compileJava", skipped)));
        assertEquals(":app:compileGroovy was skipped, because it is disabled or an onlyIf of it is false",
            blocker(List.of(), List.of(),
                outcomes(":app:compileJava", noSource, ":app:compileGroovy", skipped)));
        assertEquals(":compileJava was skipped, because it is disabled or an onlyIf of it is false",
            blocker(List.of(), List.of(),
                outcomes(":compileJava", skipped, ":compileGroovy", current)));
        // -x compileGroovy: the task never ran, so there is nothing to wait for.
        assertEquals("this build does not run :compileGroovy", blocker(
            List.of(":compileGroovy"), List.of(), outcomes(":compileJava", current)));
        // No report, no certificate.
        assertEquals("Gradle did not report how :compileJava ended",
            blocker(List.of(), List.of(), outcomes(":compileJava", null)));
        assertEquals(":compileJava failed", blocker(List.of(), List.of(),
            outcomes(":compileJava", CompileTaskOutcomes.Outcome.FAILED)));
        // No compiler produced the classes of the output directory.
        assertEquals("no compile task of this build had sources", blocker(
            List.of(), List.of(), outcomes(":compileJava", noSource, ":compileGroovy", noSource)));
        assertEquals("no compile task of this build had sources",
            blocker(List.of(), List.of(), new java.util.LinkedHashMap<>()));
    }

    /**
     * With failOnError = false, Gradle reports a compilation that failed as a task that succeeded, and
     * as up to date in the builds after it. So no outcome of such a task certifies its classes.
     */
    @Test
    void aCompileTaskThatDoesNotFailOnErrorsNeverCertifiesItsClasses() {
        final var current = CompileTaskOutcomes.Outcome.CLASSES_CURRENT;
        final String reason = "failOnError is false for :compileJava, so Gradle reports a failed compilation as a success";
        assertEquals(reason, blocker(
            List.of(), List.of(":compileJava"), outcomes(":compileJava", current)));
        assertEquals(reason, blocker(
            List.of(), List.of(":compileJava"), outcomes(":compileJava", current, ":compileGroovy", current)));
        assertEquals("failOnError is false for :app:compileJava and :app:compileGroovy, so Gradle reports a failed"
            + " compilation as a success", blocker(List.of(),
            List.of(":app:compileJava", ":app:compileGroovy"),
            outcomes(":app:compileJava", current, ":app:compileGroovy", current)));

        final Project project = ProjectBuilder.builder().build();
        project.getPluginManager().apply("groovy");
        final var java = (org.gradle.api.tasks.compile.JavaCompile) project.getTasks().getByName("compileJava");
        final var groovy = (org.gradle.api.tasks.compile.GroovyCompile) project.getTasks().getByName("compileGroovy");
        assertFalse(TriumphReloadPlugin.toleratesCompilationErrors(java));
        assertFalse(TriumphReloadPlugin.toleratesCompilationErrors(groovy));
        assertFalse(TriumphReloadPlugin.toleratesCompilationErrors(project.getTasks().getByName("classes")));

        java.getOptions().setFailOnError(false);
        assertTrue(TriumphReloadPlugin.toleratesCompilationErrors(java));
        // The Groovy task compiles Java sources too, and has the option once for each compiler.
        groovy.getOptions().setFailOnError(false);
        assertTrue(TriumphReloadPlugin.toleratesCompilationErrors(groovy));
        groovy.getOptions().setFailOnError(true);
        groovy.getGroovyOptions().setFailOnError(false);
        assertTrue(TriumphReloadPlugin.toleratesCompilationErrors(groovy));
        groovy.getGroovyOptions().setFailOnError(true);
        assertFalse(TriumphReloadPlugin.toleratesCompilationErrors(groovy));
    }

    /**
     * A build script can set failOnError to false in an action of the compile task. Only the record that
     * the task keeps with its classes then tells, also in a later build in which the task is up to date
     * or restored from the build cache.
     */
    @Test
    void classesAreCertifiedOnlyWithARecordThatTheirCompilerFailedOnErrors() {
        final var current = CompileTaskOutcomes.Outcome.CLASSES_CURRENT;
        final var noSource = CompileTaskOutcomes.Outcome.NO_SOURCE;
        final var strict = CompilerStrictness.Evidence.STRICT;
        final var lenient = CompilerStrictness.Evidence.LENIENT;
        final var missing = CompilerStrictness.Evidence.MISSING;

        assertEquals(null, TriumphReloadPlugin.compilationBlocker(List.of(), List.of(),
            outcomes(":compileJava", current), java.util.Map.of(":compileJava", strict)));
        assertEquals("failOnError was false when :compileJava last compiled, so Gradle reported a failed"
            + " compilation as a success", TriumphReloadPlugin.compilationBlocker(List.of(), List.of(),
            outcomes(":compileJava", current), java.util.Map.of(":compileJava", lenient)));
        assertEquals("failOnError was false when :app:compileGroovy last compiled, so Gradle reported a failed"
            + " compilation as a success", TriumphReloadPlugin.compilationBlocker(List.of(), List.of(),
            outcomes(":app:compileJava", current, ":app:compileGroovy", current),
            java.util.Map.of(":app:compileJava", strict, ":app:compileGroovy", lenient)));
        // No record, no certificate: for example the classes of a run that this plugin did not watch.
        assertEquals(":compileJava left no record that it compiled with failOnError",
            TriumphReloadPlugin.compilationBlocker(List.of(), List.of(),
                outcomes(":compileJava", current), java.util.Map.of(":compileJava", missing)));
        assertEquals(":compileJava left no record that it compiled with failOnError",
            TriumphReloadPlugin.compilationBlocker(List.of(), List.of(),
                outcomes(":compileJava", current), java.util.Map.of()));
        // A task without sources produced no classes, and Gradle removed its record with them.
        assertEquals(null, TriumphReloadPlugin.compilationBlocker(List.of(), List.of(),
            outcomes(":compileJava", noSource, ":compileGroovy", current),
            java.util.Map.of(":compileJava", missing, ":compileGroovy", strict)));
    }

    /** The service keeps what the samples of a running compile task saw, until the task runs again. */
    @Test
    void theOutcomesServiceRemembersACompilerThatToleratedErrorsWhileItRan() {
        final Project project = ProjectBuilder.builder().build();
        final CompileTaskOutcomes outcomes = project.getGradle().getSharedServices()
            .registerIfAbsent("outcomes", CompileTaskOutcomes.class, spec -> { }).get();

        assertFalse(outcomes.toleratedErrors(":compileJava", false));
        assertTrue(outcomes.toleratedErrors(":compileJava", true));
        // Restored by a later action of the task: the compiler ran in between.
        assertTrue(outcomes.toleratedErrors(":compileJava", false));
        assertFalse(outcomes.toleratedErrors(":compileGroovy", false));
        assertEquals(List.of(":compileJava"), outcomes.toleratedErrors(List.of(":compileJava", ":compileGroovy")));

        outcomes.forget(List.of(":compileJava"));
        assertEquals(List.of(), outcomes.toleratedErrors(List.of(":compileJava", ":compileGroovy")));
    }

    /** The record of a compile task is read as what it says, and as nothing when it says nothing. */
    @Test
    void aStrictnessRecordThatIsAbsentOrDamagedIsNoEvidence(@TempDir final Path directory)
        throws java.io.IOException {
        final Path record = directory.resolve("compileJava.strictness");
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(record));
        java.nio.file.Files.writeString(record, "strict");
        assertEquals(CompilerStrictness.Evidence.STRICT, CompilerStrictness.read(record));
        java.nio.file.Files.writeString(record, "lenient");
        assertEquals(CompilerStrictness.Evidence.LENIENT, CompilerStrictness.read(record));
        java.nio.file.Files.writeString(record, "");
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(record));
        java.nio.file.Files.write(record, new byte[] {(byte) 0xC3, (byte) 0x28});
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(record));
        assertEquals(CompilerStrictness.Evidence.MISSING, CompilerStrictness.read(directory));
    }

    /** As the build does when every compile task that produced classes recorded a strict compiler. */
    private static String blocker(
        final List<String> excluded,
        final List<String> lenient,
        final java.util.Map<String, CompileTaskOutcomes.Outcome> reported
    ) {
        final java.util.Map<String, CompilerStrictness.Evidence> evidence = new java.util.LinkedHashMap<>();
        reported.keySet().forEach(path -> evidence.put(path, CompilerStrictness.Evidence.STRICT));
        return TriumphReloadPlugin.compilationBlocker(excluded, lenient, reported, evidence);
    }

    private static java.util.Map<String, CompileTaskOutcomes.Outcome> outcomes(final Object... pathsAndOutcomes) {
        final java.util.Map<String, CompileTaskOutcomes.Outcome> outcomes = new java.util.LinkedHashMap<>();
        for (int index = 0; index < pathsAndOutcomes.length; index += 2) {
            outcomes.put((String) pathsAndOutcomes[index], (CompileTaskOutcomes.Outcome) pathsAndOutcomes[index + 1]);
        }
        return outcomes;
    }

    @Test
    void placesTheAgentBeforeTheAgentsThatTheBuildOrTheIdeAdded() {
        final Project project = ProjectBuilder.builder().build();
        final JavaExec task = project.getTasks().register("run", JavaExec.class).get();
        task.jvmArgs("-Xmx64m", "-javaagent:debugger-agent.jar", "-javaagent:opentelemetry-javaagent.jar=x");

        TriumphReloadPlugin.placeAgentFirst(task, "agent with spaces.jar");

        assertEquals(List.of("-javaagent:agent with spaces.jar", "-Xmx64m", "-javaagent:debugger-agent.jar",
            "-javaagent:opentelemetry-javaagent.jar=x"), task.getJvmArgs());
        // Running the guard again, as after a failed start in a continuous build, adds no second agent.
        TriumphReloadPlugin.placeAgentFirst(task, "agent with spaces.jar");
        assertEquals(4, task.getJvmArgs().size());

        // An agent argument of the build itself is left where it is, so that the guard can reject it.
        final JavaExec explicit = project.getTasks().register("explicit", JavaExec.class).get();
        explicit.jvmArgs("-javaagent:debugger-agent.jar", "-javaagent:own.jar");
        TriumphReloadPlugin.placeAgentFirst(explicit, "own.jar");
        assertEquals(List.of("-javaagent:debugger-agent.jar", "-javaagent:own.jar"), explicit.getJvmArgs());

        final JavaExec empty = project.getTasks().register("empty", JavaExec.class).get();
        TriumphReloadPlugin.placeAgentFirst(empty, "own.jar");
        assertEquals(List.of("-javaagent:own.jar"), empty.getJvmArgs());
    }

    /**
     * The plugin and the agent judge the same command line: the plugin before the JVM starts, the agent in it.
     * A launch that the plugin accepts must be one that the agent trusts, or every class edit silently
     * becomes a context rebuild.
     */
    @Test
    void pluginGuardAndAgentAgreeOnTheArgumentsOfTheRunTask(@TempDir final Path directory) throws Exception {
        final String agent = packagedAgent(directory).toString();
        final String own = "-javaagent:" + agent;
        final String ide = "-javaagent:" + emptyAgent(directory.resolve("debugger-agent.jar")) + "=file:/tmp/capture.props";
        final String tracer = "-javaagent:" + emptyAgent(directory.resolve("opentelemetry-javaagent.jar"));

        for (final List<String> buildAgents : List.of(
            List.<String>of(), List.of(ide), List.of(tracer), List.of(ide, tracer), List.of(tracer, ide))) {
            final List<String> produced = runTaskArguments(directory, buildAgents, agent);
            assertEquals(own, produced.stream().filter(argument -> argument.startsWith("-javaagent:")).findFirst()
                .orElseThrow(), produced.toString());
            assertEquals(1 + buildAgents.size(),
                produced.stream().filter(argument -> argument.startsWith("-javaagent:")).count(), produced.toString());
            assertTrue(produced.contains("-XX:+AllowEnhancedClassRedefinition"), produced.toString());

            final boolean thirdParty = buildAgents.contains(tracer);
            assertTrue(guardAccepts(produced, agent, thirdParty), produced.toString());
            assertTrue(com.triumphinteractive.reload.agent.TriumphAgent.soleStartupAgent(produced), produced.toString());
            assertEquals(java.util.Optional.empty(),
                com.triumphinteractive.reload.agent.TriumphAgent.startupArgumentsBlocker(produced));
            if (thirdParty) {
                assertFalse(guardAccepts(produced, agent, false), "a third-party agent still needs the opt-in");
            }

            // Every order of the same agents: the guard accepts exactly those that the agent trusts.
            final List<String> agents = produced.stream().filter(argument -> argument.startsWith("-javaagent:")).toList();
            final List<String> others = produced.stream().filter(argument -> !argument.startsWith("-javaagent:")).toList();
            for (final List<String> order : permutations(agents)) {
                final List<String> arguments = new java.util.ArrayList<>(others);
                arguments.addAll(order);
                final boolean trusted = com.triumphinteractive.reload.agent.TriumphAgent.soleStartupAgent(arguments);
                assertEquals(order.getFirst().equals(own), trusted, arguments.toString());
                assertEquals(trusted, guardAccepts(arguments, agent, true), arguments.toString());
            }
        }

        // The command line before the agent was placed first: the provider arguments follow those of the task.
        final List<String> appended = new java.util.ArrayList<>(runTaskArguments(directory, List.of(ide), agent));
        appended.remove(own);
        appended.add(own);
        assertFalse(guardAccepts(appended, agent, false));
        assertFalse(com.triumphinteractive.reload.agent.TriumphAgent.soleStartupAgent(appended));
    }

    private static List<String> runTaskArguments(final Path directory, final List<String> buildAgents, final String agent) {
        final Project project = ProjectBuilder.builder().withProjectDir(directory.resolve("project").toFile()).build();
        project.getPluginManager().apply(TriumphReloadPlugin.class);
        project.getExtensions().getByType(TriumphReloadExtension.class).getMainClass().set("example.Application");
        // bootRun gets the same argument provider and the same guard as this task.
        final JavaExec run = (JavaExec) project.getTasks().getByName("triumphReloadRun");
        run.systemProperty("spring.output.ansi.enabled", "always");
        run.jvmArgs("-Xmx256m");
        run.jvmArgs(buildAgents);
        TriumphReloadPlugin.placeAgentFirst(run, agent);
        return TriumphReloadPlugin.launchJvmArguments(run);
    }

    private static boolean guardAccepts(final List<String> arguments, final String agent, final boolean thirdPartyAgents) {
        try {
            TriumphReloadPlugin.validateRuntime(":bootRun", "JetBrains s.r.o.", 21, "jbr-21", arguments, agent,
                thirdPartyAgents);
            return true;
        } catch (final GradleException rejected) {
            return false;
        }
    }

    private static List<List<String>> permutations(final List<String> values) {
        if (values.size() <= 1) {
            return List.of(values);
        }
        final List<List<String>> permutations = new java.util.ArrayList<>();
        for (int index = 0; index < values.size(); index++) {
            final List<String> rest = new java.util.ArrayList<>(values);
            final String first = rest.remove(index);
            for (final List<String> tail : permutations(rest)) {
                final List<String> permutation = new java.util.ArrayList<>(List.of(first));
                permutation.addAll(tail);
                permutations.add(permutation);
            }
        }
        return permutations;
    }

    /** The agent jar of this build, or one with its manifest when the tests run from class directories. */
    private static Path packagedAgent(final Path directory) throws Exception {
        final Path location = Path.of(com.triumphinteractive.reload.agent.TriumphAgent.class.getProtectionDomain()
            .getCodeSource().getLocation().toURI());
        if (java.nio.file.Files.isRegularFile(location)) {
            return location;
        }
        final java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class",
            com.triumphinteractive.reload.agent.TriumphAgent.class.getName());
        final Path jar = directory.resolve("triumph-reload-agent.jar");
        try (var archive = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar), manifest)) {
            archive.finish();
        }
        return jar;
    }

    private static Path emptyAgent(final Path jar) throws Exception {
        final java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", "example.OtherAgent");
        try (var archive = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar), manifest)) {
            archive.finish();
        }
        return jar;
    }

    @Test
    void namesTheEnvironmentVariablesThatStartAnAgentBeforeTheCommandLine() {
        assertEquals(List.of(), TriumphReloadPlugin.environmentAgentVariables(java.util.Map.of()));
        assertEquals(List.of(), TriumphReloadPlugin.environmentAgentVariables(java.util.Map.of(
            "JAVA_TOOL_OPTIONS", "-Xmx1g -Dfile.encoding=UTF-8 -agentlib:jdwp=transport=dt_socket,server=y",
            "JDK_JAVA_OPTIONS", "--enable-preview",
            "OTHER", "-javaagent:ignored.jar")));
        assertEquals(List.of("JAVA_TOOL_OPTIONS"), TriumphReloadPlugin.environmentAgentVariables(java.util.Map.of(
            "JAVA_TOOL_OPTIONS", "-Xmx1g -javaagent:/opt/tracer/agent.jar=service")));
        assertEquals(List.of("JAVA_TOOL_OPTIONS"), TriumphReloadPlugin.environmentAgentVariables(java.util.Map.of(
            "JAVA_TOOL_OPTIONS", "\"-javaagent:C:\\tools\\agent.jar\"")));
        assertEquals(List.of("JDK_JAVA_OPTIONS"), TriumphReloadPlugin.environmentAgentVariables(java.util.Map.of(
            "JDK_JAVA_OPTIONS", "-agentpath:/opt/profiler/libprofiler.so")));
        assertEquals(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS"),
            TriumphReloadPlugin.environmentAgentVariables(java.util.Map.of(
                "JDK_JAVA_OPTIONS", "--patch-module=java.base=patch.jar",
                "JAVA_TOOL_OPTIONS", "-Xbootclasspath/a:boot.jar")));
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
