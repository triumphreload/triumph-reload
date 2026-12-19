package com.triumphinteractive.reload.spring;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.DefaultPropertiesPropertySource;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import com.triumphinteractive.reload.agent.InstrumentationHolder;

/**
 * Adds DevTools-like template and HTTP-cache defaults while a Triumph development launch is running.
 *
 * <p>Registered through {@code META-INF/spring.factories}. Inert unless the Triumph agent installed
 * instrumentation and the Gradle launcher set {@code triumph.reload.attach}, so a production launch
 * never sees these values. They are merged into Boot's lowest-precedence {@code defaultProperties}
 * source, so any application property, profile, system property, or environment variable wins.
 * Set {@code triumph.reload.development-defaults=false} to opt out.</p>
 */
public final class TriumphDevelopmentPropertyDefaults implements EnvironmentPostProcessor, Ordered {
    static final String OPT_OUT = "triumph.reload.development-defaults";
    private static final String LAUNCHER_ATTACH = "triumph.reload.attach";

    static final Map<String, Object> DEFAULTS = Map.copyOf(defaults());

    private final BooleanSupplier developmentLaunch;

    /** Creates the post-processor used by Spring Boot. */
    public TriumphDevelopmentPropertyDefaults() {
        this(() -> InstrumentationHolder.isAvailable() && System.getProperty(LAUNCHER_ATTACH) != null);
    }

    TriumphDevelopmentPropertyDefaults(final BooleanSupplier developmentLaunch) {
        this.developmentLaunch = developmentLaunch;
    }

    @Override
    public void postProcessEnvironment(final ConfigurableEnvironment environment, final SpringApplication application) {
        if (!developmentLaunch.getAsBoolean() || "false".equalsIgnoreCase(environment.getProperty(OPT_OUT))) {
            return;
        }
        // addOrMerge lets the merged map win, so drop keys the application already put in defaultProperties.
        final Map<String, Object> additions = new LinkedHashMap<>(DEFAULTS);
        final PropertySource<?> existing = environment.getPropertySources().get(DefaultPropertiesPropertySource.NAME);
        if (existing != null) {
            additions.keySet().removeIf(existing::containsProperty);
        }
        if (!additions.isEmpty()) {
            DefaultPropertiesPropertySource.addOrMerge(additions, environment.getPropertySources());
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    private static Map<String, Object> defaults() {
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put("spring.thymeleaf.cache", "false");
        values.put("spring.freemarker.cache", "false");
        values.put("spring.groovy.template.cache", "false");
        values.put("spring.mustache.servlet.cache", "false");
        values.put("spring.mustache.reactive.cache", "false");
        values.put("spring.template.provider.cache", "false");
        values.put("pebble.cache", "false");
        values.put("spring.web.resources.cache.period", "0");
        return values;
    }
}
