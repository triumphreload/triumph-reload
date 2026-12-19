package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;

class TriumphDevelopmentPropertyDefaultsTest {
    @Test
    void bootDiscoversThePostProcessorThroughSpringFactories() {
        assertTrue(SpringFactoriesLoader.forDefaultResourceLocation(getClass().getClassLoader())
            .load(EnvironmentPostProcessor.class, (type, name, failure) -> { }).stream()
            .anyMatch(TriumphDevelopmentPropertyDefaults.class::isInstance));
    }

    @Test
    void defaultsStayOffWithoutTheAgentEvenWhenTheLauncherPropertyIsPresent() {
        final String previous = System.setProperty("triumph.reload.attach", "auto");
        try {
            final StandardEnvironment environment = new StandardEnvironment();
            new TriumphDevelopmentPropertyDefaults().postProcessEnvironment(environment, new SpringApplication());
            assertNull(environment.getProperty("spring.thymeleaf.cache"));
            assertNull(environment.getProperty("spring.web.resources.cache.period"));
            assertTrue(environment.getPropertySources().stream().noneMatch(source -> source.getName().equals("defaultProperties")));
        } finally {
            if (previous == null) {
                System.clearProperty("triumph.reload.attach");
            } else {
                System.setProperty("triumph.reload.attach", previous);
            }
        }
    }

    @Test
    void developmentLaunchInstallsTemplateAndHttpCacheDefaults() {
        final StandardEnvironment environment = new StandardEnvironment();
        new TriumphDevelopmentPropertyDefaults(() -> true).postProcessEnvironment(environment, new SpringApplication());
        assertEquals("false", environment.getProperty("spring.thymeleaf.cache"));
        assertEquals("false", environment.getProperty("spring.freemarker.cache"));
        assertEquals("false", environment.getProperty("spring.groovy.template.cache"));
        assertEquals("false", environment.getProperty("spring.mustache.servlet.cache"));
        assertEquals("0", environment.getProperty("spring.web.resources.cache.period"));
        assertEquals("defaultProperties", environment.getPropertySources().stream().reduce((first, second) -> second)
            .orElseThrow().getName());
    }

    @Test
    void userPropertiesOverrideTheDevelopmentDefaults() {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource(
            "application", Map.of("spring.thymeleaf.cache", "true")));
        new TriumphDevelopmentPropertyDefaults(() -> true).postProcessEnvironment(environment, new SpringApplication());
        assertEquals("true", environment.getProperty("spring.thymeleaf.cache"));
        assertEquals("false", environment.getProperty("spring.freemarker.cache"));
    }

    @Test
    void existingDefaultPropertiesKeepTheirValues() {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource(
            "defaultProperties", new HashMap<>(Map.of("spring.thymeleaf.cache", "true"))));
        new TriumphDevelopmentPropertyDefaults(() -> true).postProcessEnvironment(environment, new SpringApplication());
        assertEquals("true", environment.getProperty("spring.thymeleaf.cache"));
        assertEquals("false", environment.getProperty("spring.freemarker.cache"));
    }

    @Test
    void optOutPropertyDisablesTheDefaults() {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource(
            "application", Map.of(TriumphDevelopmentPropertyDefaults.OPT_OUT, "false")));
        new TriumphDevelopmentPropertyDefaults(() -> true).postProcessEnvironment(environment, new SpringApplication());
        assertNull(environment.getProperty("spring.thymeleaf.cache"));
    }
}
