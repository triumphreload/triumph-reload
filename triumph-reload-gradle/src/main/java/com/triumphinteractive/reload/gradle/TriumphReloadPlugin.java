package com.triumphinteractive.reload.gradle;

import org.gradle.api.Action;
import org.gradle.api.Describable;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.Directory;
import org.gradle.api.file.RegularFile;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.compile.GroovyCompile;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.build.event.BuildEventsListenerRegistry;
import org.gradle.jvm.toolchain.JavaInstallationMetadata;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.jvm.toolchain.JvmVendorSpec;
import org.gradle.process.CommandLineArgumentProvider;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import com.triumphinteractive.reload.agent.TriumphAgent;
import com.triumphinteractive.reload.core.SourceRootsProperty;
import com.triumphinteractive.reload.engine.CompilationProvenance;
import com.triumphinteractive.reload.watch.WatcherConfig;

/**
 * Adds convention-based Triumph Reload development tasks to a Java application project.
 */
public final class TriumphReloadPlugin implements Plugin<Project> {
    private static final String AGENT_CONFIGURATION = "triumphReloadAgent";
    private static final String AGENT_CLASSPATH_CONFIGURATION = "triumphReloadAgentClasspath";
    private static final String RUNTIME_CONFIGURATION = "triumphReloadRuntime";
    private static final String RUNTIME_CLASSPATH_CONFIGURATION = "triumphReloadRuntimeClasspath";
    private static final String ENHANCED_REDEFINITION_FLAG = "-XX:+AllowEnhancedClassRedefinition";
    private static final String JAVA_AGENT_OPTION = "-javaagent:";
    private static final String PROVENANCE_SNAPSHOT = "tmp/triumphReload/provenance-source.snapshot";
    private static final String PROVENANCE_MARKER = "tmp/triumphReload/compilation.provenance";
    /** Where each compile task records whether it failed on errors, see {@link CompilerStrictness}. */
    private static final String COMPILER_STRICTNESS = "tmp/triumphReload/%s.strictness";
    private static final List<String> JVM_OPTION_VARIABLES = List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS");
    /** Gradle reports the end of a task within milliseconds. Without a report, the classes are not certified. */
    private static final Duration COMPILE_OUTCOME_TIMEOUT = Duration.ofSeconds(5);
    private static final List<String> GRAILS_APP_PLUGINS = List.of(
        "org.apache.grails.gradle.grails-app",
        "org.apache.grails.gradle.grails-web");
    private static final String FOOJAY_SETUP = "Apply `plugins { id 'org.gradle.toolchains.foojay-resolver-convention' "
        + "version '1.0.0' }` in settings.gradle. See "
        + "https://docs.gradle.org/current/userguide/toolchains.html#sub:download_repositories";

    /**
     * Applies the Java conventions, reload tasks, and dependency requirements to the target project.
     *
     * @param project the project receiving Triumph Reload support
     */
    @Override
    public void apply(final Project project) {
        project.getPluginManager().apply("java");
        final JavaPluginExtension javaExtension = project.getExtensions().getByType(JavaPluginExtension.class);
        final SourceSet main = javaExtension.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        final TriumphReloadExtension extension = project.getExtensions().create(
            "triumphReload", TriumphReloadExtension.class);
        configureDefaults(project, main, extension);
        configureCompilationProvenance(project, main, extension);
        project.getPluginManager().withPlugin("application", ignored -> extension.getMainClass().convention(
            project.getExtensions().getByType(JavaApplication.class).getMainClass()));

        final Configuration agent = project.getConfigurations().dependencyScope(AGENT_CONFIGURATION).get();
        final Configuration agentClasspath = project.getConfigurations().resolvable(AGENT_CLASSPATH_CONFIGURATION,
            configuration -> configuration.extendsFrom(agent)).get();
        project.getDependencies().add(AGENT_CONFIGURATION, agentDependency(project));
        final Configuration runtime = project.getConfigurations().dependencyScope(RUNTIME_CONFIGURATION).get();
        final Configuration runtimeClasspath = project.getConfigurations().resolvable(RUNTIME_CLASSPATH_CONFIGURATION,
            configuration -> configuration.extendsFrom(runtime)).get();
        project.getDependencies().add(RUNTIME_CONFIGURATION, engineDependency(project));
        final Provider<JavaLauncher> jbrLauncher = requiredJbrLauncher(project, extension);
        final AtomicBoolean reporting = new AtomicBoolean(false);
        final AtomicBoolean grailsConfigured = new AtomicBoolean(false);
        for (final String grailsPluginId : GRAILS_APP_PLUGINS) {
            project.getPluginManager().withPlugin(grailsPluginId, ignored -> {
                if (grailsConfigured.compareAndSet(false, true)) {
                    configureGrailsConventions(project, main, extension);
                }
            });
        }
        project.getPluginManager().withPlugin("org.springframework.boot", ignored -> {
            guardBootRun(project, extension, agentJarPath(project, agentClasspath));
            configureBootRun(project, extension, agentClasspath, runtimeClasspath, jbrLauncher, reporting);
            project.afterEvaluate(evaluated -> {
                if (!hasGrailsAppPlugin(evaluated)) {
                    configureSpringConventions(evaluated, extension);
                }
            });
        });
        final Provider<String> agentJarPath = agentJarPath(project, agentClasspath);

        project.getTasks().register("triumphReloadRun", JavaExec.class, task -> {
            task.setGroup("application");
            task.setDescription("Runs the application with the Triumph Reload agent and development engine.");
            task.dependsOn(agentClasspath, runtimeClasspath, main.getClassesTaskName());
            task.getMainClass().set(TriumphReloadLauncher.class.getName());
            // As with Spring Boot's optimized launch, favor short development cycles over peak throughput.
            if (project.getProviders().gradleProperty("triumph.optimizedLaunch").map(Boolean::parseBoolean)
                .getOrElse(true)) {
                task.jvmArgs("-XX:TieredStopAtLevel=1");
            }
            task.setClasspath(main.getRuntimeClasspath().plus(runtimeClasspath).plus(project.files(launcherArtifact())));
            task.getJavaLauncher().set(jbrLauncher);
            task.onlyIf(ignored -> extension.getEnabled().get());
            // Before any other action is added to the task, so that this one runs after them all.
            addRuntimeGuard(task, extension, agentJarPath);
            final Provider<String> resourceOutput = resourceOutput(project);
            task.getJvmArgumentProviders().add(
                new ReloadArgumentProvider(extension, resourceOutput, provenanceMarkerPath(project)));
            createResourceOutput(task, resourceOutput);
        });
        project.getTasks().register("triumphReloadInfo", TriumphReloadInfoTask.class, task -> {
            task.setGroup("help");
            task.setDescription("Prints resolved Triumph Reload configuration and JVM diagnostics.");
            task.dependsOn(agentClasspath);
            task.getSourceRoots().set(extension.getSourceRoots());
            task.getOutputDirectory().set(extension.getOutputDirectory().map(directory -> directory.getAsFile()
                .getAbsolutePath()));
            task.getPollInterval().set(extension.getPollInterval());
            task.getQuietPeriod().set(extension.getQuietPeriod());
            task.getAdditionalWatchedExtensions().set(project.getProviders().provider(
                () -> effectiveWatchedExtensions(project, extension, reporting)));
            task.getPort().set(extension.getPort());
            task.getMainClass().set(extension.getMainClass());
            task.getFramework().set(extension.getFramework());
            task.getAttach().set(extension.getAttach());
            task.getJbrVersion().set(extension.getJbrVersion().map(JavaLanguageVersion::toString));
            task.getAgentJarPath().set(agentJarPath);
            task.getReloadRuntime().set(project.getProviders().provider(() -> {
                try {
                    // The build script can replace the launcher that the plugin set on bootRun.
                    final JavaExec bootRun = bootRunForReport(project, reporting);
                    final JavaLauncher launcher = bootRun == null ? jbrLauncher.get() : bootRun.getJavaLauncher().get();
                    return TriumphReloadInfoTask.describeRuntime(launcher);
                } catch (final GradleException | IllegalStateException unresolved) {
                    // Diagnostics matter most when the runtime cannot be resolved, so report and continue.
                    return TriumphReloadInfoTask.describeUnresolvedRuntime(unresolved);
                }
            }));
            task.onlyIf(ignored -> extension.getEnabled().get());
        });
        project.afterEvaluate(ignored -> requireAlignedCoordinates(project));
    }

