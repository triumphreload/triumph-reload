package com.triumphinteractive.reload.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.Directory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.TaskAction;
import org.gradle.jvm.toolchain.JavaInstallationMetadata;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.work.DisableCachingByDefault;

import java.time.Duration;
import java.util.List;
import java.util.TreeSet;
import com.triumphinteractive.reload.watch.WatcherConfig;

/**
 * Prints the resolved Triumph Reload configuration and JVM redefinition capability diagnostics.
 */
@DisableCachingByDefault(because = "Prints live JVM diagnostics and has no cacheable outputs")
public abstract class TriumphReloadInfoTask extends DefaultTask {
    /**
     * Source roots included in the reload watch set.
     *
     * @return the source-root directories
     */
    @Input
    public abstract ListProperty<Directory> getSourceRoots();

    /**
     * Compiled classes directory used for reload output.
     *
     * @return the output directory
     */
    @Input
    public abstract Property<String> getOutputDirectory();

    /**
     * Configured source polling interval.
     *
     * @return the polling interval
     */
    @Input
    public abstract Property<Duration> getPollInterval();

    /**
     * Configured source-change quiet period.
     *
     * @return the quiet period
     */
    @Input
    public abstract Property<Duration> getQuietPeriod();

    /**
     * File extensions that the application watches in addition to the default ones. They come from the
     * {@code triumphReload} extension or, when it names none, from the system property
     * {@code triumph.reload.additionalWatchedExtensions} of {@code bootRun}, or of {@code triumphReloadRun} in a
     * project without {@code bootRun}.
     *
     * @return the additional file extensions
     */
    @Input
    public abstract SetProperty<String> getAdditionalWatchedExtensions();

    /**
     * Configured application port.
     *
     * @return the application port
     */
    @Input
    public abstract Property<Integer> getPort();

    /**
     * Resolved Java agent archive path.
     *
     * @return the agent archive path
     */
    @Input
    public abstract Property<String> getAgentJarPath();

    /**
     * Application entry point, if configured.
     *
     * @return the application main class
     */
    @Input
    @Optional
    public abstract Property<String> getMainClass();

    /**
     * Detected application framework.
     *
     * @return {@code java}, {@code spring}, or {@code grails}
     */
    @Input
    @Optional
    public abstract Property<String> getFramework();

    /**
     * Engine attach mode.
     *
     * @return {@code launcher} or {@code auto}
     */
    @Input
    @Optional
    public abstract Property<String> getAttach();

    /**
     * Requested JBR major version for development launchers.
     *
     * @return the JBR major version
     */
    @Input
    public abstract Property<String> getJbrVersion();

    /**
     * Report lines for the final Java launcher of {@code bootRun}, or of {@code triumphReloadRun} in a
     * project without {@code bootRun}.
     *
     * @return the resolved launcher details, or the reason it could not be resolved
     */
    @Input
    public abstract ListProperty<String> getReloadRuntime();

    /** Prints the diagnostic report. */
    @TaskAction
    public void printConfiguration() {
        final List<String> sourceRoots = getSourceRoots().get().stream()
            .map(directory -> directory.getAsFile().getAbsolutePath())
            .toList();
        getLogger().lifecycle("Triumph Reload configuration:");
        getLogger().lifecycle("  source roots: {}", sourceRoots);
        getLogger().lifecycle("  output directory: {}", getOutputDirectory().get());
        getLogger().lifecycle("  poll interval: {}", getPollInterval().get());
        getLogger().lifecycle("  quiet period: {}", getQuietPeriod().get());
        getLogger().lifecycle("  watched extensions: {}", new TreeSet<>(WatcherConfig.defaults()
            .withAdditionalExtensions(getAdditionalWatchedExtensions().get()).includedExtensions()));
        getLogger().lifecycle("  port: {}", getPort().get());
        getLogger().lifecycle("  main class: {}", getMainClass().getOrElse("<not configured>"));
        getLogger().lifecycle("  framework: {}", getFramework().getOrElse("java"));
        getLogger().lifecycle("  attach: {}", getAttach().getOrElse("launcher"));
        getLogger().lifecycle("  development runtime: JBR {} via Gradle toolchains", getJbrVersion().get());
        getLogger().lifecycle("  agent jar: {}", getAgentJarPath().get());
        getReloadRuntime().get().forEach(line -> getLogger().lifecycle("  {}", line));
        getLogger().lifecycle("  Gradle daemon JVM (runs the build, not the application): {} ({})",
            System.getProperty("java.vm.name", "unknown"), System.getProperty("java.vm.vendor", "unknown"));
    }

    static List<String> describeRuntime(final JavaLauncher launcher) {
        final JavaInstallationMetadata metadata = launcher.getMetadata();
        return describeRuntime(launcher.getExecutablePath().getAsFile().getAbsolutePath(), metadata.getVendor(),
            metadata.getJavaRuntimeVersion(), metadata.getLanguageVersion().asInt());
    }

    static List<String> describeRuntime(
        final String executable,
        final String vendor,
        final String version,
        final int major
    ) {
        final boolean jetBrainsRuntime = TriumphReloadPlugin.isJetBrainsVendor(vendor);
        final boolean enhanced = jetBrainsRuntime && (major == 21 || major == 25);
        return List.of(
            "bootRun JVM: " + executable,
            "bootRun JVM vendor: " + vendor,
            "bootRun JVM version: " + version,
            "bootRun JVM is JetBrains Runtime: " + jetBrainsRuntime,
            "enhanced class redefinition: " + enhanced
                + (enhanced ? " (bootRun adds -XX:+AllowEnhancedClassRedefinition)" : " (requires JBR 21 or 25)"));
    }

    static List<String> describeUnresolvedRuntime(final Throwable failure) {
        return List.of(
            "bootRun JVM: not resolved: " + failure.getMessage(),
            "enhanced class redefinition: unknown until the bootRun JVM resolves");
    }
}
