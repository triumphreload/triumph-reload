package com.triumphinteractive.reload.gradle;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JVM starts Java agents in command line order, and the Triumph agent only vouches for the loaded
 * classes when it started first. So {@code bootRun} must name it before the agents of the build script
 * and of the IDE, whenever those were added.
 */
final class AgentOrderFunctionalTest {
    @TempDir
    Path projectDirectory;

    @BeforeEach
    void writeConsumer() throws IOException {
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
            rootProject.name = 'agent-order-consumer'
            if (providers.gradleProperty('earlyAction').isPresent()) {
                // Stands for a root project that gives the tasks of its subprojects an action before they
                // apply their plugins. Such an action is registered before the guard, so it runs after it.
                def mode = providers.gradleProperty('earlyAction').get()
                gradle.beforeProject { project ->
                    def debugger = "-javaagent:${project.file('agents/debugger-agent.jar')}".toString()
                    project.tasks.withType(JavaExec).configureEach { task ->
                        task.doFirst {
                            if (mode == 'replace') {
                                task.jvmArgs = ['-Xms64m']
                            } else if (mode == 'prepend') {
                                task.jvmArgs = [debugger] + task.jvmArgs
                            } else if (mode == 'prependFile') {
                                // The same agent, in a file that the JVM reads among its arguments.
                                task.jvmArgs = ['@args/debugger.txt'] + task.jvmArgs
                            } else if (mode == 'allReplace') {
                                // setAllJvmArgs also removes every argument provider of the task.
                                task.allJvmArgs = ['-Xms64m']
                            } else if (mode == 'allPrepend') {
                                task.allJvmArgs = [debugger] + task.allJvmArgs
                            } else if (mode == 'allReplaceSwallowed' || mode == 'allPrependSwallowed') {
                                // A build that goes on when Gradle refuses the call half way.
                                def all = mode == 'allReplaceSwallowed' ? ['-Xms64m'] : [debugger] + task.allJvmArgs
                                try {
                                    task.allJvmArgs = all
                                } catch (IllegalStateException ignored) {
                                    println 'TESTKIT_SET_ALL_REFUSED'
                                }
                            } else if (mode.startsWith('clear')) {
                                // What setAllJvmArgs does to the argument providers, without that call.
                                def provided = task.jvmArgumentProviders.collectMany { it.asArguments() as List }
                                task.jvmArgumentProviders.clear()
                                if (mode == 'clearReplace') {
                                    task.jvmArgs = ['-Xms64m']
                                } else if (mode == 'clearPrepend') {
                                    task.jvmArgs = [debugger] + task.jvmArgs + provided
                                } else {
                                    task.jvmArgs = task.jvmArgs + provided + ['-Xms64m']
                                }
                            } else {
                                task.jvmArgs '-Xms64m'
                            }
                        }
                    }
                }
            }
            """.formatted(buildRoot, buildRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'com.triumphinteractive.reload'
                id 'org.springframework.boot' version '%s'
            }
            repositories {
                mavenCentral()
            }
            springBoot { mainClass = 'example.Application' }
            triumphReload {
                allowThirdPartyAgents = providers.gradleProperty('allowAgents').isPresent()
            }
            def tracer = "-javaagent:${file('agents/opentelemetry-javaagent.jar')}=service"
            def debugger = "-javaagent:${file('agents/debugger-agent.jar')}"
            tasks.named('bootRun') {
                // A tracer that the build script adds, before the plugin configures the task.
                if (providers.gradleProperty('tracer').isPresent()) {
                    jvmArgs '-Xmx128m', tracer
                }
            }
            if (providers.gradleProperty('ide').isPresent()) {
                // What the init script of an IDE does: it adds its agent once the task graph is ready.
                gradle.taskGraph.whenReady {
                    tasks.named('bootRun', JavaExec).get().doFirst { task -> task.jvmArgs = [debugger] + task.jvmArgs }
                }
            }
            if (providers.gradleProperty('ownAgentSecond').isPresent()) {
                // A build that names the Triumph agent itself, behind another one.
                gradle.taskGraph.whenReady {
                    tasks.named('bootRun', JavaExec).get().doFirst { task ->
                        def own = "-javaagent:${configurations.triumphReloadAgentClasspath.singleFile.absolutePath}"
                        task.jvmArgs = [debugger, own] + task.jvmArgs
                    }
                }
            }
            if (providers.gradleProperty('argFile').isPresent()) {
                // The JVM replaces such an argument by the options in the file, relative to its working directory.
                def argFile = "@args/${providers.gradleProperty('argFile').get()}.txt".toString()
                tasks.named('bootRun') { jvmArgs argFile }
            }
            if (providers.gradleProperty('argFileBeforeOwnAgent').isPresent()) {
                // A build that names the Triumph agent itself, behind a file with another agent.
                gradle.taskGraph.whenReady {
                    tasks.named('bootRun', JavaExec).get().doFirst { task ->
                        def own = "-javaagent:${configurations.triumphReloadAgentClasspath.singleFile.absolutePath}"
                        task.jvmArgs = ['@args/debugger.txt', own] + task.jvmArgs
                    }
                }
            }
            if (providers.gradleProperty('allJvmArgsConfigured').isPresent()) {
                // While the build is configured, Gradle accepts setAllJvmArgs. Here that is after the
                // plugin gave the task its check of the agents, and before it adds the arguments of the
                // engine (afterEvaluate). The call removes every argument provider that is there.
                tasks.named('bootRun') {
                    allJvmArgs = jvmArgs
                    println "TESTKIT_PROVIDERS_LEFT=${jvmArgumentProviders.size()}"
                }
            }
            if (providers.gradleProperty('allJvmArgsWhenReady').isPresent()) {
                // The same call once the task graph is ready also removes the arguments of the engine.
                gradle.taskGraph.whenReady {
                    def bootRun = tasks.named('bootRun', JavaExec).get()
                    bootRun.allJvmArgs = bootRun.jvmArgs
                }
            }
            if (providers.gradleProperty('toolOptions').isPresent()) {
                tasks.named('bootRun') { environment 'JAVA_TOOL_OPTIONS', '"' + debugger + '"' }
            }
            /** Adds an agent the way a convention plugin does. Gradle puts such arguments behind the jvmArgs. */
            class AgentArgument implements CommandLineArgumentProvider {
                @Input
                String agent

                @Override
                Iterable<String> asArguments() { [agent] }
            }
            if (providers.gradleProperty('providerAgent').isPresent()) {
                def agent = providers.gradleProperty('providerAgent').get() == 'tracer' ? tracer : debugger
                tasks.named('bootRun') { jvmArgumentProviders.add(new AgentArgument(agent: agent.toString())) }
            }
            if (providers.gradleProperty('scriptAction').isPresent()) {
                // An action that the build script registers while it is evaluated. That is after the plugins
                // block applied the plugin, and before afterEvaluate and the task graph.
                def mode = providers.gradleProperty('scriptAction').get()
                def agent = debugger.toString()
                tasks.named('bootRun') {
                    doFirst { task ->
                        if (mode == 'prepend') {
                            task.jvmArgs = [agent] + task.jvmArgs
                        } else {
                            // Replaces every JVM argument, the Triumph agent included if it were there already.
                            task.jvmArgs = ['-Xms64m']
                        }
                    }
                }
            }
            """.formatted(springBoot));
        final Path sourceDirectory = Files.createDirectories(projectDirectory.resolve("src/main/java/example"));
        Files.writeString(sourceDirectory.resolve("Application.java"), """
            package example;
            import java.lang.management.ManagementFactory;
            import java.util.List;
            /** Reports the agents of this JVM in command line order, and what the Triumph agent made of them. */
            public class Application {
                public static void main(String[] args) throws Exception {
                    final List<String> agents = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                        .filter(argument -> argument.startsWith("-javaagent:"))
                        .map(argument -> argument.substring("-javaagent:".length()).split("=", 2)[0].replace('\\\\', '/'))
                        .map(path -> path.substring(path.lastIndexOf('/') + 1).replaceAll("-[0-9].*\\\\.jar$", ".jar"))
                        .toList();
                    System.out.println("TESTKIT_AGENTS=" + agents);
                    System.out.println("TESTKIT_XMS=" + ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                        .filter(argument -> argument.startsWith("-Xms")).toList());
                    System.out.println("TESTKIT_XMX=" + ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                        .filter(argument -> argument.startsWith("-Xmx")).toList());
                    System.out.println("TESTKIT_ARGFILE=" + System.getProperty("example.argfile"));
                    System.out.println("TESTKIT_STARTED=" + System.getProperty("example.agents.started"));
                    System.out.println("TESTKIT_BLOCKER=" + Class.forName(
                        "com.triumphinteractive.reload.agent.TriumphAgent").getMethod("startupEvidenceBlocker").invoke(null));
                    System.out.println("TESTKIT_PROVENANCE_FILE=" + System.getProperty("triumph.reload.provenance-file"));
                }
            }
            """);
        Files.writeString(sourceDirectory.resolve("OtherAgent.java"), """
            package example;
            /** Stands for the agent of an IDE or a tracer. It records that it ran, and in which order. */
            public class OtherAgent {
                public static void premain(String arguments, java.lang.instrument.Instrumentation instrumentation) {
                    boolean triumphFirst;
                    try {
                        triumphFirst = (Boolean) Class.forName(
                            "com.triumphinteractive.reload.agent.InstrumentationHolder").getMethod("isAvailable").invoke(null);
                    } catch (ClassNotFoundException notStarted) {
                        // The JVM puts the jar of an agent on the class path when it starts that agent.
                        triumphFirst = false;
                    } catch (ReflectiveOperationException failure) {
                        throw new IllegalStateException(failure);
                    }
                    System.setProperty("example.agents.started", System.getProperty("example.agents.started", "")
                        + (triumphFirst ? "after-triumph;" : "before-triumph;"));
                }
            }
            """);
        final Path agents = Files.createDirectories(projectDirectory.resolve("agents"));
        for (final String name : List.of("opentelemetry-javaagent.jar", "debugger-agent.jar")) {
            final Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            // The class comes from the class path of the application, so the jar needs no content.
            manifest.getMainAttributes().putValue("Premain-Class", "example.OtherAgent");
            try (JarOutputStream archive = new JarOutputStream(Files.newOutputStream(agents.resolve(name)), manifest)) {
                archive.finish();
            }
        }
        // Argument files of the JVM. A backslash is an escape inside their quotes, so the paths have none.
        final Path arguments = Files.createDirectories(projectDirectory.resolve("args"));
        final String agentDirectory = agents.toAbsolutePath().toString().replace('\\', '/');
        Files.writeString(arguments.resolve("benign.txt"), """
            # No agent: a heap size and a property with a space.
            -Xmx512m "-Dexample.argfile=two words"
            """);
        Files.writeString(arguments.resolve("tracer.txt"),
            "\"-javaagent:" + agentDirectory + "/opentelemetry-javaagent.jar=token-s3cr3t\"\n");
        Files.writeString(arguments.resolve("debugger.txt"), "\"-javaagent:" + agentDirectory + "/debugger-agent.jar\"\n");
        Files.writeString(arguments.resolve("competing.txt"), "\"-javaagent:" + agentDirectory + "/jrebel.jar\"\n");
    }

    @Test
    void triumphAgentIsFirstOnTheCommandLineBeforeBuildAndIdeAgents() throws IOException {
        final String alone = run("bootRun");
        assertTrue(alone.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), alone);
        assertTrue(alone.contains("TESTKIT_BLOCKER=Optional.empty"), alone);
        // The engine is told where the build keeps the record of the compilation, outside the class output.
        final Path provenance = Path.of(alone.lines().filter(line -> line.startsWith("TESTKIT_PROVENANCE_FILE="))
            .findFirst().orElseThrow().substring("TESTKIT_PROVENANCE_FILE=".length()));
        assertTrue(Files.isSameFile(projectDirectory.resolve("build/tmp/triumphReload/compilation.provenance"), provenance),
            provenance.toString());
        assertFalse(Files.exists(projectDirectory.resolve("build/classes/java/main/.triumph-reload-provenance")));

        // The build script adds a tracer to jvmArgs. Arguments of the plugin's provider would follow it.
        final String tracer = run("bootRun", "-Ptracer=true", "-PallowAgents=true");
        assertTrue(tracer.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, opentelemetry-javaagent.jar]"), tracer);
        assertTrue(tracer.contains("TESTKIT_STARTED=after-triumph;"), tracer);
        assertTrue(tracer.contains("TESTKIT_BLOCKER=Optional.empty"), tracer);

        // The IDE adds its agent in front of the others, after the plugin configured the task.
        final String ide = run("bootRun", "-Pide=true");
        assertTrue(ide.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, debugger-agent.jar]"), ide);
        assertTrue(ide.contains("TESTKIT_STARTED=after-triumph;"), ide);
        assertTrue(ide.contains("TESTKIT_BLOCKER=Optional.empty"), ide);

        final String both = run("bootRun", "-Pide=true", "-Ptracer=true", "-PallowAgents=true");
        assertTrue(both.contains(
            "TESTKIT_AGENTS=[triumph-reload-agent.jar, debugger-agent.jar, opentelemetry-javaagent.jar]"), both);
        assertTrue(both.contains("TESTKIT_STARTED=after-triumph;after-triumph;"), both);
        assertTrue(both.contains("TESTKIT_BLOCKER=Optional.empty"), both);

        // The same from the configuration cache, stored and reused.
        for (final String cacheState : List.of("Configuration cache entry stored.", "Reusing configuration cache.")) {
            final String cached = run("bootRun", "-Ptracer=true", "-PallowAgents=true", "--configuration-cache");
            assertTrue(cached.contains(cacheState), cached);
            assertTrue(cached.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, opentelemetry-javaagent.jar]"), cached);
            assertTrue(cached.contains("TESTKIT_BLOCKER=Optional.empty"), cached);
        }
    }

    /**
     * Gradle starts the JVM with the jvmArgs of the task before the arguments of its providers, although
     * getAllJvmArgs() lists the providers first. An agent from a provider therefore starts after the
     * Triumph agent, and the guard must not take it for an earlier one.
     */
    @Test
    void anAgentFromAnArgumentProviderStartsAfterTheTriumphAgentAndPassesTheGuard() {
        final String allowed = run("bootRun", "-PproviderAgent=debugger");
        assertTrue(allowed.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, debugger-agent.jar]"), allowed);
        assertTrue(allowed.contains("TESTKIT_STARTED=after-triumph;"), allowed);
        assertTrue(allowed.contains("TESTKIT_BLOCKER=Optional.empty"), allowed);

        // The agents of the jvmArgs come first on the command line, those of the providers after them.
        final String both = run("bootRun", "-PproviderAgent=debugger", "-Ptracer=true", "-PallowAgents=true");
        assertTrue(both.contains(
            "TESTKIT_AGENTS=[triumph-reload-agent.jar, opentelemetry-javaagent.jar, debugger-agent.jar]"), both);
        assertTrue(both.contains("TESTKIT_STARTED=after-triumph;after-triumph;"), both);
        assertTrue(both.contains("TESTKIT_BLOCKER=Optional.empty"), both);

        final String optedIn = run("bootRun", "-PproviderAgent=tracer", "-PallowAgents=true");
        assertTrue(optedIn.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, opentelemetry-javaagent.jar]"), optedIn);
        assertTrue(optedIn.contains("TESTKIT_BLOCKER=Optional.empty"), optedIn);

        // A provider is no way around the opt-in for third-party agents, and its options are not printed.
        final String thirdParty = ConsumerBuild.runner(projectDirectory, "bootRun", "-PproviderAgent=tracer", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(thirdParty.contains("found third-party Java agents alongside Triumph Reload: [-javaagent:"), thirdParty);
        assertTrue(thirdParty.contains("opentelemetry-javaagent.jar=<hidden>]"), thirdParty);
        assertFalse(thirdParty.contains("TESTKIT_AGENTS"), thirdParty);

        // The same from the configuration cache, stored and reused.
        for (final String cacheState : List.of("Configuration cache entry stored.", "Reusing configuration cache.")) {
            final String cached = run("bootRun", "-PproviderAgent=debugger", "--configuration-cache");
            assertTrue(cached.contains(cacheState), cached);
            assertTrue(cached.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, debugger-agent.jar]"), cached);
            assertTrue(cached.contains("TESTKIT_BLOCKER=Optional.empty"), cached);
        }
    }

    /**
     * Gradle runs the doFirst actions of a task in the reverse order of their registration. The guard is
     * registered when the plugin is applied, so the actions of the build script run before it.
     */
    @Test
    void anActionOfTheBuildScriptCanNeitherPrecedeNorDropTheTriumphAgent() {
        // Case A: the action puts an agent in front of the JVM arguments.
        final String prepended = run("bootRun", "-PscriptAction=prepend");
        assertTrue(prepended.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, debugger-agent.jar]"), prepended);
        assertTrue(prepended.contains("TESTKIT_STARTED=after-triumph;"), prepended);
        assertTrue(prepended.contains("TESTKIT_BLOCKER=Optional.empty"), prepended);

        // Case B: the action replaces the JVM arguments. The agent is added to what it left.
        final String replaced = run("bootRun", "-PscriptAction=replace");
        assertTrue(replaced.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), replaced);
        assertTrue(replaced.contains("TESTKIT_XMS=[-Xms64m]"), replaced);
        assertTrue(replaced.contains("TESTKIT_BLOCKER=Optional.empty"), replaced);

        // Case C: the IDE registers its action once the task graph is ready, alone and next to the script.
        final String ide = run("bootRun", "-Pide=true");
        assertTrue(ide.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, debugger-agent.jar]"), ide);
        assertTrue(ide.contains("TESTKIT_BLOCKER=Optional.empty"), ide);
        // The action of the IDE runs first and that of the script replaces its arguments. Either way the
        // Triumph agent is there, and first.
        final String ideThenReplaced = run("bootRun", "-Pide=true", "-PscriptAction=replace");
        assertTrue(ideThenReplaced.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), ideThenReplaced);
        assertTrue(ideThenReplaced.contains("TESTKIT_BLOCKER=Optional.empty"), ideThenReplaced);

        // The same from the configuration cache, stored and reused.
        for (final String action : List.of("prepend", "replace")) {
            for (final String cacheState : List.of("Configuration cache entry stored.", "Reusing configuration cache.")) {
                final String cached = run("bootRun", "-PscriptAction=" + action, "--configuration-cache");
                assertTrue(cached.contains(cacheState), cached);
                assertTrue(cached.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar"
                    + (action.equals("prepend") ? ", debugger-agent.jar]" : "]")), cached);
                assertTrue(cached.contains("TESTKIT_BLOCKER=Optional.empty"), cached);
            }
        }
    }

    /**
     * An action that was registered before the plugin was applied still runs after the guard. It can't be
     * reordered, so the launch fails when it changed the agents, instead of starting without the Triumph
     * agent or with another agent in front of it.
     */
    @Test
    void anActionRegisteredBeforeThePluginCannotSilentlyChangeTheAgents() {
        final String replaced = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=replace", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(replaced.contains(":bootRun: the Java agents of the task changed after Triumph Reload put its"
            + " agent first and checked them, from [-javaagent:"), replaced);
        assertTrue(replaced.contains(".jar] to []. An action of the task (doFirst) that was registered before the"
            + " Triumph Reload plugin was applied runs after that check."), replaced);
        assertFalse(replaced.contains("TESTKIT_AGENTS"), "the application must not start: " + replaced);

        final String prepended = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=prepend", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(prepended.contains(":bootRun: the Java agents of the task changed after Triumph Reload put its"
            + " agent first and checked them, from [-javaagent:"), prepended);
        assertTrue(prepended.contains("debugger-agent.jar, -javaagent:"), prepended);
        assertFalse(prepended.contains("TESTKIT_AGENTS"), "the application must not start: " + prepended);

        // Such an action may still change other JVM arguments.
        final String appended = run("bootRun", "-PearlyAction=append");
        assertTrue(appended.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), appended);
        assertTrue(appended.contains("TESTKIT_XMS=[-Xms64m]"), appended);
        assertTrue(appended.contains("TESTKIT_BLOCKER=Optional.empty"), appended);
    }

    /**
     * setAllJvmArgs(...) removes the argument providers of a task. One of them compares the agents when
     * Gradle builds the command line, so an action that was registered before the plugin was applied
     * could drop the Triumph agent and that comparison in one call. No such launch may start.
     *
     * <p>Gradle 9.9.4 refuses the call on a task that is running: the debug options of the task are
     * final by then, and it fails before it reaches the argument providers. The first cases therefore
     * only require that the launch fails, whoever stops it, so they hold for a Gradle that accepts the
     * call too. {@link #anEarlyActionThatClearsTheArgumentProvidersCannotRemoveTheCheckOfTheAgents} is the
     * same removal in a way that Gradle 9.9.4 accepts.</p>
     */
    @Test
    void anEarlyActionThatSetsAllJvmArgumentsCannotRemoveTheCheckOfTheAgents() {
        // It replaces every JVM argument, or keeps them and puts another agent before the Triumph agent.
        for (final String action : List.of("allReplace", "allPrepend")) {
            for (final String cacheState : List.of("", "Configuration cache entry stored.", "Reusing configuration cache.")) {
                final String failed = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=" + action,
                    cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache", "--stacktrace")
                    .forwardOutput().buildAndFail().getOutput();
                assertTrue(failed.contains(cacheState), failed);
                assertTrue(failed.contains("Execution failed for task ':bootRun'"), failed);
                assertFalse(failed.contains("TESTKIT_AGENTS"), "the application must not start: " + failed);
            }
        }

        // A build that ignores the refusal of Gradle is left with fewer JVM arguments. The check is still
        // among the argument providers then, and it compares.
        for (final String action : List.of("allReplaceSwallowed", "allPrependSwallowed")) {
            final String swallowed = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=" + action,
                "--stacktrace").forwardOutput().buildAndFail().getOutput();
            if (swallowed.contains("TESTKIT_SET_ALL_REFUSED")) {
                assertTrue(swallowed.contains(":bootRun: the Java agents of the task changed after Triumph Reload put"
                    + " its agent first and checked them, from [-javaagent:"), swallowed);
            }
            assertTrue(swallowed.contains("Execution failed for task ':bootRun'"), swallowed);
            assertFalse(swallowed.contains("TESTKIT_AGENTS"), "the application must not start: " + swallowed);
        }

        // While the build is configured, Gradle accepts the call, and the check is gone before the task
        // starts. The guard puts one back, so a launch that is in order still starts,
        final String configured = run("bootRun", "-PallJvmArgsConfigured=true");
        assertTrue(configured.contains("TESTKIT_PROVIDERS_LEFT=0"), configured);
        assertTrue(configured.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), configured);
        assertTrue(configured.contains("TESTKIT_BLOCKER=Optional.empty"), configured);

        // and an early action that changes the agents after the guard is still noticed.
        for (final String cacheState : List.of("", "Configuration cache entry stored.", "Reusing configuration cache.")) {
            final String changed = ConsumerBuild.runner(projectDirectory, "bootRun", "-PallJvmArgsConfigured=true",
                "-PearlyAction=prepend", cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache",
                "--stacktrace").forwardOutput().buildAndFail().getOutput();
            assertTrue(changed.contains(cacheState), changed);
            assertTrue(changed.contains(":bootRun: the Java agents of the task changed after Triumph Reload put its"
                + " agent first and checked them, from [-javaagent:"), changed);
            assertTrue(changed.contains("debugger-agent.jar, -javaagent:"), changed);
            assertFalse(changed.contains("TESTKIT_AGENTS"), "the application must not start: " + changed);
        }

        // When the call comes after the plugin added the arguments of the engine, those are gone too, and
        // the guard itself refuses the launch.
        final String stripped = ConsumerBuild.runner(projectDirectory, "bootRun", "-PallJvmArgsWhenReady=true",
            "--stacktrace").forwardOutput().buildAndFail().getOutput();
        assertTrue(stripped.contains(":bootRun requires -XX:+AllowEnhancedClassRedefinition"), stripped);
        assertFalse(stripped.contains("TESTKIT_AGENTS"), "the application must not start: " + stripped);
    }

    /**
     * An action can also remove the argument providers of a task directly, and Gradle 9.9.4 accepts that
     * while the task runs. The check that compares the agents is one of them. An action that was
     * registered before the plugin was applied runs after the guard, so it could drop the Triumph agent
     * and that comparison together. The check before the launch is a task action, which stays.
     */
    @Test
    void anEarlyActionThatClearsTheArgumentProvidersCannotRemoveTheCheckOfTheAgents() {
        final List<String> cacheStates = List.of("", "Configuration cache entry stored.", "Reusing configuration cache.");

        // It replaces every JVM argument: the Triumph agent and the arguments of the engine are gone.
        for (final String cacheState : cacheStates) {
            final String replaced = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=clearReplace",
                cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache", "--stacktrace")
                .forwardOutput().buildAndFail().getOutput();
            assertTrue(replaced.contains(cacheState), replaced);
            assertTrue(replaced.contains(":bootRun: the JVM argument providers of the task were removed after Triumph"
                + " Reload checked its Java agents, as setAllJvmArgs(...) and jvmArgumentProviders.clear() do"), replaced);
            assertTrue(replaced.contains("registered before the Triumph Reload plugin was applied runs after that check."),
                replaced);
            assertTrue(replaced.contains(":bootRun requires -XX:+AllowEnhancedClassRedefinition"), replaced);
            assertFalse(replaced.contains("TESTKIT_AGENTS"), "the application must not start: " + replaced);
        }

        // It keeps the arguments, and puts another agent before the Triumph agent.
        for (final String cacheState : cacheStates) {
            final String prepended = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=clearPrepend",
                cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache", "--stacktrace")
                .forwardOutput().buildAndFail().getOutput();
            assertTrue(prepended.contains(cacheState), prepended);
            assertTrue(prepended.contains("were removed after Triumph Reload checked its Java agents, as"
                + " setAllJvmArgs(...) and jvmArgumentProviders.clear() do"), prepended);
            assertTrue(prepended.contains(":bootRun requires the Triumph Reload agent to be the first -javaagent, but"
                + " [-javaagent:"), prepended);
            assertTrue(prepended.contains("debugger-agent.jar] precede it."), prepended);
            assertFalse(prepended.contains("TESTKIT_AGENTS"), "the application must not start: " + prepended);
        }

        // It keeps every argument and adds one that is no agent. That is still a reload launch.
        for (final String cacheState : cacheStates) {
            final String appended = run("bootRun", "-PearlyAction=clearAppend",
                cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache");
            assertTrue(appended.contains(cacheState), appended);
            assertTrue(appended.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), appended);
            assertTrue(appended.contains("TESTKIT_XMS=[-Xms64m]"), appended);
            assertTrue(appended.contains("TESTKIT_BLOCKER=Optional.empty"), appended);
        }
    }

    /**
     * The JVM replaces an argument file (@file) among its arguments by the options in the file. An agent
     * in it is an agent of the launch, although no argument of the task names it.
     */
    @Test
    void anAgentInAnArgumentFileIsCheckedAndOrderedLikeAnAgentOfTheTask() {
        // A file without an agent is none of the plugin's business, also from the configuration cache.
        for (final String cacheState : List.of("", "Configuration cache entry stored.", "Reusing configuration cache.")) {
            final String benign = run("bootRun", "-PargFile=benign",
                cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache");
            assertTrue(benign.contains(cacheState), benign);
            assertTrue(benign.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar]"), benign);
            assertTrue(benign.contains("TESTKIT_XMX=[-Xmx512m]"), benign);
            assertTrue(benign.contains("TESTKIT_ARGFILE=two words"), benign);
            assertTrue(benign.contains("TESTKIT_BLOCKER=Optional.empty"), benign);
        }

        // With the opt-in, the agent of the file starts after the Triumph agent, as the JVM itself reports.
        final String optedIn = run("bootRun", "-PargFile=tracer", "-PallowAgents=true");
        assertTrue(optedIn.contains("TESTKIT_AGENTS=[triumph-reload-agent.jar, opentelemetry-javaagent.jar]"), optedIn);
        assertTrue(optedIn.contains("TESTKIT_STARTED=after-triumph;"), optedIn);
        assertTrue(optedIn.contains("TESTKIT_BLOCKER=Optional.empty"), optedIn);

        // Without it the launch fails. The message names the file, and never the options of the agent.
        for (final String cacheState : List.of("", "Configuration cache entry stored.", "Reusing configuration cache.")) {
            final String thirdParty = ConsumerBuild.runner(projectDirectory, "bootRun", "-PargFile=tracer", "--stacktrace",
                cacheState.isEmpty() ? "--no-configuration-cache" : "--configuration-cache")
                .forwardOutput().buildAndFail().getOutput();
            assertTrue(thirdParty.contains(cacheState), thirdParty);
            assertTrue(thirdParty.contains("found third-party Java agents alongside Triumph Reload: [-javaagent:"),
                thirdParty);
            assertTrue(thirdParty.contains("opentelemetry-javaagent.jar=<hidden>]"), thirdParty);
            assertTrue(thirdParty.contains("Java agent options come from @args/tracer.txt."), thirdParty);
            assertFalse(thirdParty.contains("token-s3cr3t"), thirdParty);
            assertFalse(thirdParty.contains("TESTKIT_AGENTS"), "the application must not start: " + thirdParty);
        }

        // A competing reload agent is rejected even with the opt-in.
        final String competing = ConsumerBuild.runner(projectDirectory, "bootRun", "-PargFile=competing",
            "-PallowAgents=true", "--stacktrace").forwardOutput().buildAndFail().getOutput();
        assertTrue(competing.contains(":bootRun does not permit competing reload agents: [-javaagent:"), competing);
        assertTrue(competing.contains("jrebel.jar]"), competing);
        assertFalse(competing.contains("TESTKIT_AGENTS"), competing);

        // The agent of a file that precedes the Triumph agent would start first.
        final String earlier = ConsumerBuild.runner(projectDirectory, "bootRun", "-PargFileBeforeOwnAgent=true",
            "--stacktrace").forwardOutput().buildAndFail().getOutput();
        assertTrue(earlier.contains(":bootRun requires the Triumph Reload agent to be the first -javaagent, but"
            + " [-javaagent:"), earlier);
        assertTrue(earlier.contains("debugger-agent.jar] precede it."), earlier);
        assertTrue(earlier.contains("Java agent options come from @args/debugger.txt."), earlier);
        assertFalse(earlier.contains("TESTKIT_AGENTS"), earlier);

        // The same file, named by an action that runs after the guard: the check before the launch reads it.
        final String late = ConsumerBuild.runner(projectDirectory, "bootRun", "-PearlyAction=prependFile", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(late.contains(":bootRun: the Java agents of the task changed after Triumph Reload put its"
            + " agent first and checked them, from [-javaagent:"), late);
        assertTrue(late.contains("debugger-agent.jar, -javaagent:"), late);
        assertFalse(late.contains("TESTKIT_AGENTS"), late);

        // A file that can't be read can't be checked. The JVM would not start with it either.
        final String missing = ConsumerBuild.runner(projectDirectory, "bootRun", "-PargFile=missing", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(missing.contains(":bootRun: Triumph Reload can't check the JVM argument file @args/missing.txt,"
            + " because it can't be read"), missing);
        assertFalse(missing.contains("TESTKIT_AGENTS"), missing);
    }

    @Test
    void anAgentBeforeTheTriumphAgentFailsTheGuardBeforeTheApplicationStarts() {
        final String rejected = ConsumerBuild.runner(projectDirectory, "bootRun", "-PownAgentSecond=true", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();

        assertTrue(rejected.contains(":bootRun requires the Triumph Reload agent to be the first -javaagent, but [-javaagent:"),
            rejected);
        assertTrue(rejected.contains("debugger-agent.jar] precede it."), rejected);
        assertTrue(rejected.contains("the plugin adds it in the first position itself"), rejected);
        assertFalse(rejected.contains("TESTKIT_AGENTS"), "the application must not start: " + rejected);

        // A third-party agent still needs its opt-in, wherever it is.
        final String thirdParty = ConsumerBuild.runner(projectDirectory, "bootRun", "-Ptracer=true", "--stacktrace")
            .forwardOutput().buildAndFail().getOutput();
        assertTrue(thirdParty.contains("found third-party Java agents alongside Triumph Reload"), thirdParty);
        assertFalse(thirdParty.contains("TESTKIT_AGENTS"), thirdParty);
    }

    @Test
    void anAgentFromJavaToolOptionsIsReportedByTheBuildAndByTheAgent() {
        final String output = run("bootRun", "-PtoolOptions=true");

        // The command line is in order, and the agent of the environment still starts first.
        assertTrue(output.contains("TESTKIT_AGENTS=[debugger-agent.jar, triumph-reload-agent.jar]"), output);
        assertTrue(output.contains("TESTKIT_STARTED=before-triumph;"), output);
        assertTrue(output.contains(":bootRun: JAVA_TOOL_OPTIONS adds a Java agent or a JVM startup option that takes"
            + " effect before the Triumph Reload agent."), output);
        assertTrue(output.contains("TESTKIT_BLOCKER=Optional[another Java agent starts before the Triumph agent"
            + " (-javaagent:"), output);
        assertEquals(1, output.split("live definition evidence is UNKNOWN", -1).length - 1, output);
    }

    private String run(final String... arguments) {
        final String[] all = java.util.Arrays.copyOf(arguments, arguments.length + 1);
        all[arguments.length] = "--stacktrace";
        return ConsumerBuild.runner(projectDirectory, all).forwardOutput().build().getOutput();
    }
}