    /**
     * Finds {@code bootRun} for the report, or null. This can create the task after the task graph is complete.
     * Its main class then depends on a task that doesn't run, so it must not become that of the extension, which
     * the report reads too.
     */
    private static JavaExec bootRunForReport(final Project project, final AtomicBoolean reporting) {
        reporting.set(true);
        try {
            return project.getTasks().findByName("bootRun") instanceof JavaExec bootRun ? bootRun : null;
        } finally {
            reporting.set(false);
        }
    }

    /**
     * Resolves the additional extensions as the application JVM does. The argument from the extension comes last on
     * its command line, after {@code jvmArgs}, and those after {@code systemProperties}. Other argument providers can
     * depend on task outputs, so they aren't asked.
     */
    private static Set<String> effectiveWatchedExtensions(
        final Project project,
        final TriumphReloadExtension extension,
        final AtomicBoolean reporting
    ) {
        final Set<String> configured = extension.getAdditionalWatchedExtensions().get();
        if (configured.stream().anyMatch(name -> !name.isBlank())) {
            return configured;
        }
        final JavaExec bootRun = bootRunForReport(project, reporting);
        final JavaExec run = bootRun != null ? bootRun
            : project.getTasks().named("triumphReloadRun", JavaExec.class).get();
        final Object property = run.getSystemProperties().get(WatcherConfig.ADDITIONAL_EXTENSIONS);
        final String argument = "-D" + WatcherConfig.ADDITIONAL_EXTENSIONS + "=";
        final List<String> arguments = run.getJvmArgs() == null ? List.of() : run.getJvmArgs();
        final String value = arguments.stream().filter(candidate -> candidate.startsWith(argument))
            .map(candidate -> candidate.substring(argument.length())).reduce((first, last) -> last)
            .orElse(property == null ? "" : property.toString());
        return value.isBlank() ? Set.of() : new TreeSet<>(Arrays.asList(value.split(",")));
    }

    /**
     * Records which sources the published classes were compiled from, so that the engine can accept them as
     * its startup baseline without compiling them again.
     *
     * <p>The record is kept under {@code build/tmp/triumphReload}, never in the class output: a file there
     * would be packaged into every archive of the classes, and would be an output of the compile task that
     * the task did not write. It is only an optimization, so nothing here fails the build. Without a
     * record, the engine compiles its own baseline.</p>
     *
     * <p>The sources are recorded before the compile tasks, and the record is published after them. That
     * alone does not show that a compiler ran in between, so the record is published only when Gradle
     * reports that every compile task was satisfied in this build, see {@link #compilationBlocker}.
     * Whenever it is not published, the record of an earlier build is removed, also in a build that runs
     * no compile task and so never recorded its sources.</p>
     *
     * <p>A compiler that does not fail on errors certifies nothing. The option is read when the build is
     * configured, and again while each compile task runs, because a build script can set it in an action
     * of the task. What a task saw then stays with its classes, see {@link CompilerStrictness}, so a
     * later build in which the task is up to date knows it too. It stays until the task compiles every
     * source again with a compiler that fails on errors, because an incremental compilation keeps the
     * classes of the sources that did not change. That record of a compile task is the one thing here
     * that can fail a build: when it says strict of classes that no longer are those of a strict compiler,
     * and can be neither replaced nor removed.</p>
     */
    private static void configureCompilationProvenance(
        final Project project,
        final SourceSet main,
        final TriumphReloadExtension extension
    ) {
        // Resolved when a task runs, not here: a build can still move layout.buildDirectory after it applied
        // the plugin, and the capture, the publication, bootRun, and clean must then agree on one file.
        final Provider<RegularFile> snapshotFile = project.getLayout().getBuildDirectory().file(PROVENANCE_SNAPSHOT);
        final Provider<RegularFile> markerFile = provenanceMarker(project);
        final Provider<CompileTaskOutcomes> outcomes = compileTaskOutcomes(project);
        // Build tree paths, as Gradle reports tasks. Filled once the tasks of the build are known, and
        // kept by the configuration cache together with that task graph.
        final List<String> scheduledCompilers = new ArrayList<>();
        final List<String> excludedCompilers = new ArrayList<>();
        final String localPrefix = project.getPath().equals(":") ? ":" : project.getPath() + ":";
        final String treePrefix = project.getBuildTreePath().equals(":") ? ":" : project.getBuildTreePath() + ":";
        // By build tree path. Below the build directory that the project has when a task asks, as the marker.
        final Map<String, Provider<RegularFile>> strictnessFiles = new LinkedHashMap<>();
        for (final String name : CompileTaskOutcomes.COMPILE_TASKS) {
            strictnessFiles.put(treePrefix + name,
                project.getLayout().getBuildDirectory().file(String.format(COMPILER_STRICTNESS, name)));
        }
        // Not kept by the configuration cache: only the configuration of a build asks it.
        final Set<String> watchedCompilers = new TreeSet<>();
        project.getGradle().getTaskGraph().whenReady(graph -> {
            scheduledCompilers.clear();
            excludedCompilers.clear();
            for (final String name : CompileTaskOutcomes.COMPILE_TASKS) {
                // By name and path, so that a compile task that this build doesn't run is not created for it.
                if (!project.getTasks().getNames().contains(name)) {
                    continue;
                }
                if (!graph.hasTask(localPrefix + name)) {
                    excludedCompilers.add(treePrefix + name);
                    continue;
                }
                scheduledCompilers.add(treePrefix + name);
                // Only now does the task have the actions of the build script, and it can still take more.
                if (watchedCompilers.add(name)) {
                    CompilerStrictness.watch(project.getTasks().getByName(name), treePrefix + name,
                        strictnessFiles.get(treePrefix + name), outcomes);
                }
            }
        });
        // Asked when the record is published. With the configuration cache that is when the entry is
        // stored, which is after every whenReady action of the build, and the cache keeps the answer.
        final Provider<List<String>> lenientCompilers = project.provider(() -> {
            final List<String> lenient = new ArrayList<>();
            for (final String name : CompileTaskOutcomes.COMPILE_TASKS) {
                if (scheduledCompilers.contains(treePrefix + name)
                    && toleratesCompilationErrors(project.getTasks().getByName(name))) {
                    lenient.add(treePrefix + name);
                }
            }
            return lenient;
        });
        final TaskProvider<Task> prepare = project.getTasks().register("prepareTriumphReloadProvenance", task -> {
            task.dependsOn(main.getAllJava().getBuildDependencies());
            task.usesService(outcomes);
            task.doLast(ignored -> {
                final Path snapshot = snapshotFile.get().getAsFile().toPath();
                final Path marker = markerFile.get().getAsFile().toPath();
                if (extension.getEnabled().get()) {
                    forgetCompileOutcomes(outcomes, scheduledCompilers);
                    captureProvenance(ignored, extension, snapshot, marker);
                } else {
                    // A record from a build with the plugin enabled must not outlive it.
                    discardProvenance(ignored, outputDirectory(extension), snapshot, marker);
                }
            });
        });
        project.getTasks().matching(task -> CompileTaskOutcomes.COMPILE_TASKS.contains(task.getName()))
            .configureEach(task -> {
                task.dependsOn(prepare);
                task.usesService(outcomes);
                // Declared, so that Gradle stores, restores, and removes the record with the classes.
                task.getOutputs().file(strictnessFiles.get(treePrefix + task.getName()))
                    .withPropertyName("triumphReloadCompilerStrictness");
            });
        project.getTasks().named(main.getClassesTaskName()).configure(task -> {
            task.usesService(outcomes);
            task.doLast(ignored -> {
                final Path snapshot = snapshotFile.get().getAsFile().toPath();
                final Path marker = markerFile.get().getAsFile().toPath();
                if (!extension.getEnabled().get()) {
                    // prepareTriumphReloadProvenance removes the record too, but only a compile task runs it.
                    discardProvenance(ignored, outputDirectory(extension), snapshot, marker);
                    return;
                }
                final Map<String, CompileTaskOutcomes.Outcome> reported =
                    awaitCompileOutcomes(outcomes, scheduledCompilers);
                final Map<String, CompilerStrictness.Evidence> evidence = new LinkedHashMap<>();
                scheduledCompilers.forEach(path -> evidence.put(path,
                    CompilerStrictness.read(strictnessFiles.get(path).get().getAsFile().toPath())));
                String blocker = compilationBlocker(excludedCompilers,
                    compilersToleratingErrors(lenientCompilers.get(), outcomes, scheduledCompilers), reported, evidence);
                if (blocker == null && !Files.exists(snapshot)) {
                    blocker = "the sources were not recorded before the compile tasks ran";
                }
                if (blocker == null) {
                    publishProvenance(ignored, extension, snapshot, marker);
                } else {
                    // Without a compile task, nothing removed the marker of the last compilation before
                    // this. With one, the capture did, and this removes the source digest too, so that
                    // nothing of this build can certify those classes later.
                    ignored.getLogger().info("Triumph Reload did not certify the compiled classes, because {}."
                        + " The classes can be older than the sources. The engine compiles its own startup"
                        + " baseline.", blocker);
                    discardProvenance(ignored, outputDirectory(extension), snapshot, marker);
                }
            });
        });
        // Earlier versions wrote the record into the class output. A class directory that still has one
        // can be packaged before the next compilation removes it, so no archive ever takes it.
        // On the root of the content, as Spring Boot does for its own exclusions: the WEB-INF of a war is
        // beside the main content, so an exclusion of the task itself does not reach the classes in it.
        project.getTasks().withType(org.gradle.jvm.tasks.Jar.class).configureEach(
            archive -> archive.getRootSpec().exclude("**/" + CompilationProvenance.FILE_NAME));
    }

