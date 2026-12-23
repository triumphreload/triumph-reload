package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.DefaultPropertiesPropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import java.util.Map;
import com.triumphinteractive.reload.engine.ReloadEngine;

final class SpringReloadAttacherTest {
    @Test
    void freshEnvironmentKeepsDurationConversion() {
        final StandardEnvironment previous = new StandardEnvironment();
        previous.setConversionService(new ApplicationConversionService());
        previous.getPropertySources().addFirst(new MapPropertySource("app", Map.of("timeout", "10s")));

        assertEquals(Duration.ofSeconds(10), previous.getProperty("timeout", Duration.class));
        assertEquals(Duration.ofSeconds(10),
            SpringReloadAttacher.freshEnvironment(previous).getProperty("timeout", Duration.class));
    }

    @AfterEach
    void resetAttachGate() {
        SpringReloadAttacher.resetForTests();
        System.clearProperty("triumph.reload.attach");
        System.clearProperty("triumph.reload.source-roots");
        System.clearProperty("triumph.reload.output-directory");
        System.clearProperty("triumph.reload.resource-output-directory");
        System.clearProperty("triumph.reload.application-main-class");
        System.clearProperty("triumph.reload.poll-interval-ms");
        System.clearProperty("triumph.reload.quiet-period-ms");
    }

    @Test
    void packagePrefixKeepsTheTrailingDot() {
        assertEquals("example.", SpringReloadAttacher.packagePrefix("example.Application"));
        assertEquals("", SpringReloadAttacher.packagePrefix("Application"));
    }

