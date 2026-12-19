package com.triumphinteractive.reload.spring;

import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationRunListener;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Attaches Triumph Reload after Spring Boot has marked the application ready.
 *
 * <p>Registered through {@code META-INF/spring.factories}. No-ops unless
 * {@code triumph.reload.attach=auto}. Grails contexts are skipped so a Grails
 * attacher can own those launches.</p>
 */
public final class TriumphReloadSpringApplicationRunListener implements SpringApplicationRunListener {
    /**
     * Creates the Spring Boot run listener.
     *
     * @param application the Spring application
     * @param args application arguments
     */
    public TriumphReloadSpringApplicationRunListener(final SpringApplication application, final String[] args) {
    }

    @Override
    public void contextPrepared(final ConfigurableApplicationContext context) {
        if (SpringReloadAttacher.autoAttachEnabled()) {
            com.triumphinteractive.reload.browser.BrowserEndpoint.registerInitializer(context);
        }
    }

    @Override
    public void ready(final ConfigurableApplicationContext context, final Duration timeTaken) {
        if (isGrailsContext(context)) {
            return;
        }
        SpringReloadAttacher.attachIfConfigured(context);
    }

    static boolean isGrailsContext(final ConfigurableApplicationContext context) {
        if (context == null) {
            return false;
        }
        try {
            final Class<?> grailsApplication = Class.forName(
                "grails.core.GrailsApplication", false, context.getClassLoader());
            return context.getBeanNamesForType(grailsApplication).length > 0;
        } catch (final ClassNotFoundException ignored) {
            return false;
        }
    }
}
