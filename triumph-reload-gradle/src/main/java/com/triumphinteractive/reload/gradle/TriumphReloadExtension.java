package com.triumphinteractive.reload.gradle;

import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.jvm.toolchain.JavaLanguageVersion;

import java.time.Duration;

/**
 * Configures the Triumph Reload development launcher.
 */
public abstract class TriumphReloadExtension {
    /**
     * Whether Triumph Reload tasks execute. Defaults to {@code true}.
     *
     * @return the enabled flag
     */
    public abstract Property<Boolean> getEnabled();

    /**
     * JetBrains Runtime major version used by the development launchers. Supported values are
     * {@code 21} and {@code 25}. Defaults to the {@code triumph.reload.jbr-version} Gradle property, or
     * {@code 21} when that property is absent.
     *
     * @return the JBR language version
     */
    public abstract Property<JavaLanguageVersion> getJbrVersion();

    /**
     * Source directories watched for changes. Defaults to {@code src/main/java} and
     * {@code src/main/resources}. A root that does not exist yet is watched as soon as it is created. At
     * least one root must exist when the application starts.
     *
     * @return the source-root directories
     */
    public abstract ListProperty<Directory> getSourceRoots();

    /**
     * The compiled main Java classes directory. Defaults to the {@code compileJava} destination.
     *
     * @return the classes output directory
     */
    public abstract DirectoryProperty getOutputDirectory();

    /**
     * Maximum delay before polling for source changes. Defaults to 300 ms, matching
     * {@code EngineConfig}.
     *
     * @return the polling interval
     */
    public abstract Property<Duration> getPollInterval();

    /**
     * Required quiet time after an edit before compilation. Defaults to 75 ms, matching
     * {@code EngineConfig}.
     *
     * @return the quiet period
     */
    public abstract Property<Duration> getQuietPeriod();

    /**
     * File extensions to watch in addition to the default ones, such as {@code json} or {@code sql}. A leading
     * dot is optional. Defaults to none. A change to such a file rebuilds the application context, unless the
     * file is in a {@code static}, {@code public}, {@code templates}, {@code views}, or {@code assets} directory.
     *
     * @return the additional file extensions
     */
    public abstract SetProperty<String> getAdditionalWatchedExtensions();

    /**
     * Application port passed to the reload launcher. Defaults to {@code 8080}.
     *
     * @return the application port
     */
    public abstract Property<Integer> getPort();

    /**
     * The application entry point run by {@code triumphReloadRun}. Defaults to the main class from
     * Gradle's {@code application} plugin when that plugin is applied; otherwise it must be set.
     *
     * @return the application main class
     */
    public abstract Property<String> getMainClass();

    /**
     * Detected application framework. {@code java}, {@code spring}, or {@code grails}.
     *
     * @return the framework id
     */
    public abstract Property<String> getFramework();

    /**
     * How the development engine starts. {@code launcher} starts a generic engine before
     * {@code main}. {@code auto} waits for a framework bootstrap listener to attach adapters.
     *
     * @return the attach mode
     */
    public abstract Property<String> getAttach();

    /**
     * Whether non-competing third-party {@code -javaagent} flags are permitted alongside the
     * plugin-owned Triumph agent. Defaults to the {@code triumph.reload.allow-third-party-agents}
     * Gradle property, or {@code false} when absent. Competing reload agents remain rejected.
     *
     * @return the third-party agent opt-in flag
     */
    public abstract Property<Boolean> getAllowThirdPartyAgents();
}
