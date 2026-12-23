package com.triumphinteractive.reload.spring;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationRunListener;
import org.springframework.boot.bootstrap.ConfigurableBootstrapContext;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.agent.EnhancedRuntimeRequirement;

/**
 * Attaches Triumph Reload after Spring Boot has marked the application ready.
 *
 * <p>Registered through {@code META-INF/spring.factories}. No-ops unless
 * {@code triumph.reload.attach=auto}. Grails contexts are skipped so a Grails
 * attacher can own those launches.</p>
 *
 * <p>Spring Boot also creates this listener for every application that a restart starts, on whatever thread.
 * It stops those that the restart cannot take over, before they create anything.</p>
 */
public final class TriumphReloadSpringApplicationRunListener implements SpringApplicationRunListener {
    private final SpringApplication application;
    private final String[] arguments;
    private List<RestartState> restarts = List.of();

    /**
     * Creates the Spring Boot run listener.
     *
     * @param application the Spring application
     * @param args application arguments
     */
    public TriumphReloadSpringApplicationRunListener(final SpringApplication application, final String[] args) {
        this.application = application;
        arguments = args.clone();
    }

    @Override
    public void starting(final ConfigurableBootstrapContext bootstrapContext) {
        if (application != null) {
            restarts = RestartState.of(application);
            restarts.forEach(RestartState::starting);
        }
    }

    @Override
    public void contextLoaded(final ConfigurableApplicationContext context) {
        restarts.forEach(restart -> restart.loaded(context));
    }

    @Override
    public void started(final ConfigurableApplicationContext context, final Duration timeTaken) {
        restarts.forEach(restart -> restart.refreshed(context));
    }

    @Override
    public void contextPrepared(final ConfigurableApplicationContext context) {
        restarts.forEach(restart -> restart.prepared(context));
        if (SpringReloadAttacher.autoAttachEnabled()) {
            com.triumphinteractive.reload.browser.BrowserEndpoint.registerInitializer(context);
        }
    }

    @Override
    public void ready(final ConfigurableApplicationContext context, final Duration timeTaken) {
        restarts.forEach(restart -> restart.refreshed(context));
        restarts = List.of();
        if (isGrailsContext(context)) {
            return;
        }
        SpringReloadAttacher.attachIfConfigured(
            context, arguments, EnhancedRuntimeRequirement::requireForActiveReload);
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