    /**
     * Returns the record of the compilation, which {@code bootRun} names to the engine. It is below the
     * build directory that the project has when a task asks, so {@code clean} removes it.
     */
    static Provider<RegularFile> provenanceMarker(final Project project) {
        return project.getLayout().getBuildDirectory().file(PROVENANCE_MARKER);
    }

    private static Provider<String> provenanceMarkerPath(final Project project) {
        return provenanceMarker(project).map(file -> file.getAsFile().getAbsolutePath());
    }

    /** Lets Gradle declare its build event registry, which only it can supply. */
    interface BuildEvents {
        @javax.inject.Inject
        BuildEventsListenerRegistry getRegistry();
    }

    private static Provider<CompileTaskOutcomes> compileTaskOutcomes(final Project project) {
        final Provider<CompileTaskOutcomes> outcomes = project.getGradle().getSharedServices().registerIfAbsent(
            "triumphReloadCompileTaskOutcomes", CompileTaskOutcomes.class, spec -> { });
        project.getObjects().newInstance(BuildEvents.class).getRegistry().onTaskCompletion(outcomes);
        return outcomes;
    }

    /**
     * Returns the compile tasks of this build that don't fail on a compilation error: those that were
     * configured so, and those that a build script set so while they ran.
     */
    private static List<String> compilersToleratingErrors(
        final List<String> configured,
        final Provider<CompileTaskOutcomes> outcomes,
        final List<String> scheduled
    ) {
        List<String> whileRunning = List.of();
        try {
            whileRunning = outcomes.get().toleratedErrors(scheduled);
        } catch (final RuntimeException unavailable) {
            // Then no outcome arrives either, and the classes of this build are not certified.
        }
        final List<String> seen = whileRunning;
        return scheduled.stream().filter(path -> configured.contains(path) || seen.contains(path)).toList();
    }

    private static void forgetCompileOutcomes(final Provider<CompileTaskOutcomes> outcomes, final List<String> paths) {
        try {
            outcomes.get().forget(paths);
        } catch (final RuntimeException unavailable) {
            // Then no outcome arrives either, and the classes of this build are not certified.
        }
    }

    /**
     * Returns how the compile tasks of this build ended. A task without an outcome is not trusted, so a
     * service that can't be used, for example because two class loaders of the build registered it, only
     * costs the certification.
     */
    private static Map<String, CompileTaskOutcomes.Outcome> awaitCompileOutcomes(
        final Provider<CompileTaskOutcomes> outcomes,
        final List<String> scheduled
    ) {
        try {
            return outcomes.get().await(scheduled, COMPILE_OUTCOME_TIMEOUT);
        } catch (final RuntimeException unavailable) {
            final Map<String, CompileTaskOutcomes.Outcome> unknown = new LinkedHashMap<>();
            scheduled.forEach(path -> unknown.put(path, null));
            return unknown;
        }
    }

    /**
     * Says why the classes in the output directory can't be certified for the present sources.
     *
     * <p>They can be only when every compile task of the main source set was part of this build and was
     * satisfied in it: it compiled, was up to date, came from the build cache, or has no sources. A task
     * that was excluded ({@code -x}), disabled, or skipped by an {@code onlyIf} leaves the classes of
     * earlier sources in place, while the sources that the build recorded are the present ones.</p>
     *
     * <p>A compile task with {@code failOnError = false} is never trusted. Gradle then reports a
     * compilation that failed as a task that succeeded, and afterwards as one that is up to date, so its
     * outcome says nothing about its classes. The same holds for classes that such a compiler produced
     * in an earlier build, or in the build that filled the build cache: only the record that the task
     * keeps with its classes tells, so classes without a record that says strict are not trusted.</p>
     *
     * @param excluded compile tasks of the project that this build does not run
     * @param lenient compile tasks of the build that don't fail on a compilation error
     * @param reported how the compile tasks that it does run ended. A null outcome is unknown
     * @param evidence what each of those tasks recorded about the compiler that produced its classes.
     *     A task without an entry recorded nothing
     * @return the reason, or null when the classes are those of the present sources
     */
    static String compilationBlocker(
        final List<String> excluded,
        final List<String> lenient,
        final Map<String, CompileTaskOutcomes.Outcome> reported,
        final Map<String, CompilerStrictness.Evidence> evidence
    ) {
        if (!excluded.isEmpty()) {
            return "this build does not run " + String.join(" and ", excluded);
        }
        if (!lenient.isEmpty()) {
            return "failOnError is false for " + String.join(" and ", lenient)
                + ", so Gradle reports a failed compilation as a success";
        }
        boolean compiled = false;
        for (final Map.Entry<String, CompileTaskOutcomes.Outcome> task : reported.entrySet()) {
            if (task.getValue() == null) {
                return "Gradle did not report how " + task.getKey() + " ended";
            }
            switch (task.getValue()) {
                case CLASSES_CURRENT -> {
                    switch (evidence.getOrDefault(task.getKey(), CompilerStrictness.Evidence.MISSING)) {
                        case STRICT -> compiled = true;
                        case LENIENT -> {
                            return "failOnError was false when " + task.getKey() + " last compiled, so Gradle"
                                + " reported a failed compilation as a success";
                        }
                        case MISSING -> {
                            return task.getKey() + " left no record that it compiled with failOnError";
                        }
                    }
                }
                case NO_SOURCE -> { }
                case SKIPPED -> {
                    return task.getKey() + " was skipped, because it is disabled or an onlyIf of it is false";
                }
                case FAILED -> {
                    return task.getKey() + " failed";
                }
            }
        }
        // Then the classes in the output directory, if there are any, come from somewhere else.
        return compiled ? null : "no compile task of this build had sources";
    }

