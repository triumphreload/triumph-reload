package com.triumphinteractive.reload.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.Directory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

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

    /** Prints the diagnostic report. */
    @TaskAction
    public void printConfiguration() {
        final List<String> sourceRoots = getSourceRoots().get().stream()
            .map(directory -> directory.getAsFile().getAbsolutePath())
            .toList();
        final String vmName = System.getProperty("java.vm.name", "unknown");
        final String vmVendor = System.getProperty("java.vm.vendor", "unknown");
        getLogger().lifecycle("Triumph Reload configuration:");
        getLogger().lifecycle("  source roots: {}", sourceRoots);
        getLogger().lifecycle("  output directory: {}", getOutputDirectory().get());
        getLogger().lifecycle("  poll interval: {}", getPollInterval().get());
        getLogger().lifecycle("  quiet period: {}", getQuietPeriod().get());
        getLogger().lifecycle("  port: {}", getPort().get());
        getLogger().lifecycle("  main class: {}", getMainClass().getOrElse("<not configured>"));
        getLogger().lifecycle("  framework: {}", getFramework().getOrElse("java"));
        getLogger().lifecycle("  attach: {}", getAttach().getOrElse("launcher"));
        getLogger().lifecycle("  development runtime: JBR {} via Gradle toolchains", getJbrVersion().get());
        getLogger().lifecycle("  agent jar: {}", getAgentJarPath().get());
        getLogger().lifecycle("  JVM: {} ({})", vmName, vmVendor);
        getLogger().lifecycle("  enhanced class redefinition: {}", hasEnhancedClassRedefinition(vmName, vmVendor));
    }

    private static boolean hasEnhancedClassRedefinition(final String vmName, final String vmVendor) {
        final String normalizedName = vmName.toLowerCase(Locale.ROOT);
        final String normalizedVendor = vmVendor.toLowerCase(Locale.ROOT);
        final boolean jetBrainsRuntime = normalizedVendor.contains("jetbrains")
            || normalizedName.contains("jetbrains") || normalizedName.contains("jbr");
        return jetBrainsRuntime && ManagementFactory.getRuntimeMXBean().getInputArguments()
            .contains("-XX:+AllowEnhancedClassRedefinition");
    }
}
