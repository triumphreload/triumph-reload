package com.triumphinteractive.reload.gradle;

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
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.toolchain.JavaInstallationMetadata;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.jvm.toolchain.JvmVendorSpec;
import org.gradle.process.CommandLineArgumentProvider;

import java.io.File;
import java.io.IOException;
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
            configureBootRun(project, extension, agentClasspath, runtimeClasspath, agentJarPath(project, agentClasspath),
                jbrLauncher, reporting);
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
            final Provider<String> resourceOutput = resourceOutput(project);
            task.getJvmArgumentProviders().add(new ReloadArgumentProvider(extension, agentJarPath, resourceOutput));
            addRuntimeGuard(task, extension, agentJarPath);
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

    private static void configureCompilationProvenance(
        final Project project,
        final SourceSet main,
        final TriumphReloadExtension extension
    ) {
        final Path snapshot = project.getLayout().getBuildDirectory().file(
            "tmp/triumphReload/provenance-source.snapshot").get().getAsFile().toPath();
        final TaskProvider<Task> prepare = project.getTasks().register("prepareTriumphReloadProvenance", task -> {
            task.dependsOn(main.getAllJava().getBuildDependencies());
            task.doLast(ignored -> {
                if (extension.getEnabled().get()) {
                    updateCompilationProvenance(extension, snapshot, true);
                    return;
                }
                try {
                    java.nio.file.Files.deleteIfExists(snapshot);
                } catch (final IOException failure) {
                    throw new GradleException("Could not prepare Triumph Reload compilation provenance.", failure);
                }
            });
        });
        project.getTasks().matching(task -> task.getName().equals(main.getCompileJavaTaskName())
            || task.getName().equals("compileGroovy")).configureEach(task -> {
                task.dependsOn(prepare);
            });
        project.getTasks().named(main.getClassesTaskName()).configure(task -> task.doLast(ignored -> {
            if (extension.getEnabled().get() && java.nio.file.Files.exists(snapshot)) {
                updateCompilationProvenance(extension, snapshot, false);
            }
        }));
    }

    private static void updateCompilationProvenance(
        final TriumphReloadExtension extension,
        final Path snapshot,
        final boolean capture
    ) {
        final List<Path> roots = extension.getSourceRoots().get().stream()
            .map(directory -> directory.getAsFile().toPath())
            .toList();
        final Path output = extension.getOutputDirectory().get().getAsFile().toPath();
        try {
            if (capture) {
                CompilationProvenance.capture(roots, output, snapshot);
            } else {
                CompilationProvenance.publish(roots, output, snapshot);
            }
        } catch (final IOException failure) {
            throw new GradleException("Could not " + (capture ? "capture" : "publish")
                + " Triumph Reload compilation provenance.", failure);
        }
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

    private static void configureBootRun(
        final Project project,
        final TriumphReloadExtension extension,
        final Configuration agentClasspath,
        final Configuration runtimeClasspath,
        final Provider<String> agentJarPath,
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
                        new ReloadArgumentProvider(extension, agentJarPath, resourceOutput));
                    addRuntimeGuard(task, extension, agentJarPath);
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
        task.doFirst(ignored -> validateRuntime(
            task.getPath(), task.getJavaLauncher().get(), task.getAllJvmArgs(),
            agentJarPath.get(), extension.getAllowThirdPartyAgents().get()));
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
        final String requiredAgent = "-javaagent:" + agentJarPath;
        final List<String> agents = allArguments.stream().filter(argument -> argument.startsWith("-javaagent:"))
            .toList();
        final long requiredAgentCount = agents.stream().filter(requiredAgent::equals).count();
        if (requiredAgentCount != 1L) {
            throw new GradleException(taskPath + " requires the plugin-owned Triumph Reload agent exactly once. "
                + "Expected " + requiredAgent + ", found " + agents + ".");
        }
        final List<String> extraAgents = agents.stream()
            .filter(argument -> !requiredAgent.equals(argument))
            .toList();
        final List<String> competingAgents = extraAgents.stream()
            .filter(TriumphReloadPlugin::isCompetingReloadAgent)
            .toList();
        if (!competingAgents.isEmpty()) {
            throw new GradleException(taskPath + " does not permit competing reload agents: " + competingAgents
                + ". Remove them from bootRun jvmArgs.");
        }
        if (!allowThirdPartyAgents) {
            final List<String> disallowedAgents = extraAgents.stream()
                .filter(argument -> !isAllowedIdeAgent(argument))
                .toList();
            if (!disallowedAgents.isEmpty()) {
                throw new GradleException(taskPath + " found third-party Java agents alongside Triumph Reload: "
                    + disallowedAgents + ". Remove them from bootRun, or opt in with "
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

    private record ReloadArgumentProvider(
        TriumphReloadExtension extension,
        Provider<String> agentJarPath,
        Provider<String> resourceOutputDirectory
    ) implements CommandLineArgumentProvider {
        @Override
        public Iterable<String> asArguments() {
            final List<String> arguments = new ArrayList<>(List.of(
                ENHANCED_REDEFINITION_FLAG,
                "-javaagent:" + agentJarPath.get(),
                "-Dtriumph.reload.source-roots=" + extension.getSourceRoots().get().stream()
                    .map(directory -> directory.getAsFile().getAbsolutePath()).reduce((left, right) -> left + ";" + right)
                    .orElseThrow(),
                "-Dtriumph.reload.output-directory=" + extension.getOutputDirectory().get().getAsFile().getAbsolutePath(),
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