    /**
     * Returns whether a compile task carries on after a compilation error.
     *
     * <p>The Java and the Groovy compiler of Gradle then log the error and return a result without work,
     * so the task succeeds. The Groovy task has the option twice, because it compiles Java sources too:
     * once for all of the compilation, and once for its Groovy part.</p>
     *
     * @param task a compile task of the main source set
     * @return true when {@code failOnError} is false in one of its options
     */
    static boolean toleratesCompilationErrors(final Task task) {
        if (task instanceof GroovyCompile groovy) {
            return !groovy.getOptions().isFailOnError() || !groovy.getGroovyOptions().isFailOnError();
        }
        return task instanceof JavaCompile java && !java.getOptions().isFailOnError();
    }

    private static void captureProvenance(
        final Task task,
        final TriumphReloadExtension extension,
        final Path snapshot,
        final Path marker
    ) {
        final Path output = outputDirectory(extension);
        try {
            CompilationProvenance.capture(sourceRoots(extension), output, snapshot, marker);
        } catch (final IOException | UncheckedIOException failure) {
            task.getLogger().info("Triumph Reload could not record the sources before compilation. The classes"
                + " are not certified, and the engine compiles its own startup baseline.", failure);
            discardProvenance(task, output, snapshot, marker);
        }
    }

    private static void publishProvenance(
        final Task task,
        final TriumphReloadExtension extension,
        final Path snapshot,
        final Path marker
    ) {
        final Path output = outputDirectory(extension);
        try {
            if (!CompilationProvenance.publish(sourceRoots(extension), output, snapshot, marker)) {
                // For example a formatter or a generator that rewrites a source before the compiler runs.
                task.getLogger().info("Triumph Reload did not certify the compiled classes, because a source"
                    + " file changed after the build recorded the sources. The engine compiles its own"
                    + " startup baseline.");
            }
        } catch (final IOException | UncheckedIOException failure) {
            task.getLogger().info("Triumph Reload could not certify the compiled classes."
                + " The engine compiles its own startup baseline.", failure);
            discardProvenance(task, output, snapshot, marker);
        }
    }

    /**
     * Removes the record. One that can't be removed is harmless: it names the digests of the sources and
     * classes that it certifies, so it never matches other ones.
     */
    private static void discardProvenance(final Task task, final Path output, final Path snapshot, final Path marker) {
        try {
            try {
                Files.deleteIfExists(snapshot);
            } finally {
                CompilationProvenance.discard(output, marker);
            }
        } catch (final IOException failure) {
            task.getLogger().warn("Triumph Reload could not remove its compilation record under {}: {}",
                marker.getParent(), failure.toString());
        }
    }

    private static List<Path> sourceRoots(final TriumphReloadExtension extension) {
        return extension.getSourceRoots().get().stream()
            .map(directory -> directory.getAsFile().toPath())
            .toList();
    }

    private static Path outputDirectory(final TriumphReloadExtension extension) {
        return extension.getOutputDirectory().get().getAsFile().toPath();
    }

    private static void requireAlignedCoordinates(final Project project) {
        final String expected = publishedVersionIfPresent();
        if (expected == null) {
            return;
        }
        final List<String> mismatches = new java.util.ArrayList<>();
        for (final String configurationName : List.of(
            AGENT_CONFIGURATION, AGENT_CLASSPATH_CONFIGURATION, RUNTIME_CONFIGURATION, RUNTIME_CLASSPATH_CONFIGURATION
        )) {
            final Configuration configuration = project.getConfigurations().getByName(configurationName);
            configuration.getAllDependencies().forEach(dependency -> collectMismatchedCoordinate(
                mismatches, configurationName, "requests",
                dependency.getGroup(), dependency.getName(), dependency.getVersion(), expected));
            configuration.getAllDependencyConstraints().forEach(constraint -> {
                collectMismatchedCoordinate(mismatches, configurationName, "constrains",
                    constraint.getGroup(), constraint.getName(),
                    constraint.getVersionConstraint().getStrictVersion(), expected);
                collectMismatchedCoordinate(mismatches, configurationName, "constrains",
                    constraint.getGroup(), constraint.getName(),
                    constraint.getVersionConstraint().getRequiredVersion(), expected);
                collectMismatchedCoordinate(mismatches, configurationName, "constrains",
                    constraint.getGroup(), constraint.getName(),
                    constraint.getVersionConstraint().getPreferredVersion(), expected);
            });
        }
        if (!mismatches.isEmpty()) {
            throw new GradleException(
                "Triumph Reload mixed-version is rejected. Plugin Implementation-Version is " + expected
                    + ". " + String.join("; ", mismatches));
        }
    }

    private static void collectMismatchedCoordinate(
        final List<String> mismatches,
        final String configurationName,
        final String verb,
        final String group,
        final String name,
        final String version,
        final String expected
    ) {
        if (!"com.triumphinteractive.reload".equals(group) || version == null || version.isBlank() || expected.equals(version)) {
            return;
        }
        mismatches.add(configurationName + " " + verb + " " + group + ":" + name + ":" + version);
    }

    private static void configureDefaults(
        final Project project,
        final SourceSet main,
        final TriumphReloadExtension extension
    ) {
        extension.getEnabled().convention(true);
        extension.getJbrVersion().convention(project.getProviders().gradleProperty("triumph.reload.jbr-version")
            .map(TriumphReloadPlugin::parseJbrVersion)
            .orElse(JavaLanguageVersion.of(21)));
        extension.getSourceRoots().convention(project.provider(() -> mainSourceRoots(project, main)));
        extension.getOutputDirectory().convention(project.getTasks().named("compileJava", JavaCompile.class)
            .flatMap(JavaCompile::getDestinationDirectory));
        extension.getPollInterval().convention(Duration.ofMillis(300));
        extension.getQuietPeriod().convention(Duration.ofMillis(75));
        extension.getPort().convention(8080);
        extension.getFramework().convention("java");
        extension.getAttach().convention("launcher");
        extension.getAllowThirdPartyAgents().convention(project.getProviders()
            .gradleProperty("triumph.reload.allow-third-party-agents")
            .map(Boolean::parseBoolean)
            .orElse(false));
    }

    private static JavaLanguageVersion parseJbrVersion(final String value) {
        try {
            return JavaLanguageVersion.of(Integer.parseInt(value));
        } catch (final NumberFormatException exception) {
            throw new GradleException("Gradle property triumph.reload.jbr-version must be 21 or 25, but was '" + value + "'.",
                exception);
        }
    }

    private static Provider<JavaLauncher> requiredJbrLauncher(
        final Project project,
        final TriumphReloadExtension extension
    ) {
        final Provider<JavaLanguageVersion> version = extension.getJbrVersion().map(requested -> {
            final int major = requested.asInt();
            if (major != 21 && major != 25) {
                throw new GradleException("Triumph Reload supports JBR 21 and JBR 25 development runtimes. "
                    + "Set triumphReload.jbrVersion or -Ptriumph.reload.jbr-version to 21 or 25; requested " + major + ".");
            }
            return requested;
        });
        final JavaToolchainService toolchains = project.getExtensions().getByType(JavaToolchainService.class);
        final Provider<JavaLauncher> candidate = toolchains.launcherFor(spec -> {
            spec.getLanguageVersion().set(version);
            spec.getVendor().set(JvmVendorSpec.JETBRAINS);
        });
        return project.getProviders().provider(() -> {
            try {
                return candidate.get();
            } catch (final GradleException exception) {
                if (exception.getMessage() != null && exception.getMessage().contains("Triumph Reload supports JBR")) {
                    throw exception;
                }
                throw new GradleException("Triumph Reload could not resolve the required JetBrains Runtime. "
                    + FOOJAY_SETUP, exception);
            }
        });
    }

