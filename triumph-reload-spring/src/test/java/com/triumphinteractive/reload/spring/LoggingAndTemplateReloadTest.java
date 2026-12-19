package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.boot.env.PropertySourceLoader;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.ui.freemarker.FreeMarkerConfigurationFactoryBean;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.FileTemplateResolver;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.ContextRebuildHandler;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;

class LoggingAndTemplateReloadTest {
    private static final String LOGGER = "com.triumphinteractive.reload.logging.reload";

    @Test
    void loggingLevelChangeTakesEffectWithoutContextRebuild(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(source, "logging.level." + LOGGER + "=DEBUG\n");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=ERROR\n");
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.ERROR);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, LoggingSystem.get(getClass().getClassLoader())
                .getLoggerConfiguration(LOGGER).getConfiguredLevel());
        } finally {
            LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, null);
        }
    }

    @Test
    void loggingLevelInYamlTakesEffectWithoutContextRebuild(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.yml");
        Files.writeString(source, "logging:\n  level:\n    " + LOGGER + ": DEBUG\n");
        Files.writeString(output.resolve("application.yml"), "logging:\n  level:\n    " + LOGGER + ": INFO\n");
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.INFO);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.yml");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, LoggingSystem.get(getClass().getClassLoader())
                .getLoggerConfiguration(LOGGER).getConfiguredLevel());
        } finally {
            LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, null);
        }
    }

    @Test
    void invalidLogbackXmlIsNotAppliedAndKeepsThePreviousConfiguration(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("logback-spring.xml");
        final String valid = logback("ERROR");
        final byte[] previous = valid.getBytes(StandardCharsets.UTF_8);
        Files.writeString(source, "<configuration><logger name=\"" + LOGGER + "\" level=\"DEBUG\"></configuration>");
        Files.write(output.resolve("logback-spring.xml"), previous);
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.ERROR);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertFalse(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertEquals(valid, Files.readString(output.resolve("logback-spring.xml")));
            assertEquals(LogLevel.ERROR, LoggingSystem.get(getClass().getClassLoader())
                .getLoggerConfiguration(LOGGER).getConfiguredLevel());
        } finally {
            ensureLogging();
            LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, null);
        }
    }

    @Test
    void validLogbackXmlReconfiguresWithoutContextRebuild(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("logback-spring.xml");
        Files.writeString(source, logback("DEBUG"));
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, LoggingSystem.get(getClass().getClassLoader())
                .getLoggerConfiguration(LOGGER).getConfiguredLevel());
        } finally {
            ensureLogging();
        }
    }

    @Test
    void logbackReloadReappliesApplicationConfigLevelsLikeBootStartup(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("logback-spring.xml");
        final String xmlOnly = LOGGER + ".xml";
        Files.writeString(source, logback("DEBUG").replace("</configuration>",
            "  <logger name=\"" + xmlOnly + "\" level=\"TRACE\"/>\n</configuration>"));
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=WARN\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            final LoggingSystem system = LoggingSystem.get(getClass().getClassLoader());
            assertEquals(LogLevel.TRACE, system.getLoggerConfiguration(xmlOnly).getConfiguredLevel());
            assertEquals(LogLevel.WARN, system.getLoggerConfiguration(LOGGER).getConfiguredLevel());
        } finally {
            ensureLogging();
        }
    }

    @Test
    void higherPrecedenceLevelOverrideSurvivesAConfigFileLevelEdit(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(source, "logging.level." + LOGGER + "=DEBUG\n");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.WARN);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "commandLineArgs", java.util.Map.of("logging.level." + LOGGER, "WARN")));
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.WARN, LoggingSystem.get(getClass().getClassLoader())
                .getLoggerConfiguration(LOGGER).getConfiguredLevel());
            assertEquals("logging.level." + LOGGER + "=DEBUG\n", Files.readString(output.resolve("application.properties")));
        } finally {
            LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, null);
        }
    }

    @Test
    void maskedNonLoggingChangeInAnotherYamlDocumentStillRequiresContextRebuild(@TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.yml");
        final String profileDocument = "---\nspring.config.activate.on-profile: prod\nserver.port: 9090\n";
        Files.writeString(source, "server.port: 8081\nlogging.level." + LOGGER + ": DEBUG\n" + profileDocument);
        Files.writeString(output.resolve("application.yml"),
            "server.port: 8080\nlogging.level." + LOGGER + ": INFO\n" + profileDocument);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(
                    Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
        }
    }

    @Test
    void log4j2FileKeepsTheRebuildWhileLogbackIsActive(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("log4j2-spring.xml");
        Files.writeString(source, "<Configuration/>");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(
                    Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
        }
    }

    @Test
    void nonLoggingYamlChangeStillRequiresContextRebuild(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.yml");
        Files.writeString(source, "server:\n  port: 8081\nlogging:\n  level:\n    " + LOGGER + ": DEBUG\n");
        Files.writeString(output.resolve("application.yml"), "server:\n  port: 8080\nlogging:\n  level:\n    " + LOGGER + ": INFO\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(
                    Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertFalse(outcome.applied(), outcome::detail);
        }
    }

    @Test
    void thymeleafTemplateEditIsVisibleWithoutRebuild(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("templates/page.html");
        Files.createDirectories(source.getParent());
        Files.createDirectories(output.resolve("templates"));
        final Path published = output.resolve("templates/page.html");
        Files.writeString(published, "<p>old</p>");
        final FileTemplateResolver resolver = new FileTemplateResolver();
        resolver.setPrefix(output.resolve("templates").toAbsolutePath() + java.io.File.separator);
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        resolver.setCacheable(true);
        resolver.setCacheTTLMs(3_600_000L);
        final SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        final Context model = new Context();
        assertTrue(engine.process("page", model).contains("old"));
        Files.writeString(source, "<p>new</p>");
        assertTrue(engine.process("page", model).contains("old"), "cached template must stay stale until eviction");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("templateEngine", engine);
            context.refresh();
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(source));
            assertTrue(outcome.success(), outcome::detail);
            assertTrue(engine.process("page", model).contains("new"), outcome::detail);
        }
    }

    @Test
    void freemarkerMustacheAndPebbleExtensionsClearTheirCaches(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path freemarker = write(sourceRoot, output, "mail/note.ftlh", "new");
        final Path mustache = write(sourceRoot, output, "mail/note.mustache", "new");
        final Path pebble = write(sourceRoot, output, "mail/note.peb", "new");
        final FreeMarkerLike freeMarker = new FreeMarkerLike();
        final MustacheViewResolver mustacheResolver = new MustacheViewResolver();
        final PebbleEngine pebbleEngine = new PebbleEngine();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("freeMarker", freeMarker);
            context.getBeanFactory().registerSingleton("mustache", mustacheResolver);
            context.getBeanFactory().registerSingleton("pebble", pebbleEngine);
            context.refresh();
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(freemarker, mustache, pebble));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(1, freeMarker.clears);
            assertEquals(1, mustacheResolver.clears);
            assertEquals(1, pebbleEngine.clears);
            assertEquals("new", Files.readString(output.resolve("mail/note.ftlh")));
        }
    }

    @Test
    void levelEditInABootApplicationTakesEffectDespiteTheAggregatePropertySource(@TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        Files.writeString(source, "logging.level." + LOGGER + "=DEBUG\n");
        final SpringApplication application = new SpringApplication(BootConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setRegisterShutdownHook(false);
        try (ConfigurableApplicationContext context = application.run(
            "--spring.config.location=" + output.toUri(), "--logging.register-shutdown-hook=false")) {
            assertEquals(LogLevel.INFO, level(LOGGER));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void unchangedProfileFileKeepsPrecedenceOverAnEditedBaseFile(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        Files.writeString(output.resolve("application-dev.properties"), "logging.level." + LOGGER + "=WARN\n");
        Files.writeString(source, "logging.level." + LOGGER + "=DEBUG\n");
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.WARN);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("dev");
            context.refresh();
            bootLoaded(context, output, "application-dev.properties", "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.WARN, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void levelRemovedFromAProfileFileFallsBackToTheBaseFile(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application-dev.properties");
        final String other = "logging.level." + LOGGER + ".other=ERROR\n";
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        Files.writeString(output.resolve("application-dev.properties"), "logging.level." + LOGGER + "=WARN\n" + other);
        Files.writeString(source, other);
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.WARN);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("dev");
            context.refresh();
            bootLoaded(context, output, "application-dev.properties", "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.INFO, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void builtInAndEnvironmentLoggerGroupsConfigureTheirMembers(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(output.resolve("application.properties"), "logging.level.sql=INFO\nlogging.level.triumph=INFO\n");
        Files.writeString(source, "logging.level.sql=DEBUG\nlogging.level.triumph=DEBUG\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                "test", Map.of("logging.group.triumph", LOGGER + ".a," + LOGGER + ".b")));
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, level("org.hibernate.SQL"), outcome::detail);
            assertEquals(LogLevel.DEBUG, level(LOGGER + ".a"), outcome::detail);
            assertEquals(LogLevel.DEBUG, level(LOGGER + ".b"), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void levelPlaceholdersResolveThroughTheEnvironment(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        Files.writeString(source, "logging.level." + LOGGER + "=${app.log-level}\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                "test", Map.of("app.log-level", "DEBUG")));
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void removingTheRootLevelRestoresTheConfiguredRootLevel(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final LogLevel configuredRoot = level(null);
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        final String other = "logging.level." + LOGGER + "=INFO\n";
        Files.writeString(output.resolve("application.properties"), "logging.level.root=WARN\n" + other);
        Files.writeString(source, other);
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(null, LogLevel.WARN);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(configuredRoot, level(null), outcome::detail);
            assertEquals(LogLevel.INFO, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void removingLevelReinitializesSpringPropertyAgainstUpdatedConfig(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        final String retained = "logging.level." + LOGGER + ".other=INFO\n";
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=ERROR\n" + retained);
        Files.writeString(source, retained);
        final Path xml = Files.writeString(output.resolve("logback-spring.xml"), logback("${configuredLevel}")
            .replace("<configuration>", "<configuration><springProperty name=\"configuredLevel\" source=\"logging.level."
                + LOGGER + "\" defaultValue=\"WARN\"/>"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            org.springframework.boot.context.properties.source.ConfigurationPropertySources.attach(context.getEnvironment());
            final LoggingSystem system = LoggingSystem.get(getClass().getClassLoader());
            system.cleanUp();
            system.beforeInitialize();
            system.initialize(new LoggingInitializationContext(context.getEnvironment()), xml.toUri().toString(), null);
            assertEquals(LogLevel.ERROR, level(LOGGER));

            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.WARN, level(LOGGER), outcome::detail);
            assertEquals(retained, Files.readString(output.resolve("application.properties")));
            assertEquals("ERROR", context.getEnvironment().getProperty("logging.level." + LOGGER));
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"i18n", "messages"})
    void applicationNamedMessageBundleStillPublishesAndClearsItsCache(
        final String folder, @TempDir final Path directory
    ) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final String relative = folder + "/application.properties";
        final Path source = write(sourceRoot, output, relative, "greeting=new\n");
        Files.writeString(output.resolve(relative), "greeting=old\n");
        final org.springframework.context.support.ReloadableResourceBundleMessageSource messages =
            new org.springframework.context.support.ReloadableResourceBundleMessageSource();
        messages.setBasename(output.resolve(folder + "/application").toUri().toString());
        messages.setFallbackToSystemLocale(false);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("messageSource", messages);
            context.refresh();
            assertEquals("old", messages.getMessage("greeting", null, java.util.Locale.ROOT));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals("greeting=new\n", Files.readString(output.resolve(relative)));
            assertEquals("new", messages.getMessage("greeting", null, java.util.Locale.ROOT));
        }
    }

    @Test
    void validationDoesNotStartAppendersAgainstLiveLogFiles(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path live = Files.writeString(directory.resolve("live.log"), "existing entries\n");
        final Path xml = sourceRoot.resolve("logback-spring.xml");
        Files.writeString(xml, """
            <configuration>
              <appender name="FILE" class="ch.qos.logback.core.FileAppender">
                <file>%s</file>
                <append>false</append>
                <encoder><pattern>%%msg%%n</pattern></encoder>
              </appender>
              <root level="INFO"><appender-ref ref="FILE"/></root>
            </configuration>
            """.formatted(live.toAbsolutePath().toString().replace('\\', '/')));
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        final Path properties = sourceRoot.resolve("application.properties");
        Files.writeString(properties, "logging.level." + LOGGER + "=LOUD\n");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(xml, properties));
            assertFalse(outcome.success(), outcome::detail);
            assertEquals("existing entries\n", Files.readString(live));
            assertEquals(logback("ERROR"), Files.readString(output.resolve("logback-spring.xml")));
        } finally {
            ensureLogging();
        }
    }

    @Test
    void logbackXmlThatFailsOnlyWhenAppliedIsRolledBack(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("logback-spring.xml");
        Files.writeString(source, logback("DEBUG").replace("ch.qos.logback.core.ConsoleAppender",
            "com.triumphinteractive.reload.logging.MissingAppender"));
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        ensureLogging();
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.ERROR);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertFalse(outcome.applied(), outcome::detail);
            assertEquals(logback("ERROR"), Files.readString(output.resolve("logback-spring.xml")));
            assertEquals(LogLevel.ERROR, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void loggingInitializationFailureReconcilesCachesFilledAfterPublication(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path template = write(sourceRoot, output, "templates/page.ftlh", "new");
        final Path bundle = write(sourceRoot, output, "messages.properties", "greeting=new\n");
        Files.writeString(output.resolve("messages.properties"), "greeting=old\n");
        final Path xml = Files.writeString(sourceRoot.resolve("logback-spring.xml"), """
            <configuration>
              <appender name="FAIL" class="%s"/>
              <root level="INFO"><appender-ref ref="FAIL"/></root>
            </configuration>
            """.formatted(CacheFillingFailingAppender.class.getName()));
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        final freemarker.template.Configuration configuration = new freemarker.template.Configuration(
            freemarker.template.Configuration.VERSION_2_3_34);
        configuration.setDirectoryForTemplateLoading(output.resolve("templates").toFile());
        configuration.setTemplateUpdateDelayMilliseconds(3_600_000L);
        final org.springframework.context.support.ReloadableResourceBundleMessageSource messages =
            new org.springframework.context.support.ReloadableResourceBundleMessageSource();
        messages.setBasename(output.resolve("messages").toUri().toString());
        messages.setFallbackToSystemLocale(false);
        final List<String> duringInitialization = new ArrayList<>();
        CacheFillingFailingAppender.onStart = () -> {
            try {
                // Deterministically simulate a request cache miss while the new files are published.
                duringInitialization.add(render(configuration));
                duringInitialization.add(messages.getMessage("greeting", null, java.util.Locale.ROOT));
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
        };
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("freeMarker", configuration);
            context.getBeanFactory().registerSingleton("messageSource", messages);
            context.refresh();
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(xml, template, bundle));
            assertFalse(outcome.success(), outcome::detail);
            assertFalse(outcome.terminal(), outcome::detail);
            assertEquals(List.of("new", "new"), duringInitialization);
            assertEquals(logback("ERROR"), Files.readString(output.resolve("logback-spring.xml")));
            assertEquals("old", Files.readString(output.resolve("templates/page.ftlh")));
            assertEquals("greeting=old\n", Files.readString(output.resolve("messages.properties")));
            assertEquals(List.of("old", "old"), List.of(render(configuration),
                messages.getMessage("greeting", null, java.util.Locale.ROOT)), outcome::detail);
        } finally {
            CacheFillingFailingAppender.onStart = null;
            ensureLogging();
        }
    }

    @Test
    void levelEditInANestedConfigDirectoryKeepsTheRebuild(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = Files.createDirectories(sourceRoot.resolve("config")).resolve("application.properties");
        Files.writeString(source, "logging.level." + LOGGER + "=DEBUG\n");
        Files.writeString(Files.createDirectories(output.resolve("config")).resolve("application.properties"),
            "logging.level." + LOGGER + "=INFO\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(
                    Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
        }
    }

    @Test
    void rootFileEditDoesNotOverrideAnInterleavedConfigDirectoryFile(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.properties");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        Files.writeString(output.resolve("application-dev.properties"), "logging.level." + LOGGER + ".other=ERROR\n");
        Files.writeString(Files.createDirectories(output.resolve("config")).resolve("application.properties"),
            "logging.level." + LOGGER + "=WARN\n");
        Files.writeString(source, "logging.level." + LOGGER + "=DEBUG\n");
        final SpringApplication application = new SpringApplication(BootConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setRegisterShutdownHook(false);
        try (ConfigurableApplicationContext context = application.run(
            "--spring.config.location=" + output.toUri() + ";" + output.resolve("config").toUri(),
            "--spring.profiles.active=dev", "--logging.register-shutdown-hook=false")) {
            assertEquals(LogLevel.WARN, level(LOGGER));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(
                    Duration.ZERO, "rebuild required"));
            assertEquals(LogLevel.WARN, level(LOGGER), outcome::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void cloudPlatformActivationDocumentKeepsTheRebuild(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = sourceRoot.resolve("application.yml");
        final String cloudDocument = "---\nspring.config.activate.on-cloud-platform: kubernetes\nlogging.level."
            + LOGGER + ": ERROR\n";
        Files.writeString(source, "logging.level." + LOGGER + ": DEBUG\n" + cloudDocument);
        Files.writeString(output.resolve("application.yml"), "logging.level." + LOGGER + ": INFO\n" + cloudDocument);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.yml");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(
                    Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
        }
    }

    @Test
    void failedReloadRestoresRuntimeAdjustedLevels(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final String runtime = LOGGER + ".runtime";
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path properties = sourceRoot.resolve("application.properties");
        final String other = "logging.level." + LOGGER + "=INFO\n";
        Files.writeString(output.resolve("application.properties"), "logging.level.root=WARN\n" + other);
        Files.writeString(properties, other);
        final Path messages = sourceRoot.resolve("messages.properties");
        Files.writeString(messages, "greeting=new\n");
        Files.writeString(output.resolve("messages.properties"), "greeting=old\n");
        final LoggingSystem system = LoggingSystem.get(getClass().getClassLoader());
        system.setLogLevel(null, LogLevel.WARN);
        system.setLogLevel(LOGGER, LogLevel.INFO);
        system.setLogLevel(runtime, LogLevel.TRACE);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(properties, messages));
            assertFalse(outcome.success(), outcome::detail);
            assertEquals("greeting=old\n", Files.readString(output.resolve("messages.properties")));
            assertEquals(LogLevel.TRACE, level(runtime), outcome::detail);
            assertEquals(LogLevel.WARN, level(null), outcome::detail);
            assertEquals(LogLevel.INFO, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void logbackReloadIgnoresApplicationFilesBootDidNotLoad(@TempDir final Path directory) throws Exception {
        final String unloadedLogger = LOGGER + ".unloaded";
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        Files.writeString(output.resolve("custom.properties"), "logging.level." + LOGGER + "=WARN\n");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=ERROR\n"
            + "logging.level." + unloadedLogger + "=TRACE\n");
        Files.writeString(output.resolve("logback-spring.xml"), logback("INFO"));
        final Path source = Files.writeString(sourceRoot.resolve("logback-spring.xml"), logback("DEBUG"));
        final SpringApplication application = bootApplication();
        try (ConfigurableApplicationContext context = application.run(
            "--spring.config.location=" + output.toUri(), "--spring.config.name=custom",
            "--logging.register-shutdown-hook=false")) {
            assertEquals(LogLevel.WARN, level(LOGGER));
            assertNull(level(unloadedLogger));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.WARN, level(LOGGER), outcome::detail);
            assertNull(level(unloadedLogger), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.properties", "application-dev.properties", "application-prod.properties"})
    void editingApplicationFilesBootDidNotLoadKeepsTheRebuild(final String filename, @TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        Files.writeString(output.resolve("custom.properties"), "logging.level." + LOGGER + "=WARN\n");
        Files.writeString(output.resolve(filename), "logging.level." + LOGGER + "=INFO\n");
        final Path source = Files.writeString(sourceRoot.resolve(filename), "logging.level." + LOGGER + "=DEBUG\n");
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + output.toUri(), "--spring.config.name=custom",
            "--spring.profiles.active=dev", "--logging.register-shutdown-hook=false")) {
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(LogLevel.WARN, level(LOGGER), outcome::detail);
            assertEquals("logging.level." + LOGGER + "=INFO\n", Files.readString(output.resolve(filename)));
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"logback-test.xml", "logback.xml", "logback-spring.xml", "jar:logback.xml"})
    void inactiveLogbackSpringEditDoesNotReplaceConfigurationElsewhereOnClasspath(
        final String location, @TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path external = Files.createDirectories(directory.resolve("other-classpath-root"));
        final String filename = location.replace("jar:", "");
        final Path active = Files.writeString(external.resolve(filename), logback("ERROR"));
        final java.net.URL externalUrl;
        if (location.startsWith("jar:")) {
            final Path jar = directory.resolve("logging.jar");
            try (java.util.jar.JarOutputStream stream = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
                stream.putNextEntry(new java.util.jar.JarEntry(filename));
                stream.write(logback("ERROR").getBytes(StandardCharsets.UTF_8));
                stream.closeEntry();
            }
            externalUrl = jar.toUri().toURL();
        } else {
            externalUrl = external.toUri().toURL();
        }
        Files.writeString(output.resolve("logback-spring.xml"), logback("INFO"));
        final Path source = Files.writeString(sourceRoot.resolve("logback-spring.xml"), logback("DEBUG"));
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
            new java.net.URL[] {externalUrl, output.toUri().toURL()}, getClass().getClassLoader());
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setClassLoader(loader);
            context.refresh();
            final LoggingSystem system = LoggingSystem.get(loader);
            system.cleanUp();
            system.beforeInitialize();
            system.initialize(new LoggingInitializationContext(context.getEnvironment()), active.toUri().toString(), null);
            assertEquals(LogLevel.ERROR, level(LOGGER));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(LogLevel.ERROR, level(LOGGER), outcome::detail);
            assertEquals(logback("INFO"), Files.readString(output.resolve("logback-spring.xml")));
            final EvictionOutcome direct = new SpringResourceEvictionHandler(() -> context, List.of(sourceRoot), output)
                .evict(List.of(source));
            assertFalse(direct.success(), direct::detail);
            assertEquals(LogLevel.ERROR, level(LOGGER), direct::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void nestedLogbackFileDoesNotReplaceTheActiveRootConfiguration(@TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        final Path source = Files.writeString(Files.createDirectories(sourceRoot.resolve("config"))
            .resolve("logback-spring.xml"), logback("DEBUG"));
        final Path nested = Files.writeString(Files.createDirectories(output.resolve("config"))
            .resolve("logback-spring.xml"), logback("INFO"));
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.ERROR);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(Duration.ZERO, "rebuild required"));
            assertEquals(ReloadTier.CONTEXT_REBUILD, outcome.tier(), outcome::detail);
            assertEquals(LogLevel.ERROR, level(LOGGER), outcome::detail);
            assertEquals(logback("ERROR"), Files.readString(output.resolve("logback-spring.xml")));
            assertEquals(logback("INFO"), Files.readString(nested));
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"--debug", "--trace", "debug=true", "trace=true"})
    void logbackReloadReplaysBootDebugAndTraceLevels(final String flag, @TempDir final Path directory) throws Exception {
        final boolean trace = flag.contains("trace");
        final String frameworkLogger = trace ? "org.springframework" : "org.springframework.boot";
        final LogLevel expected = trace ? LogLevel.TRACE : LogLevel.DEBUG;
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        Files.writeString(output.resolve("application.properties"),
            (flag.startsWith("--") ? "" : flag + "\n") + "logging.level.sql=WARN\n");
        Files.writeString(output.resolve("logback-spring.xml"), logback("INFO"));
        final Path source = Files.writeString(sourceRoot.resolve("logback-spring.xml"), logback("DEBUG"));
        final List<String> args = new ArrayList<>(List.of("--spring.config.location=" + output.toUri(),
            "--logging.register-shutdown-hook=false"));
        if (flag.startsWith("--")) {
            args.add(flag);
        }
        try (ConfigurableApplicationContext context = bootApplication().run(args.toArray(String[]::new))) {
            assertEquals(expected, level(frameworkLogger));
            assertEquals(LogLevel.WARN, level("org.hibernate.SQL"));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(expected, level(frameworkLogger), outcome::detail);
            assertEquals(LogLevel.WARN, level("org.hibernate.SQL"), "explicit levels must override Boot debug groups");
        } finally {
            ensureLogging();
        }
    }

    @Test
    void templateEvictionClearsAnAlreadyCreatedFreeMarkerFactoryProduct(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = write(sourceRoot, output, "templates/page.ftlh", "new");
        final FreeMarkerConfigurationFactoryBean factory = new FreeMarkerConfigurationFactoryBean();
        factory.setTemplateLoaderPath(output.resolve("templates").toUri().toString());
        factory.afterPropertiesSet();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("freeMarker", factory);
            final UncreatedFactory uncreated = new UncreatedFactory();
            context.getBeanFactory().registerSingleton("uncreated", uncreated);
            context.refresh();
            final freemarker.template.Configuration configuration = context.getBean("freeMarker",
                freemarker.template.Configuration.class);
            configuration.setTemplateUpdateDelayMilliseconds(3_600_000L);
            assertEquals("old", render(configuration));
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(source));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals("new", render(configuration), outcome::detail);
            assertEquals(0, uncreated.creations, "eviction must not instantiate lazy FactoryBean products");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.yml", "application.properties"})
    void commaSeparatedActivationProfilesMatchAnyListedProfile(final String filename, @TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final String before = filename.endsWith(".yml")
            ? "logging.level." + LOGGER + ": ERROR\n---\nspring.config.activate.on-profile: dev,qa\nlogging.level."
                + LOGGER + ": INFO\n"
            : "logging.level." + LOGGER + "=ERROR\n#---\nspring.config.activate.on-profile=dev,qa\nlogging.level."
                + LOGGER + "=INFO\n";
        Files.writeString(output.resolve(filename), before);
        final Path source = Files.writeString(sourceRoot.resolve(filename), before.replace("INFO", "DEBUG"));
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + output.toUri(), "--spring.profiles.active=qa",
            "--logging.register-shutdown-hook=false")) {
            assertEquals(LogLevel.INFO, level(LOGGER), "Boot must activate the comma-separated profile list");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.DEBUG, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "application.yml|${TRIUMPH_MISSING_ACTIVATION:dev}",
        "application.properties|${TRIUMPH_MISSING_ACTIVATION:dev}",
        "application.yml|${TRIUMPH_ACTIVATION_PROFILE}",
        "application.properties|${TRIUMPH_ACTIVATION_PROFILE}",
        "application.yml|${TRIUMPH_MISSING_ACTIVATION:dev,qa}",
        "application.properties|${TRIUMPH_MISSING_ACTIVATION:dev,qa}"
    })
    void activationPlaceholdersResolveBeforeProfileMatching(final String filename, final String activation,
        @TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final String before = filename.endsWith(".yml")
            ? "logging.level." + LOGGER + ": ERROR\n---\nspring.config.activate.on-profile: " + activation
                + "\nlogging.level." + LOGGER + ": INFO\n"
            : "logging.level." + LOGGER + "=ERROR\n#---\nspring.config.activate.on-profile=" + activation
                + "\nlogging.level." + LOGGER + "=INFO\n";
        Files.writeString(output.resolve(filename), before);
        final Path source = Files.writeString(sourceRoot.resolve(filename), before.replace("INFO", "DEBUG"));
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + output.toUri(), "--spring.profiles.active=dev",
            "--TRIUMPH_ACTIVATION_PROFILE=dev", "--logging.register-shutdown-hook=false")) {
            assertEquals(LogLevel.INFO, level(LOGGER), "Boot must resolve the activation placeholder");
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(ReloadTier.RESOURCE, outcome.tier(), outcome::detail);
            assertEquals(LogLevel.DEBUG, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @Test
    void unresolvedActivationPlaceholderKeepsContextRebuild(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final String before = "spring.config.activate.on-profile=${TRIUMPH_MISSING_ACTIVATION}\nlogging.level."
            + LOGGER + "=INFO\n";
        Files.writeString(output.resolve("application.properties"), before);
        final Path source = Files.writeString(sourceRoot.resolve("application.properties"), before.replace("INFO", "DEBUG"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output);
            assertTrue(handler.resourcesThatDoNotRequireContextRebuild(List.of(source)).isEmpty());
            assertFalse(handler.evict(List.of(source)).success());
            assertEquals(before, Files.readString(output.resolve("application.properties")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.yml", "logback-spring.xml"})
    void explicitConfigLocationOrderKeepsYamlAboveProperties(final String filename, @TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path properties = Files.writeString(output.resolve("application.properties"),
            "logging.level." + LOGGER + "=ERROR\n");
        final Path yaml = Files.writeString(output.resolve("application.yml"), "logging.level." + LOGGER + ": INFO\n");
        Files.writeString(output.resolve("logback-spring.xml"), logback("ERROR"));
        final Path source = Files.writeString(sourceRoot.resolve(filename), filename.endsWith(".xml")
            ? logback("DEBUG") : "logging.level." + LOGGER + ": DEBUG\n");
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + properties.toUri() + "," + yaml.toUri(),
            "--logging.register-shutdown-hook=false")) {
            assertEquals("INFO", context.getEnvironment().getProperty("logging.level." + LOGGER));
            assertEquals(LogLevel.INFO, level(LOGGER));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(filename.endsWith(".xml") ? LogLevel.INFO : LogLevel.DEBUG, level(LOGGER), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"static/site.css", "templates/page.ftlh"})
    void inactiveLoggingAndWebResourceBatchPublishesWithoutCaches(final String relative, @TempDir final Path directory)
        throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final String before = "logging.level." + LOGGER + ": INFO\n---\nspring.config.activate.on-profile: prod\n"
            + "logging.level." + LOGGER + ": ERROR\n";
        Files.writeString(output.resolve("application.yml"), before);
        final String after = before.replace("ERROR", "DEBUG");
        final Path logging = Files.writeString(sourceRoot.resolve("application.yml"), after);
        final Path web = write(sourceRoot, output, relative, "new");
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LOGGER, LogLevel.INFO);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("dev");
            context.refresh();
            bootLoaded(context, output, "application.yml");
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output);
            assertEquals(List.of(logging), handler.resourcesThatDoNotRequireContextRebuild(List.of(logging, web)));
            final EvictionOutcome outcome = handler.evict(List.of(logging, web));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(0, outcome.clearedCacheCount());
            assertEquals(after, Files.readString(output.resolve("application.yml")));
            assertEquals("new", Files.readString(output.resolve(relative)));
            assertEquals(LogLevel.INFO, level(LOGGER));
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.properties", "logback-spring.xml"})
    void changedAfterClassificationIsRejected(final String filename, @TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final boolean xml = filename.endsWith("xml");
        final String before = xml ? logback("INFO") : "logging.level." + LOGGER + "=INFO\n";
        final String after = xml ? logback("DEBUG") : "logging.level." + LOGGER + "=DEBUG\n";
        Files.writeString(output.resolve(filename), before);
        final Path source = Files.writeString(sourceRoot.resolve(filename), after);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            if (!xml) {
                bootLoaded(context, output, filename);
            }
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output);
            assertEquals(List.of(source), handler.resourcesThatDoNotRequireContextRebuild(List.of(source)));
            Files.writeString(source, xml ? logback("TRACE") : after + "server.port=9090\n");
            final EvictionOutcome outcome = handler.evict(List.of(source));
            assertFalse(outcome.success(), outcome::detail);
            assertEquals(before, Files.readString(output.resolve(filename)));
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.properties", "logback-spring.xml"})
    void changedDuringPublicationIsRejected(final String filename, @TempDir final Path directory) throws Exception {
        ensureLogging();
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final boolean xml = filename.endsWith("xml");
        final String before = xml ? logback("INFO") : "logging.level." + LOGGER + "=INFO\n";
        final String after = xml ? logback("DEBUG") : "logging.level." + LOGGER + "=DEBUG\n";
        Files.writeString(output.resolve(filename), before);
        final Path source = Files.writeString(sourceRoot.resolve(filename), after);
        final SpringResourceOutputPublisher publisher = new SpringResourceOutputPublisher(List.of(sourceRoot), output,
            target -> { }, (incoming, target) -> Files.writeString(incoming,
                xml ? logback("TRACE") : after + "server.port=9090\n"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            if (!xml) {
                bootLoaded(context, output, filename);
            }
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(() -> context, publisher).evict(List.of(source));
            assertFalse(outcome.success(), outcome::detail);
            assertEquals(before, Files.readString(output.resolve(filename)));
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"root", LOGGER, "sql"})
    void blankLevelRestoresBootFallback(final String logger, @TempDir final Path directory) throws Exception {
        ensureLogging();
        final String target = "root".equals(logger) ? null : "sql".equals(logger) ? "org.hibernate.SQL" : logger;
        final LogLevel fallback = level(target);
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        Files.writeString(output.resolve("application.properties"), "logging.level." + logger + "=WARN\n");
        final Path source = Files.writeString(sourceRoot.resolve("application.properties"), "logging.level." + logger + "=\n");
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + output.toUri(), "--logging.register-shutdown-hook=false")) {
            assertEquals(LogLevel.WARN, level(target));
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(fallback, level(target), outcome::detail);
        } finally {
            ensureLogging();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customTemplateHolderAndResolverSubclassesAreDiscovered(final boolean hidden, @TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = write(sourceRoot, output, "templates/page.ftlh", "new");
        final org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer configurer = hidden
            ? com.triumphinteractive.reload.spring.fixtures.HiddenFreeMarkerConfigurers.mvc() : new CustomConfigurer();
        configurer.setTemplateLoaderPath(output.resolve("templates").toUri().toString());
        configurer.afterPropertiesSet();
        configurer.getConfiguration().setTemplateUpdateDelayMilliseconds(3_600_000L);
        assertEquals("old", render(configurer.getConfiguration()));
        final CustomResolver resolver = new CustomResolver();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("holder", configurer);
            context.getBeanFactory().registerSingleton("resolver", resolver);
            context.refresh();
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(source));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals("new", render(configurer.getConfiguration()), outcome::detail);
            assertEquals(1, resolver.clears);
        }
    }

    @Test
    void rebuildDecisionDoesNotLeakCapturedInputsIntoTheNextTemplateEdit(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path logging = write(sourceRoot, output, "application.properties", "logging.level." + LOGGER + "=DEBUG\n");
        Files.writeString(output.resolve("application.properties"), "logging.level." + LOGGER + "=INFO\n");
        final Path template = write(sourceRoot, output, "templates/page.ftlh", "first");
        final Path unknown = write(sourceRoot, output, "settings.yml", "setting: changed\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            bootLoaded(context, output, "application.properties");
            final EngineConfig config = new EngineConfig(List.of(sourceRoot), output, Duration.ofMillis(50),
                Duration.ofMillis(50), getClass().getClassLoader());
            final SpringResourceEvictionHandler handler = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output);
            try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() { },
                changed -> com.triumphinteractive.reload.engine.RebuildOutcome.failure(Duration.ZERO, "rebuild required"),
                handler)) {
                assertEquals(ReloadTier.CONTEXT_REBUILD, engine.reloadNow(List.of(logging, template, unknown)).tier());
                Files.writeString(template, "second");
                final ReloadOutcome outcome = engine.reloadNow(List.of(template));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals("second", Files.readString(output.resolve("templates/page.ftlh")));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reactiveFreeMarkerHolderEvictsCachedTemplates(final boolean hidden, @TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path source = write(sourceRoot, output, "templates/page.ftlh", "new");
        final org.springframework.web.reactive.result.view.freemarker.FreeMarkerConfigurer holder =
            hidden ? com.triumphinteractive.reload.spring.fixtures.HiddenFreeMarkerConfigurers.reactive()
                : new org.springframework.web.reactive.result.view.freemarker.FreeMarkerConfigurer();
        holder.setTemplateLoaderPath(output.resolve("templates").toUri().toString());
        holder.afterPropertiesSet();
        holder.getConfiguration().setTemplateUpdateDelayMilliseconds(3_600_000L);
        assertEquals("old", render(holder.getConfiguration()));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("reactiveHolder", holder);
            context.refresh();
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(List.of(source));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals("new", render(holder.getConfiguration()), outcome::detail);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"level", "members", "added", "removed", "unconfigured", "rollback",
        "rollback-added", "rollback-removed"})
    void loggerGroupRegistryTracksPublication(final String change, @TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        final String member = LOGGER + ".member";
        final String initial = "logging.group.triumph=" + member + "\n"
            + ("unconfigured".equals(change) ? "" : "logging.level.triumph=INFO\n");
        Files.writeString(output.resolve("application.properties"), initial);
        final String after = switch (change) {
            case "members", "rollback", "unconfigured" -> initial.replace(member, member + ".new");
            case "added", "rollback-added" -> initial + "logging.group.extra=" + member + ".extra\nlogging.level.extra=TRACE\n";
            case "removed", "rollback-removed" -> "logging.level." + LOGGER + "=WARN\n";
            default -> initial.replace("INFO", "DEBUG");
        };
        final Path source = Files.writeString(sourceRoot.resolve("application.properties"), after);
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + output.toUri(), "--logging.register-shutdown-hook=false")) {
            final org.springframework.boot.logging.LoggerGroups groups = context.getBean(
                "springBootLoggerGroups", org.springframework.boot.logging.LoggerGroups.class);
            assertEquals(List.of(member), groups.get("triumph").getMembers());
            final List<Path> resources = new ArrayList<>(List.of(source));
            if (change.startsWith("rollback")) {
                resources.add(write(sourceRoot, output, "messages.properties", "greeting=new\n"));
            }
            final EvictionOutcome outcome = new SpringResourceEvictionHandler(
                () -> context, List.of(sourceRoot), output).evict(resources);
            if (change.startsWith("rollback")) {
                assertFalse(outcome.success(), outcome::detail);
                assertEquals(List.of(member), groups.get("triumph").getMembers());
                assertEquals(LogLevel.INFO, groups.get("triumph").getConfiguredLevel());
                assertEquals(LogLevel.INFO, level(member));
                assertNull(groups.get("extra"));
                assertNull(level(member + ".extra"));
            } else {
                assertTrue(outcome.success(), outcome::detail);
                if ("removed".equals(change)) {
                    assertNull(groups.get("triumph"));
                } else if ("added".equals(change)) {
                    assertEquals(List.of(member + ".extra"), groups.get("extra").getMembers());
                    assertEquals(LogLevel.TRACE, groups.get("extra").getConfiguredLevel());
                    assertEquals(LogLevel.TRACE, level(member + ".extra"));
                } else {
                    assertEquals(List.of("level".equals(change) ? member : member + ".new"),
                        groups.get("triumph").getMembers());
                    assertEquals("unconfigured".equals(change) ? null
                        : "level".equals(change) ? LogLevel.DEBUG : LogLevel.INFO,
                        groups.get("triumph").getConfiguredLevel());
                }
            }
        } finally {
            ensureLogging();
        }
    }

    @Test
    void logbackReloadSynchronizesGroupLevelAfterRuntimeOverride(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("src/main/resources"));
        final Path output = Files.createDirectories(directory.resolve("build/resources/main"));
        Files.writeString(output.resolve("application.properties"), "logging.group.triumph=" + LOGGER
            + "\nlogging.level.triumph=INFO\nlogging.level." + LOGGER + ".override=ERROR\n");
        Files.writeString(output.resolve("logback-spring.xml"), logback("INFO"));
        final Path source = Files.writeString(sourceRoot.resolve("logback-spring.xml"), logback("TRACE"));
        try (ConfigurableApplicationContext context = bootApplication().run(
            "--spring.config.location=" + output.toUri(), "--logging.register-shutdown-hook=false")) {
            final org.springframework.boot.logging.LoggerGroups groups = context.getBean(
                "springBootLoggerGroups", org.springframework.boot.logging.LoggerGroups.class);
            groups.get("triumph").configureLogLevel(LogLevel.DEBUG,
                LoggingSystem.get(getClass().getClassLoader())::setLogLevel);
            final ReloadOutcome outcome = reload(sourceRoot, output, context, source,
                changed -> { throw new AssertionError("context rebuild"); });
            assertTrue(outcome.applied(), outcome::detail);
            assertEquals(LogLevel.INFO, level(LOGGER));
            assertEquals(LogLevel.INFO, groups.get("triumph").getConfiguredLevel());
            assertEquals(LogLevel.ERROR, level(LOGGER + ".override"));
        } finally {
            ensureLogging();
        }
    }

    public static final class CacheFillingFailingAppender
        extends ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent> {
        private static Runnable onStart;

        @Override
        public void start() {
            onStart.run();
            addError("Deliberate logging initialization failure after request cache fill");
        }

        @Override
        protected void append(final ch.qos.logback.classic.spi.ILoggingEvent event) {
        }
    }

    public static final class CustomConfigurer extends org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer {
    }

    public static final class CustomResolver extends org.springframework.web.servlet.view.freemarker.FreeMarkerViewResolver {
        int clears;

        @Override
        public void clearCache() {
            super.clearCache();
            clears++;
        }
    }

    private static String render(final freemarker.template.Configuration configuration) throws Exception {
        final java.io.StringWriter writer = new java.io.StringWriter();
        configuration.getTemplate("page.ftlh").process(Map.of(), writer);
        return writer.toString();
    }

    static final class UncreatedFactory implements FactoryBean<Object> {
        int creations;

        @Override
        public Object getObject() {
            creations++;
            throw new AssertionError("lazy FactoryBean product created");
        }

        @Override
        public Class<?> getObjectType() {
            return Object.class;
        }
    }

    private static SpringApplication bootApplication() {
        final SpringApplication application = new SpringApplication(BootConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setRegisterShutdownHook(false);
        return application;
    }

    private static void bootLoaded(final ConfigurableApplicationContext context, final Path output,
        final String... filenames) throws IOException {
        for (final String filename : filenames) {
            final Path file = output.resolve(filename).toAbsolutePath().normalize();
            final PropertySourceLoader loader = filename.endsWith(".properties")
                ? new PropertiesPropertySourceLoader() : new YamlPropertySourceLoader();
            final String name = "Config resource 'file [" + file + "]' via location '" + output.toUri() + "'";
            for (final org.springframework.core.env.PropertySource<?> source : loader.load(name, new FileSystemResource(file))) {
                assertTrue(source instanceof OriginTrackedMapPropertySource);
                context.getEnvironment().getPropertySources().addLast(source);
            }
        }
    }

    private static LogLevel level(final String logger) {
        final LoggerConfiguration configuration = LoggingSystem.get(LoggingAndTemplateReloadTest.class.getClassLoader())
            .getLoggerConfiguration(logger);
        return configuration == null ? null : configuration.getConfiguredLevel();
    }

    @Configuration(proxyBeanMethods = false)
    static class BootConfiguration {
    }

    private static ReloadOutcome reload(
        final Path sourceRoot,
        final Path output,
        final ConfigurableApplicationContext context,
        final Path source,
        final ContextRebuildHandler rebuild
    ) {
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(50), Duration.ofMillis(50),
            LoggingAndTemplateReloadTest.class.getClassLoader());
        try (ReloadEngine engine = new ReloadEngine(
            config,
            new ReloadListener() { },
            rebuild,
            new SpringResourceEvictionHandler(() -> context, List.of(sourceRoot), output)
        )) {
            return engine.reloadNow(List.of(source));
        }
    }

    private static void ensureLogging() {
        final LoggingSystem system = LoggingSystem.get(LoggingAndTemplateReloadTest.class.getClassLoader());
        final StandardEnvironment environment = new StandardEnvironment();
        system.cleanUp();
        system.beforeInitialize();
        system.initialize(new LoggingInitializationContext(environment), null, null);
    }

    private static String logback(final String level) {
        return """
            <configuration>
              <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                <encoder><pattern>%%msg%%n</pattern></encoder>
              </appender>
              <logger name="%s" level="%s"/>
              <root level="INFO"><appender-ref ref="STDOUT"/></root>
            </configuration>
            """.formatted(LOGGER, level);
    }

    private static Path write(final Path sourceRoot, final Path output, final String relative, final String text)
        throws IOException {
        final Path source = sourceRoot.resolve(relative);
        Files.createDirectories(source.getParent());
        Files.createDirectories(output.resolve(relative).getParent());
        Files.writeString(source, text);
        Files.writeString(output.resolve(relative), "old");
        return source;
    }

    static final class FreeMarkerLike extends org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer {
        int clears;

        FreeMarkerLike() {
            setConfiguration(new freemarker.template.Configuration(freemarker.template.Configuration.VERSION_2_3_34) {
                @Override
                public void clearTemplateCache() {
                    super.clearTemplateCache();
                    clears++;
                }
            });
        }
    }

    static final class MustacheViewResolver extends org.springframework.web.servlet.view.freemarker.FreeMarkerViewResolver {
        int clears;

        @Override
        public void clearCache() {
            clears++;
        }
    }

    static final class PebbleEngine {
        int clears;

        public Cache getTemplateCache() {
            return new Cache();
        }

        final class Cache {
            public void invalidateAll() {
                clears++;
            }
        }
    }
}
