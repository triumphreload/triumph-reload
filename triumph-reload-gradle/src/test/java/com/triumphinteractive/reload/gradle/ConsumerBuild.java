package com.triumphinteractive.reload.gradle;

import org.gradle.testkit.runner.GradleRunner;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Starts the nested builds of these tests with the framework versions of the build under test.
 *
 * <p>A consumer that includes the Triumph build configures it again. Without these {@code -P} arguments, the
 * included build would read the defaults in {@code gradle.properties}, although this build was started with others.</p>
 */
final class ConsumerBuild {
    private static final List<String> VERSION_PROPERTIES =
        List.of("springBootVersion", "grailsVersion", "groovyVersion");

    private ConsumerBuild() {
    }

    static GradleRunner runner(final Path projectDirectory, final String... arguments) {
        return GradleRunner.create().withProjectDir(projectDirectory.toFile())
            .withArguments(Stream.concat(Stream.of(arguments), frameworkArguments().stream()).toList());
    }

    static List<String> frameworkArguments() {
        return VERSION_PROPERTIES.stream().map(property -> "-P" + property + "=" + frameworkVersion(property)).toList();
    }

    /** The version this build really uses, including a {@code -P} override that {@code gradle.properties} doesn't show. */
    static String frameworkVersion(final String property) {
        final String version = System.getProperty("triumph.test." + property);
        assertNotNull(version, "The Gradle test task must pass triumph.test." + property + ".");
        return version;
    }

    /** Checks that the output of a {@code dependencies} task selects one version of a group, the one of this build. */
    static void assertResolves(final String dependencies, final String group, final String property) {
        final Set<String> selected = new TreeSet<>();
        final var modules = Pattern.compile("--- " + Pattern.quote(group) + ":[^:\\s]+(?::(\\S+))?(?: -> (\\S+))?")
            .matcher(dependencies);
        while (modules.find()) {
            selected.add(String.valueOf(modules.group(2) == null ? modules.group(1) : modules.group(2)));
        }
        assertEquals(Set.of(frameworkVersion(property)), selected, () -> group + " in:\n" + dependencies);
    }
}