    private static Provider<String> agentJarPath(final Project project, final Configuration agentClasspath) {
        final String projectPath = project.getPath();
        return agentClasspath.getElements().map(elements -> {
            if (elements.size() != 1) {
                throw new GradleException("Triumph Reload requires exactly one plugin-owned agent artifact, resolved "
                    + elements.size() + " from " + projectPath + ":" + AGENT_CLASSPATH_CONFIGURATION + ".");
            }
            return elements.iterator().next().getAsFile().getAbsolutePath();
        });
    }

    /**
     * Adds the guard to {@code bootRun} as soon as the plugin knows of the task, not after the project is
     * evaluated.
     *
     * <p>Gradle runs the {@code doFirst} actions of a task in the reverse order of their registration.
     * The guard must run after those of the build script and of the IDE, because they add agents and
     * replace the JVM arguments, so it must be registered before them. A build script registers its own
     * while it is evaluated, which is after its plugins were applied and before {@code afterEvaluate}.
     * Whether the plugin is enabled is known only later, so the guard asks when it runs.</p>
     */
    private static void guardBootRun(
        final Project project,
        final TriumphReloadExtension extension,
        final Provider<String> agentJarPath
    ) {
        project.getTasks().withType(JavaExec.class).matching(task -> "bootRun".equals(task.getName()))
            .configureEach(task -> addRuntimeGuard(task, extension, agentJarPath));
    }

    private static void configureBootRun(
        final Project project,
        final TriumphReloadExtension extension,
        final Configuration agentClasspath,
        final Configuration runtimeClasspath,
        final Provider<JavaLauncher> jbrLauncher,
        final AtomicBoolean reporting
    ) {
        project.afterEvaluate(ignored -> {
            if (!extension.getEnabled().get()) {
                return;
            }
            project.getTasks().withType(JavaExec.class).matching(task -> "bootRun".equals(task.getName()))
                .configureEach(task -> {
                    task.dependsOn(agentClasspath, runtimeClasspath);
                    task.classpath(runtimeClasspath);
                    task.getJavaLauncher().set(jbrLauncher);
                    if (!reporting.get()) {
                        extension.getMainClass().convention(task.getMainClass());
                    }
                    final Provider<String> resourceOutput = resourceOutput(project);
                    task.getJvmArgumentProviders().add(
                        new ReloadArgumentProvider(extension, resourceOutput, provenanceMarkerPath(project)));
                    createResourceOutput(task, resourceOutput);
                });
        });
    }

    private static Provider<String> resourceOutput(final Project project) {
        return project.getLayout().getBuildDirectory().dir("resources/main")
            .map(directory -> directory.getAsFile().getAbsolutePath());
    }

    /**
     * Creates the resource output before the JVM starts. The application class loader ignores a class
     * path directory that is missing at that moment, so an application without resources could never see
     * the first resource that is added while it runs.
     */
    private static void createResourceOutput(final JavaExec task, final Provider<String> resourceOutput) {
        task.doFirst(ignored -> {
            try {
                Files.createDirectories(Path.of(resourceOutput.get()));
            } catch (final IOException failure) {
                throw new GradleException("Cannot create the resource output directory " + resourceOutput.get(), failure);
            }
        });
    }

    private static void addRuntimeGuard(
        final JavaExec task,
        final TriumphReloadExtension extension,
        final Provider<String> agentJarPath
    ) {
        task.getJvmArgumentProviders().add(new AgentOrderCheck(task));
        // Directly before the action that starts the JVM, so after every doFirst action of the task,
        // also one that was registered before this plugin was applied. See checkAgentsBeforeLaunch.
        final List<Action<? super Task>> actions = task.getActions();
        actions.add(launchActionIndex(actions), ignored -> {
            if (extension.getEnabled().get()) {
                checkAgentsBeforeLaunch(task, arguments -> validateRuntime(
                    task.getPath(), task.getJavaLauncher().get(), arguments,
                    agentJarPath.get(), extension.getAllowThirdPartyAgents().get()));
            }
        });
        task.doFirst(ignored -> {
            if (!extension.getEnabled().get()) {
                return;
            }
            placeAgentFirst(task, agentJarPath.get());
            final JvmArgumentFiles.Expansion launch = launchArguments(task);
            try {
                validateRuntime(
                    task.getPath(), task.getJavaLauncher().get(), launch.arguments(),
                    agentJarPath.get(), extension.getAllowThirdPartyAgents().get());
            } catch (final GradleException invalid) {
                throw launch.explain(invalid);
            }
            warnAboutUntrustedStartup(task, launch.arguments());
            AgentOrderCheck check = agentOrderCheck(task);
            if (check == null) {
                // The build replaced the argument providers while it configured the task.
                check = new AgentOrderCheck(task);
                task.getJvmArgumentProviders().add(check);
            }
            check.agentsChecked();
        });
    }

    /**
     * Finds the check among the argument providers of the task, or null.
     *
     * <p>Looked up, not captured: the configuration cache gives an action a copy of what it captures, and
     * the guard and the checks after it must share one state.</p>
     */
    private static AgentOrderCheck agentOrderCheck(final JavaExec task) {
        for (final CommandLineArgumentProvider provider : task.getJvmArgumentProviders()) {
            if (provider instanceof AgentOrderCheck check) {
                return check;
            }
        }
        return null;
    }

    /**
     * Finds where the action that starts the JVM is among the actions of a {@code JavaExec} task.
     *
     * <p>{@code doFirst} puts an action in front of all others. So the actions before this index are the
     * {@code doFirst} actions of the task, the latest first, and an action that is inserted here runs
     * after them all, whenever they were registered, and before the JVM starts. Gradle describes the
     * action of a task type by its method, which is {@code JavaExec.exec()} and public API. Measured with
     * Gradle 9.9.4, and {@code AgentOrderFunctionalTest} keeps it true.</p>
     *
     * @param actions the actions of the task
     * @return the index of that action, or 0 when no action has its name. The inserted action then runs
     *     like a {@code doFirst} action, and the argument provider is the only check after it
     */
    static int launchActionIndex(final List<? extends Action<? super Task>> actions) {
        for (int index = 0; index < actions.size(); index++) {
            if (actions.get(index) instanceof Describable action && "Execute exec".equals(action.getDisplayName())) {
                return index;
            }
        }
        return 0;
    }

    /**
     * Checks the agents once more when every {@code doFirst} action of the task has run, directly before
     * the JVM starts.
     *
     * <p>{@link AgentOrderCheck} makes the same comparison when Gradle builds the command line, but it is
     * an argument provider, and the argument providers of a task can be removed:
     * {@code setAllJvmArgs(...)} removes them all, and so does {@code jvmArgumentProviders.clear()}. An
     * action that was registered before the plugin was applied runs after the guard, and it could remove
     * the Triumph agent together with the check that notices it. A task action is not removed that way.</p>
     *
     * <p>Gradle 9.9.4 refuses {@code setAllJvmArgs(...)} on a task that is running, because the debug
     * options of the task are final by then. It accepts the call while the build is configured, where
     * the guard puts a check back, and it accepts {@code jvmArgumentProviders.clear()} at any time.</p>
     *
     * <p>When the check is still there, it compares. When it is gone, nothing remembers the agents that
     * the guard accepted, so the arguments that are left are judged again by the rules of the guard. A
     * launch that still follows them goes on, and gets a new check for what the task action itself
     * changes, as Spring Boot does.</p>
     *
     * @param task task that is about to start a JVM
     * @param rules judges JVM arguments in command line order, and throws when a rule of the guard is broken
     */
    static void checkAgentsBeforeLaunch(final JavaExec task, final Consumer<List<String>> rules) {
        AgentOrderCheck check = agentOrderCheck(task);
        if (check != null && check.guarded()) {
            check.asArguments();
            return;
        }
        final JvmArgumentFiles.Expansion launch = launchArguments(task);
        try {
            rules.accept(launch.arguments());
        } catch (final GradleException invalid) {
            throw new GradleException(task.getPath() + ": the JVM argument providers of the task were removed after"
                + " Triumph Reload checked its Java agents, as setAllJvmArgs(...) and jvmArgumentProviders.clear()"
                + " do, and the JVM arguments that are left don't start a reload launch. An action of the task"
                + " (doFirst) that was registered before the Triumph Reload plugin was applied runs after that"
                + " check. Change only the jvmArgs in such an action, or register it after the plugin is applied. "
                + launch.explain(invalid).getMessage(), invalid);
        }
        if (check == null) {
            check = new AgentOrderCheck(task);
            task.getJvmArgumentProviders().add(check);
        }
        check.agentsChecked();
    }