    @Test
    void activeAttachRequiresTheEnhancedJbrRuntime() {
        System.setProperty("triumph.reload.attach", "auto");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final IllegalStateException failure = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> SpringReloadAttacher.attachIfConfigured(context));
            assertTrue(failure.getMessage().contains("requires JetBrains Runtime"));
        }
    }

    @Test
    void aBlankPlainSourceRootIsNeverTheWorkingDirectory(@TempDir final Path directory) throws Exception {
        final Path source = Files.createDirectories(directory.resolve("src/main/java")).toAbsolutePath().normalize();
        final Path resources = directory.resolve("src/main/resources").toAbsolutePath().normalize();

        // Path.of("") is the working directory. As a root, the whole checkout would be watched and compiled.
        System.setProperty("triumph.reload.source-roots", ";" + source + ";; ;" + resources + ";");
        assertEquals(java.util.List.of(source, resources), SpringReloadAttacher.sourceRoots());

        System.setProperty("triumph.reload.source-roots", ";; ;");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, SpringReloadAttacher::sourceRoots);
    }

    @Test
    void attachIsSkippedWhenAutoAttachIsDisabled() {
        System.setProperty("triumph.reload.attach", "launcher");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            assertTrue(SpringReloadAttacher.attachIfConfigured(context).isEmpty());
        }
    }

    @Test
    void attachStartsTheEngineWhenAutoAttachIsEnabled(@TempDir final Path temporaryDirectory) throws Exception {
        final Path source = temporaryDirectory.resolve("src/main/java");
        final Path resources = temporaryDirectory.resolve("src/main/resources");
        final Path classes = temporaryDirectory.resolve("build/classes/java/main");
        final Path resourceOutput = temporaryDirectory.resolve("build/resources/main");
        Files.createDirectories(source);
        Files.createDirectories(resources);
        Files.createDirectories(classes);
        Files.createDirectories(resourceOutput);
        System.setProperty("triumph.reload.attach", "auto");
        System.setProperty("triumph.reload.source-roots", source + ";" + resources);
        System.setProperty("triumph.reload.output-directory", classes.toString());
        System.setProperty("triumph.reload.resource-output-directory", resourceOutput.toString());
        System.setProperty("triumph.reload.application-main-class", "example.Application");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final Optional<ReloadEngine> engine = SpringReloadAttacher.attachIfConfigured(context, () -> { });
            assertTrue(engine.isPresent());
            assertTrue(SpringReloadAttacher.attachIfConfigured(context, () -> { }).isEmpty(), "second attach is a no-op");
            engine.get().close();
        }
    }

    @Test
    void replacementReadsPublishedYamlWithoutLosingCommandLinePrecedence(@TempDir final Path directory) throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"), "greeting: before\n");
        final AnnotationConfigApplicationContext initial = configurationContext(yaml);
        final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
        final AtomicReference<ConfigurableApplicationContext> active = new AtomicReference<>(initial);
        assertEquals("before", initial.getBean("greeting"));
        Files.writeString(yaml, "greeting: after\n");

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
            initial,
            () -> SpringReloadAttacher.replacementContext(initial, directory, directory,
                getClass().getClassLoader(), ConfigurationFixture.class.getName(), Set.of(), profiles),
            () -> SpringReloadAttacher.recoveryContext(initial, ConfigurationFixture.class),
            List.of(), false, active::set));

        assertTrue(result.success(), result::failureReason);
        assertEquals("after", active.get().getBean("greeting"));
        active.get().close();
    }

    @Test
    void failedYamlReplacementRecoversPreviousConfiguration(@TempDir final Path directory) throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"), "greeting: before\n");
        final AnnotationConfigApplicationContext initial = configurationContext(yaml);
        final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
        final AtomicReference<ConfigurableApplicationContext> active = new AtomicReference<>(initial);
        Files.writeString(yaml, "greeting: broken\n");

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
            initial,
            () -> SpringReloadAttacher.replacementContext(initial, directory, directory,
                getClass().getClassLoader(), ConfigurationFixture.class.getName(), Set.of(), profiles),
            () -> {
                try {
                    Files.writeString(yaml, "greeting: before\n");
                } catch (final java.io.IOException exception) {
                    throw new IllegalStateException(exception);
                }
                return SpringReloadAttacher.recoveryContext(initial, ConfigurationFixture.class);
            },
            List.of(), false, active::set));

        assertFalse(result.success());
        assertTrue(result.failureReason().contains("rollback context recovered"), result::failureReason);
        assertEquals("before", active.get().getBean("greeting"));
        active.get().close();
    }

    @Test
    void replacementKeepsCommandLineOverridesAndReloadsActiveProfile(@TempDir final Path directory) throws Exception {
        final Path base = Files.writeString(directory.resolve("application.yml"), "greeting: base\n");
        final Path profile = Files.writeString(directory.resolve("application-dev.yml"), "greeting: profile-before\n");
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs", Map.of(
            "spring.config.location", base.toUri().toString(), "spring.profiles.active", "dev",
            "greeting", "from-cli")));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        final AnnotationConfigApplicationContext initial = new AnnotationConfigApplicationContext();
        initial.setEnvironment(environment);
        initial.register(ConfigurationFixture.class);
        initial.refresh();
        final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
        Files.writeString(profile, "greeting: profile-after\n");
        final AtomicReference<ConfigurableApplicationContext> active = new AtomicReference<>(initial);

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
            initial, () -> SpringReloadAttacher.replacementContext(initial, directory, directory,
                getClass().getClassLoader(), ConfigurationFixture.class.getName(), Set.of(), profiles),
            () -> SpringReloadAttacher.recoveryContext(initial, ConfigurationFixture.class),
            List.of(), false, active::set));

        assertTrue(result.success(), result::failureReason);
        assertEquals("from-cli", active.get().getBean("greeting"));
        assertEquals("profile-after", active.get().getEnvironment().getPropertySources().stream()
            .filter(source -> source.getName().startsWith("Config resource '")).findFirst()
            .orElseThrow().getProperty("greeting"));
        active.get().close();
    }

    @Test
    void replacementSwitchesFileDefinedActiveProfile(@TempDir final Path directory) throws Exception {
        assertProfilesAfterReload(directory,
            "greeting: base\nspring.profiles.active: dev\n",
            "greeting: base\nspring.profiles.active: prod\n",
            Set.of("dev"), Set.of("prod"));
    }

    @Test
    void replacementSwitchesIndexedYamlActiveProfiles(@TempDir final Path directory) throws Exception {
        assertProfilesAfterReload(directory,
            "greeting: base\nspring:\n  profiles:\n    active: [dev]\n",
            "greeting: base\nspring:\n  profiles:\n    active: [prod]\n",
            Set.of("dev"), Set.of("prod"));
    }

    @Test
    void replacementKeepsProgrammaticProfileWhileFileIncludeChanges(@TempDir final Path directory) throws Exception {
        final String before = "greeting: base\nspring.profiles.active: dev\nspring.profiles.include: extra\n";
        final Path yaml = Files.writeString(directory.resolve("application.yml"), before);
        final StandardEnvironment environment = environmentFor(yaml);
        environment.setActiveProfiles("manual");
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        try (AnnotationConfigApplicationContext initial = contextFor(environment)) {
            final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
            assertEquals(List.of("manual"), profiles.active());
            Files.writeString(yaml, "greeting: base\nspring.profiles.active: prod\nspring.profiles.include: other\n");
            final ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(
                initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                Set.of(), profiles);
            try {
                assertEquals(Set.of("manual", "prod", "other"),
                    Set.of(replacement.getEnvironment().getActiveProfiles()));
                Files.writeString(yaml, "greeting: base\nspring.profiles.active: prod\n");
                final ConfigurableApplicationContext next = SpringReloadAttacher.replacementContext(
                    replacement, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                    Set.of(), profiles);
                try {
                    assertEquals(Set.of("manual", "prod"), Set.of(next.getEnvironment().getActiveProfiles()));
                } finally {
                    next.close();
                }
            } finally {
                replacement.close();
            }
        }
    }

    @Test
    void replacementReexpandsProgrammaticGroupAfterFileChange(@TempDir final Path directory) throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"),
            "greeting: base\nspring.profiles.group.manual: old-member\n");
        final StandardEnvironment environment = environmentFor(yaml);
        // Equivalent to SpringApplication.setAdditionalProfiles("manual") during Boot processing.
        ConfigDataEnvironmentPostProcessor.applyTo(environment, null, null, List.of("manual"));
        try (AnnotationConfigApplicationContext initial = contextFor(environment)) {
            assertEquals(Set.of("manual", "old-member"), Set.of(initial.getEnvironment().getActiveProfiles()));
            final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
            assertEquals(List.of("manual"), profiles.active());
            Files.writeString(yaml, "greeting: base\nspring.profiles.group.manual: new-member\n");
            final ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(
                initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                Set.of(), profiles);
            try {
                assertEquals(Set.of("manual", "new-member"),
                    Set.of(replacement.getEnvironment().getActiveProfiles()));
            } finally {
                replacement.close();
            }
        }
    }

    @Test
    void replacementPreservesLowPriorityPropertySourceBelowConfigData(@TempDir final Path directory) throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"), "greeting: config-before\n");
        final StandardEnvironment environment = environmentFor(yaml);
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        environment.getPropertySources().addLast(new MapPropertySource("propertySource", Map.of("greeting", "low")));
        try (AnnotationConfigApplicationContext initial = contextFor(environment)) {
            assertEquals("config-before", initial.getBean("greeting"));
            final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
            Files.writeString(yaml, "greeting: config-after\n");
            final ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(
                initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                Set.of(), profiles);
            try {
                assertEquals("config-after", replacement.getEnvironment().getProperty("greeting"));
                replacement.refresh();
                assertEquals("config-after", replacement.getBean("greeting"));
            } finally {
                replacement.close();
            }
        }
    }

    @Test
    void replacementReloadsConfigTreeImportWithoutReusingOldTree(@TempDir final Path directory) throws Exception {
        final Path tree = Files.createDirectories(directory.resolve("configtree"));
        final Path treeValue = Files.writeString(tree.resolve("greeting"), "from-tree");
        final Path yaml = Files.writeString(directory.resolve("application.yml"),
            "greeting: from-file\nspring.config.import: optional:configtree:"
                + tree.toString().replace('\\', '/') + "/\n");
        final StandardEnvironment environment = environmentFor(yaml);
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        try (AnnotationConfigApplicationContext initial = contextFor(environment)) {
            assertEquals("from-tree", initial.getBean("greeting"));
            final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
            final ConfigurableApplicationContext unchanged = SpringReloadAttacher.replacementContext(
                initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                Set.of(), profiles);
            try {
                unchanged.refresh();
                assertEquals("from-tree", unchanged.getBean("greeting"));
                Files.writeString(treeValue, "updated-tree");
                final ConfigurableApplicationContext changed = SpringReloadAttacher.replacementContext(
                    unchanged, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                    Set.of(), profiles);
                try {
                    changed.refresh();
                    assertEquals("updated-tree", changed.getBean("greeting"));
                } finally {
                    changed.close();
                }
            } finally {
                unchanged.close();
            }
        }
    }

    @Test
    void defaultPropertiesConfigLocationSurvivesTwoRebuildsAtLowestPrecedence(@TempDir final Path directory)
        throws Exception {
        final Path yaml = Files.writeString(directory.resolve("settings.yml"),
            "greeting: first\nspring.profiles.active: [dev]\n");
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new DefaultPropertiesPropertySource(Map.of(
            "spring.config.location", yaml.toUri().toString(), "greeting", "default")));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        environment.getPropertySources().addBefore(DefaultPropertiesPropertySource.NAME,
            new MapPropertySource("propertySource", Map.of("greeting", "low")));
        try (AnnotationConfigApplicationContext initial = contextFor(environment)) {
            assertEquals("first", initial.getBean("greeting"));
            final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
            assertEquals(List.of(), profiles.active());
            Files.writeString(yaml, "greeting: second\nspring.profiles.active: [prod]\n");
            final ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(
                initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                Set.of(), profiles);
            try {
                replacement.refresh();
                assertEquals("second", replacement.getBean("greeting"));
                assertEquals(Set.of("prod"), Set.of(replacement.getEnvironment().getActiveProfiles()));
                Files.writeString(yaml, "greeting: third\nspring.profiles.active: [qa]\n");
                final ConfigurableApplicationContext next = SpringReloadAttacher.replacementContext(
                    replacement, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(),
                    Set.of(), profiles);
                try {
                    next.refresh();
                    assertEquals("third", next.getBean("greeting"));
                    assertEquals(Set.of("qa"), Set.of(next.getEnvironment().getActiveProfiles()));
                    final List<String> names = next.getEnvironment().getPropertySources().stream()
                        .map(source -> source.getName()).toList();
                    assertEquals(DefaultPropertiesPropertySource.NAME, names.getLast());
                    assertEquals(1, names.stream().filter(DefaultPropertiesPropertySource.NAME::equals).count());
                    assertTrue(names.indexOf("propertySource") < names.indexOf(DefaultPropertiesPropertySource.NAME));
                } finally {
                    next.close();
                }
            } finally {
                replacement.close();
            }
        }
    }

    @Test
    void replacementDropsRemovedFileDefinedInclude(@TempDir final Path directory) throws Exception {
        assertProfilesAfterReload(directory,
            "greeting: base\nspring.profiles.active: dev\nspring.profiles.include: extra\n",
            "greeting: base\nspring.profiles.active: dev\n",
            Set.of("dev", "extra"), Set.of("dev"));
    }

    @Test
    void replacementUpdatesFileDefinedProfileGroup(@TempDir final Path directory) throws Exception {
        assertProfilesAfterReload(directory,
            "greeting: base\nspring.profiles.active: dev\nspring.profiles.group.dev: extra\n",
            "greeting: base\nspring.profiles.active: dev\nspring.profiles.group.dev: other\n",
            Set.of("dev", "extra"), Set.of("dev", "other"));
    }

    @Test
    void replacementKeepsExplicitProfilesWithoutFileProfileInputs(@TempDir final Path directory) throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"), "greeting: base\n");
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs",
            Map.of("spring.config.location", yaml.toUri().toString())));
        environment.setActiveProfiles("manual");
        environment.setDefaultProfiles("fallback");
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        final AnnotationConfigApplicationContext initial = new AnnotationConfigApplicationContext();
        initial.setEnvironment(environment);
        initial.register(ConfigurationFixture.class);
        initial.refresh();
        final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
        final ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(
            initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(), Set.of(),
            profiles);
        try {
            assertEquals(Set.of("manual"), Set.of(replacement.getEnvironment().getActiveProfiles()));
            assertEquals(Set.of("fallback"), Set.of(replacement.getEnvironment().getDefaultProfiles()));
        } finally {
            replacement.close();
            initial.close();
        }
    }

    @Test
    void commandLineProfileStillOverridesChangedYaml(@TempDir final Path directory) throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"),
            "greeting: base\nspring.profiles.active: dev\n");
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs", Map.of(
            "spring.config.location", yaml.toUri().toString(), "spring.profiles.active", "manual")));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        final AnnotationConfigApplicationContext initial = new AnnotationConfigApplicationContext();
        initial.setEnvironment(environment);
        initial.register(ConfigurationFixture.class);
        initial.refresh();
        final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
        try {
            Files.writeString(yaml, "greeting: updated\nspring.profiles.active: prod\n");
            final ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(
                initial, directory, directory, getClass().getClassLoader(), ConfigurationFixture.class.getName(), Set.of(),
                profiles);
            try {
                assertEquals(Set.of("manual"), Set.of(replacement.getEnvironment().getActiveProfiles()));
            } finally {
                replacement.close();
            }
        } finally {
            initial.close();
        }
    }

    private static void assertProfilesAfterReload(final Path directory, final String before, final String after,
                                                  final Set<String> oldProfiles, final Set<String> newProfiles)
        throws Exception {
        final Path yaml = Files.writeString(directory.resolve("application.yml"), before);
        final AnnotationConfigApplicationContext initial = configurationContext(yaml);
        final SpringReloadAttacher.ProfileInputs profiles = profileInputs(initial);
        final AtomicReference<ConfigurableApplicationContext> active = new AtomicReference<>(initial);
        try {
            assertEquals(oldProfiles, Set.of(initial.getEnvironment().getActiveProfiles()));
            Files.writeString(yaml, after);
            final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
                initial, () -> SpringReloadAttacher.replacementContext(initial, directory, directory,
                    SpringReloadAttacherTest.class.getClassLoader(), ConfigurationFixture.class.getName(), Set.of(), profiles),
                () -> SpringReloadAttacher.recoveryContext(initial, ConfigurationFixture.class),
                List.of(), false, active::set));
            assertTrue(result.success(), result::failureReason);
            assertEquals(newProfiles, Set.of(active.get().getEnvironment().getActiveProfiles()));
        } finally {
            active.get().close();
        }
    }

    private static AnnotationConfigApplicationContext configurationContext(final Path yaml) {
        final StandardEnvironment environment = environmentFor(yaml);
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return contextFor(environment);
    }

    private static StandardEnvironment environmentFor(final Path yaml) {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs",
            Map.of("spring.config.location", yaml.toUri().toString())));
        return environment;
    }

    private static AnnotationConfigApplicationContext contextFor(final StandardEnvironment environment) {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.register(ConfigurationFixture.class);
        context.refresh();
        return context;
    }

    private static SpringReloadAttacher.ProfileInputs profileInputs(final ConfigurableApplicationContext context) {
        return SpringReloadAttacher.captureProfileInputs(context.getEnvironment(), context.getClassLoader());
    }

    @Configuration(proxyBeanMethods = false)
    static class ConfigurationFixture {
        @Bean
        String greeting(@Value("${greeting}") final String greeting) {
            if ("broken".equals(greeting)) {
                throw new IllegalStateException("rejected new config");
            }
            return greeting;
        }
    }
}