    /**
     * Returns the JVM arguments of the task in the order of the command line that Gradle starts.
     *
     * <p>That order is: the {@code jvmArgs} of the task, then the arguments of its
     * {@code jvmArgumentProviders}, then its system properties and the options that Gradle manages, such
     * as the heap size and the debugger. {@code JavaExec.getAllJvmArgs()} lists the same arguments with the
     * providers first, which is not the order in which the JVM starts agents. Measured with Gradle 9.9.4,
     * and {@code AgentOrderFunctionalTest} starts a JVM to keep it true.</p>
     *
     * <p>An argument file ({@code @file}) among them is replaced by the arguments in it, as the JVM
     * does, see {@link JvmArgumentFiles}.</p>
     *
     * @param task task that is about to start a JVM
     * @return its JVM arguments, in command line order
     */
    static List<String> launchJvmArguments(final JavaExec task) {
        return launchArguments(task).arguments();
    }

    private static JvmArgumentFiles.Expansion launchArguments(final JavaExec task) {
        final List<String> arguments = new ArrayList<>(task.getJvmArgs() == null ? List.of() : task.getJvmArgs());
        for (final CommandLineArgumentProvider provider : task.getJvmArgumentProviders()) {
            provider.asArguments().forEach(arguments::add);
        }
        // What is left of all arguments once those above are taken out, each as often as it is listed.
        final List<String> managed = new ArrayList<>(task.getAllJvmArgs());
        arguments.forEach(managed::remove);
        arguments.addAll(managed);
        return JvmArgumentFiles.expand(task.getPath(), arguments, task.getWorkingDir().toPath());
    }

    /**
     * Fails the launch when the agents of the task changed after the guard checked them, among its
     * {@code jvmArgs} or among the arguments of its other providers.
     *
     * <p>The guard runs after every action that was registered later than it, which are those of a build
     * script that applies the plugin in its {@code plugins} block, and those of an IDE. An action that was
     * registered earlier, for example by a root project for all its subprojects, still runs after the
     * guard. It could move another agent in front of the Triumph agent, or drop that with the rest of the
     * arguments, and nothing would notice before the application runs without in-place reloading.</p>
     *
     * <p>Gradle asks the argument providers of a task when it builds the command line, which is after
     * the last action. So this provider adds no argument and compares. Arguments other than agents may
     * change freely: Spring Boot, for one, appends its own inside the task action.</p>
     *
     * <p>{@code setAllJvmArgs(...)} and {@code jvmArgumentProviders.clear()} remove the argument providers
     * of a task, and this one with them. {@link #checkAgentsBeforeLaunch} therefore compares too, from a
     * task action that those calls leave alone, and puts a check back when it is gone.</p>
     */
    static final class AgentOrderCheck implements CommandLineArgumentProvider {
        private final JavaExec task;
        private List<String> checked;

        AgentOrderCheck(final JavaExec task) {
            this.task = task;
        }

        /** Called by the guard, once the agents are in order. Until then the provider compares nothing. */
        void agentsChecked() {
            checked = agentArguments(task);
        }

        /** Whether the guard has checked the agents of the task, so that this provider compares. */
        boolean guarded() {
            return checked != null;
        }

        @Override
        public Iterable<String> asArguments() {
            final List<String> expected = checked;
            if (expected != null) {
                final List<String> present = agentArguments(task);
                if (!present.equals(expected)) {
                    throw new GradleException(task.getPath() + ": the Java agents of the task changed after"
                        + " Triumph Reload put its agent first and checked them, from " + describe(expected) + " to "
                        + describe(present) + ". An action of the task (doFirst) that was registered before the"
                        + " Triumph Reload plugin was applied runs after that check. Set these JVM arguments while"
                        + " the task is configured, or register the action after the plugin is applied.");
                }
            }
            return List.of();
        }

        /**
         * The agents as the JVM will start them: those of the {@code jvmArgs}, then those of the other
         * argument providers, each with the agents of the argument files that it names. An action can
         * also add a provider after the guard ran, or name another argument file.
         */
        private static List<String> agentArguments(final JavaExec task) {
            final List<String> arguments = new ArrayList<>(task.getJvmArgs() == null ? List.of() : task.getJvmArgs());
            for (final CommandLineArgumentProvider provider : task.getJvmArgumentProviders()) {
                if (!(provider instanceof AgentOrderCheck)) {
                    provider.asArguments().forEach(arguments::add);
                }
            }
            return JvmArgumentFiles.expand(task.getPath(), arguments, task.getWorkingDir().toPath()).arguments().stream()
                .filter(JvmArgumentFiles::isAgentOption)
                .toList();
        }
    }

    /** Names agents for a message without their options, which can be credentials. */
    private static List<String> describe(final List<String> agents) {
        return agents.stream().map(TriumphReloadPlugin::describeAgent).toList();
    }

    /** The path of an agent helps to find it in the build. Its options are of no use, and may be secret. */
    private static String describeAgent(final String javaAgentArgument) {
        final int options = javaAgentArgument.indexOf('=');
        return options < 0 ? javaAgentArgument : javaAgentArgument.substring(0, options) + "=<hidden>";
    }

    /**
     * Puts the Triumph agent before every other {@code -javaagent} of the task, also when an action of
     * the build replaced the JVM arguments and the agent with them.
     *
     * <p>The JVM starts agents in command line order, and the agent only vouches for the classes of a JVM
     * in which it started first. An argument provider can't do this, because the JVM arguments of the task
     * come before those of its providers, and an IDE or a build script adds its agents to the former.
     * So this runs when the task starts, once they are all there.</p>
     *
     * <p>An agent argument that the build already has is left where it is, for
     * {@link #validateRuntime(String, String, int, String, Iterable, String, boolean)} to judge.</p>
     */
    static void placeAgentFirst(final JavaExec task, final String agentJarPath) {
        final String agent = JAVA_AGENT_OPTION + agentJarPath;
        final List<String> configured = task.getJvmArgs() == null ? List.of() : task.getJvmArgs();
        if (configured.contains(agent)) {
            return;
        }
        final List<String> arguments = new ArrayList<>(configured.size() + 1);
        arguments.add(agent);
        arguments.addAll(configured);
        task.setJvmArgs(arguments);
    }

    /**
     * Warns when the agent will distrust the startup of the application, with the rule of the agent itself.
     *
     * <p>The launch still works then, but no class is reloaded in place. The agent says so once on the
     * error stream of the application, which is easily missed. An agent that the JVM takes from its
     * environment is such a case: the JVM reads that before the command line, so the agent there starts
     * before the Triumph agent, wherever that is among the arguments.</p>
     */
    private static void warnAboutUntrustedStartup(final JavaExec task, final List<String> arguments) {
        final String consequence = " Triumph Reload then can't vouch for the loaded classes, and every edit of a class"
            + " rebuilds the application context instead of reloading in place.";
        TriumphAgent.startupArgumentsBlocker(arguments).ifPresent(reason -> task.getLogger().warn(
            "{}: {}.{}", task.getPath(), reason, consequence));
        final List<String> variables = environmentAgentVariables(task.getEnvironment());
        if (!variables.isEmpty()) {
            task.getLogger().warn("{}: {} adds a Java agent or a JVM startup option that takes effect before the"
                + " Triumph Reload agent.{} Unset the variable for this task, or move the option to the jvmArgs"
                + " of the task.", task.getPath(), String.join(" and ", variables), consequence);
        }
    }

    /**
     * Returns the JVM option variables that add an agent or replace bootstrap classes. The debugger
     * ({@code jdwp}) is not counted, as the agent accepts it.
     *
     * @param environment environment of the application JVM
     * @return names of the offending variables, in a fixed order
     */
    static List<String> environmentAgentVariables(final Map<String, ?> environment) {
        final List<String> variables = new ArrayList<>();
        for (final String variable : JVM_OPTION_VARIABLES) {
            final Object value = environment.get(variable);
            if (value != null && Arrays.stream(value.toString().split("\\s+"))
                .map(TriumphReloadPlugin::unquoted).anyMatch(TriumphReloadPlugin::startsBeforeTheAgent)) {
                variables.add(variable);
            }
        }
        return variables;
    }

    private static String unquoted(final String option) {
        int start = 0;
        while (start < option.length() && (option.charAt(start) == '"' || option.charAt(start) == '\'')) {
            start++;
        }
        return option.substring(start);
    }

    private static boolean startsBeforeTheAgent(final String option) {
        if (option.startsWith("-agentlib:") || option.startsWith("-agentpath:")) {
            final String library = option.substring(option.indexOf(':') + 1).split("=", 2)[0].replace('\\', '/');
            final String name = library.substring(library.lastIndexOf('/') + 1);
            return !name.equals("jdwp") && !name.equals(System.mapLibraryName("jdwp"));
        }
        return option.startsWith(JAVA_AGENT_OPTION) || option.startsWith("-Xrun")
            || option.startsWith("-Xbootclasspath") || option.startsWith("--patch-module")
            || option.startsWith("--upgrade-module-path");
    }

    static void validateRuntime(
        final String taskPath,
        final JavaLauncher launcher,
        final List<String> arguments,
        final String agentJarPath
    ) {
        validateRuntime(taskPath, launcher, arguments, agentJarPath, false);
    }

    static void validateRuntime(
        final String taskPath,
        final JavaLauncher launcher,
        final List<String> arguments,
        final String agentJarPath,
        final boolean allowThirdPartyAgents
    ) {
        final JavaInstallationMetadata metadata = launcher.getMetadata();
        validateRuntime(taskPath, metadata.getVendor(), metadata.getLanguageVersion().asInt(),
            metadata.getInstallationPath().getAsFile().getAbsolutePath(), arguments, agentJarPath,
            allowThirdPartyAgents);
    }

    static void validateRuntime(
        final String taskPath,
        final String vendor,
        final int major,
        final String installationPath,
        final Iterable<String> arguments,
        final String agentJarPath
    ) {
        validateRuntime(taskPath, vendor, major, installationPath, arguments, agentJarPath, false);
    }

    static void validateRuntime(
        final String taskPath,
        final String vendor,
        final int major,
        final String installationPath,
        final Iterable<String> arguments,
        final String agentJarPath,
        final boolean allowThirdPartyAgents
    ) {
        if (!isJetBrainsVendor(vendor)) {
            throw new GradleException(taskPath + " requires JetBrains Runtime 21 or 25, but resolved vendor '" + vendor
                + "' at " + installationPath + ". " + FOOJAY_SETUP);
        }
        if (major != 21 && major != 25) {
            throw new GradleException(taskPath + " requires JBR 21 or JBR 25, but resolved Java " + major + " at "
                + installationPath + ". Set triumphReload.jbrVersion or -Ptriumph.reload.jbr-version to 21 or 25.");
        }
        final List<String> allArguments = new ArrayList<>();
        arguments.forEach(allArguments::add);
        final long enhancedFlags = allArguments.stream().filter(ENHANCED_REDEFINITION_FLAG::equals).count();
        if (enhancedFlags < 1L) {
            throw new GradleException(taskPath + " requires " + ENHANCED_REDEFINITION_FLAG
                + " for JBR enhanced class redefinition, but it was not present.");
        }
        final String requiredAgent = JAVA_AGENT_OPTION + agentJarPath;
        final List<String> agents = allArguments.stream().filter(argument -> argument.startsWith(JAVA_AGENT_OPTION))
            .toList();
        final long requiredAgentCount = agents.stream().filter(requiredAgent::equals).count();
        if (requiredAgentCount != 1L) {
            throw new GradleException(taskPath + " requires the plugin-owned Triumph Reload agent exactly once. "
                + "Expected " + requiredAgent + ", found " + describe(agents) + ".");
        }
        if (!requiredAgent.equals(agents.get(0))) {
            // The agent itself refuses to vouch for a JVM in which another agent started first.
            throw new GradleException(taskPath + " requires the Triumph Reload agent to be the first -javaagent, but "
                + describe(agents.subList(0, agents.indexOf(requiredAgent))) + " precede it. An agent that starts earlier can"
                + " load or change classes before Triumph Reload observes them, and then no class is reloaded in"
                + " place. Remove " + requiredAgent + " from the JVM arguments of the task: the plugin adds it in"
                + " the first position itself.");
        }
        final List<String> extraAgents = agents.stream()
            .filter(argument -> !requiredAgent.equals(argument))
            .toList();
        final List<String> competingAgents = extraAgents.stream()
            .filter(TriumphReloadPlugin::isCompetingReloadAgent)
            .toList();
        if (!competingAgents.isEmpty()) {
            throw new GradleException(taskPath + " does not permit competing reload agents: "
                + describe(competingAgents) + ". Remove them from bootRun jvmArgs.");
        }
        if (!allowThirdPartyAgents) {
            final List<String> disallowedAgents = extraAgents.stream()
                .filter(argument -> !isAllowedIdeAgent(argument))
                .toList();
            if (!disallowedAgents.isEmpty()) {
                throw new GradleException(taskPath + " found third-party Java agents alongside Triumph Reload: "
                    + describe(disallowedAgents) + ". Remove them from bootRun, or opt in with "
                    + "triumphReload.allowThirdPartyAgents = true (-Ptriumph.reload.allow-third-party-agents=true) "
                    + "if they do not compete with class reloading.");
            }
        }
        if (allArguments.stream().anyMatch(argument -> argument.startsWith("-XX:HotswapAgent"))) {
            throw new GradleException(taskPath + " does not load HotswapAgent. Remove all -XX:HotswapAgent options.");
        }
    }

    static boolean isJetBrainsVendor(final String vendor) {
        return vendor.toLowerCase(Locale.ROOT).contains("jetbrains");
    }

    private static String agentJarFileName(final String javaAgentArgument) {
        final String spec = javaAgentArgument.substring("-javaagent:".length());
        final int equalsIndex = spec.indexOf('=');
        final String path = equalsIndex >= 0 ? spec.substring(0, equalsIndex) : spec;
        final int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return (slash >= 0 ? path.substring(slash + 1) : path).toLowerCase(Locale.ROOT);
    }

    private static boolean isCompetingReloadAgent(final String javaAgentArgument) {
        final String fileName = agentJarFileName(javaAgentArgument);
        return fileName.contains("jrebel")
            || fileName.contains("springloaded")
            || fileName.contains("hotswap-agent")
            || fileName.contains("hotswapagent")
            || fileName.contains("gragent")
            || fileName.contains("triumph-reload-agent");
    }

    private static boolean isAllowedIdeAgent(final String javaAgentArgument) {
        final String fileName = agentJarFileName(javaAgentArgument);
        return fileName.equals("debugger-agent.jar")
            || (fileName.startsWith("debugger-agent-") && fileName.endsWith(".jar"))
            || fileName.equals("idea_rt.jar")
            || (fileName.startsWith("idea_rt-") && fileName.endsWith(".jar"));
    }

    private static boolean hasGrailsAppPlugin(final Project project) {
        return GRAILS_APP_PLUGINS.stream().anyMatch(pluginId -> project.getPluginManager().hasPlugin(pluginId));
    }

    private static void configureSpringConventions(final Project project, final TriumphReloadExtension extension) {
        project.getDependencies().add(RUNTIME_CONFIGURATION, springAdapterDependency(project));
        extension.getFramework().convention("spring");
        extension.getAttach().convention("auto");
    }

    private static void configureGrailsConventions(
        final Project project,
        final SourceSet main,
        final TriumphReloadExtension extension
    ) {
        project.getDependencies().add(RUNTIME_CONFIGURATION, grailsAdapterDependency(project));
        extension.getFramework().convention("grails");
        extension.getAttach().convention("auto");
        final Directory projectDirectory = project.getLayout().getProjectDirectory();
        extension.getSourceRoots().convention(project.provider(() -> grailsSourceRoots(project, main)));
        extension.getOutputDirectory().convention(project.getLayout().getBuildDirectory().dir("classes/groovy/main"));
    }

    static List<Directory> grailsSourceRoots(final Directory projectDirectory) {
        return List.of(
            projectDirectory.dir("grails-app/init"),
            projectDirectory.dir("grails-app/controllers"),
            projectDirectory.dir("grails-app/domain"),
            projectDirectory.dir("grails-app/services"),
            projectDirectory.dir("grails-app/commands"),
            projectDirectory.dir("grails-app/taglib"),
            projectDirectory.dir("grails-app/utils"),
            projectDirectory.dir("grails-app/conf"),
            projectDirectory.dir("grails-app/views"),
            projectDirectory.dir("grails-app/i18n"),
            projectDirectory.dir("src/main/resources"));
    }

    static List<Directory> grailsSourceRoots(final Project project, final SourceSet main) {
        final List<Directory> roots = new ArrayList<>(grailsSourceRoots(project.getLayout().getProjectDirectory()));
        roots.addAll(mainSourceRoots(project, main));
        return distinctDirectories(roots);
    }

    static List<Directory> mainSourceRoots(final Project project, final SourceSet main) {
        final List<Directory> roots = new ArrayList<>();
        main.getAllJava().getSrcDirs().forEach(source -> roots.add(directory(project, source)));
        main.getAllSource().getSrcDirs().forEach(source -> roots.add(directory(project, source)));
        return distinctDirectories(roots);
    }

    private static Directory directory(final Project project, final File source) {
        return project.getLayout().dir(project.provider(() -> source)).get();
    }

    private static List<Directory> distinctDirectories(final List<Directory> roots) {
        final Map<Path, Directory> distinct = new LinkedHashMap<>();
        for (final Directory root : roots) {
            distinct.putIfAbsent(root.getAsFile().toPath().toAbsolutePath().normalize(), root);
        }
        return List.copyOf(distinct.values());
    }

    private static Object agentDependency(final Project project) {
        final Project agentProject = project.getRootProject().findProject(":triumph-reload-agent");
        if (agentProject != null) {
            return project.getDependencies().project(Map.of("path", ":triumph-reload-agent"));
        }
        return "com.triumphinteractive.reload:triumph-reload-agent:" + coordinateVersion(project);
    }

    private static Object engineDependency(final Project project) {
        final Project engineProject = project.getRootProject().findProject(":triumph-reload-engine");
        if (engineProject != null) {
            return project.getDependencies().project(Map.of("path", ":triumph-reload-engine"));
        }
        return "com.triumphinteractive.reload:triumph-reload-engine:" + coordinateVersion(project);
    }

    private static Object springAdapterDependency(final Project project) {
        final Project springProject = project.getRootProject().findProject(":triumph-reload-spring");
        if (springProject != null) {
            return project.getDependencies().project(Map.of("path", ":triumph-reload-spring"));
        }
        return "com.triumphinteractive.reload:triumph-reload-spring:" + coordinateVersion(project);
    }

    private static Object grailsAdapterDependency(final Project project) {
        final Project grailsProject = project.getRootProject().findProject(":triumph-reload-grails");
        if (grailsProject != null) {
            return project.getDependencies().project(Map.of("path", ":triumph-reload-grails"));
        }
        return "com.triumphinteractive.reload:triumph-reload-grails:" + coordinateVersion(project);
    }

    private static String coordinateVersion(final Project project) {
        final String packaged = publishedVersionIfPresent();
        if (packaged != null) {
            return packaged;
        }
        return String.valueOf(project.getVersion());
    }

    private static String publishedVersionIfPresent() {
        final String version = TriumphReloadPlugin.class.getPackage().getImplementationVersion();
        if (version == null || version.isBlank()) {
            return null;
        }
        return version;
    }

    private static File launcherArtifact() {
        try {
            return Path.of(TriumphReloadLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toFile();
        } catch (final URISyntaxException exception) {
            throw new IllegalStateException("Cannot resolve the Triumph Reload launcher artifact.", exception);
        }
    }

    /**
     * The JVM arguments of the engine. The agent is not among them: see {@link #placeAgentFirst}.
     */
    private record ReloadArgumentProvider(
        TriumphReloadExtension extension,
        Provider<String> resourceOutputDirectory,
        Provider<String> provenanceFile
    ) implements CommandLineArgumentProvider {
        @Override
        public Iterable<String> asArguments() {
            final List<String> arguments = new ArrayList<>(List.of(
                ENHANCED_REDEFINITION_FLAG,
                "-D" + SourceRootsProperty.ENCODED_NAME + "=" + SourceRootsProperty.encode(
                    extension.getSourceRoots().get().stream()
                        .map(directory -> directory.getAsFile().getAbsolutePath()).toList()),
                "-Dtriumph.reload.output-directory=" + extension.getOutputDirectory().get().getAsFile().getAbsolutePath(),
                "-D" + CompilationProvenance.FILE_PROPERTY + "=" + provenanceFile.get(),
                "-Dtriumph.reload.poll-interval-ms=" + extension.getPollInterval().get().toMillis(),
                "-Dtriumph.reload.quiet-period-ms=" + extension.getQuietPeriod().get().toMillis(),
                "-Dtriumph.reload.port=" + extension.getPort().get(),
                "-Dtriumph.reload.application-main-class=" + extension.getMainClass().get(),
                "-Dtriumph.reload.framework=" + extension.getFramework().get(),
                "-Dtriumph.reload.attach=" + extension.getAttach().get(),
                "-Dtriumph.reload.resource-output-directory=" + resourceOutputDirectory.get()));
            final Set<String> extensions = additionalWatchedExtensions(extension);
            if (!extensions.isEmpty()) {
                // Left out otherwise, so that a system property set on the task itself keeps working.
                arguments.add("-D" + WatcherConfig.ADDITIONAL_EXTENSIONS + "=" + String.join(",", extensions));
            }
            return arguments;
        }

        private static Set<String> additionalWatchedExtensions(final TriumphReloadExtension extension) {
            try {
                return new TreeSet<>(WatcherConfig.normalizeExtensions(extension.getAdditionalWatchedExtensions().get()));
            } catch (final IllegalArgumentException invalid) {
                throw new GradleException("triumphReload.additionalWatchedExtensions: " + invalid.getMessage() + ".", invalid);
            }
        }
    }
}
