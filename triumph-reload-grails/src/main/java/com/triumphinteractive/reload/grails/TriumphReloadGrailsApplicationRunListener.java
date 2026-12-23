package com.triumphinteractive.reload.grails;

import grails.boot.GrailsApp;
import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationRunListener;
import org.springframework.boot.bootstrap.ConfigurableBootstrapContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Attaches Triumph Reload after Grails, via Spring Boot, has marked the application ready.
 *
 * <p>Registered through {@code META-INF/spring.factories}. Attachment no-ops unless
 * {@code triumph.reload.attach=auto}. Non-Grails Spring contexts are skipped so the Spring
 * attacher can own those launches. The internal-port rewrite applies only to the initial Grails
 * bootstrap when auto-attach is enabled or the sample holder marker is set, and when
 * {@code server.address} is unset or {@code 127.0.0.1}. The listener records that initial
 * decision even when the holder is ineligible, so later replacement {@code GrailsApp.run}
 * calls keep the explicit replacement port.</p>
 */
public final class TriumphReloadGrailsApplicationRunListener implements SpringApplicationRunListener {
    private final SpringApplication application;
    private final String[] arguments;
    private Integer publicPort;
    private boolean rewroteInternalBind;

    /**
     * Creates the Grails Spring Boot run listener.
     *
     * @param application the Spring application
     * @param args application arguments
     */
    public TriumphReloadGrailsApplicationRunListener(final SpringApplication application, final String[] args) {
        this.application = application;
        this.arguments = args == null ? new String[0] : args.clone();
    }

    @Override
    public void starting(final ConfigurableBootstrapContext bootstrapContext) {
        if (isGrailsApplication(application)) {
            final boolean active = ownsReload();
            GrailsNativeReloadOwnership.configure(active);
            if (active) {
                // A launcher may own main(). Prefer the Grails application source over the launcher.
                final Class<?> source = application.getAllSources().stream()
                    .filter(candidate -> candidate instanceof Class<?> type
                        && grails.boot.config.GrailsAutoConfiguration.class.isAssignableFrom(type))
                    .map(Class.class::cast).findFirst().orElse(application.getMainApplicationClass());
                GrailsRequestExecution.install(source);
            }
        }
    }

    /**
     * Returns whether Triumph reloads this JVM, and so takes the reloading of Grails itself out of it.
     *
     * <p>A launcher start is recognized by its source roots. A property that names no root, such as
     * {@code ;;;} or a blank value, is no reload launch: the engine could not start on it, and the
     * application would be left without any reloading.</p>
     */
    static boolean ownsReload() {
        return GrailsReloadAttacher.autoAttachEnabled()
            || GrailsLoopbackPortHandoff.sampleRewriteEnabled()
            || ("launcher".equalsIgnoreCase(System.getProperty("triumph.reload.attach", "launcher"))
                && com.triumphinteractive.reload.core.SourceRootsProperty.isSet());
    }

    @Override
    public void environmentPrepared(
        final ConfigurableBootstrapContext bootstrapContext,
        final ConfigurableEnvironment environment
    ) {
        synchronized (GrailsReloadAttacher.bootstrapLock()) {
            if (!isGrailsApplication(application)
                || environment == null
                || !rewriteEnabled()
                || GrailsReloadAttacher.isAttached()
                || !GrailsLoopbackPortHandoff.claimInitialRewrite()) {
                return;
            }
            if (!GrailsLoopbackPortHandoff.loopbackHolderApplicable(arguments, environment)) {
                return;
            }
            final Integer parsedPort = resolvePublicPort(environment);
            if (parsedPort == null) {
                return;
            }
            publicPort = parsedPort;
            rewroteInternalBind = true;
            GrailsReloadAttacher.reserveRewrittenBind();
            environment.getPropertySources().addFirst(
                new MapPropertySource(
                    "triumphGrailsInternalPort",
                    GrailsLoopbackPortHandoff.internalBindProperties(parsedPort)));
        }
    }

    private static boolean rewriteEnabled() {
        return GrailsReloadAttacher.autoAttachEnabled() || GrailsLoopbackPortHandoff.sampleRewriteEnabled();
    }

    @Override
    public void contextPrepared(final ConfigurableApplicationContext context) {
        pinReplacementLoader(context);
        if (isGrailsApplication(application) && GrailsReloadAttacher.autoAttachEnabled()) {
            com.triumphinteractive.reload.browser.BrowserEndpoint.registerInitializer(context);
        }
    }

    @Override
    public void contextLoaded(final ConfigurableApplicationContext context) {
        pinReplacementLoader(context);
    }

    /**
     * Hibernate 5 builds class loaders from the application context loader. Replacement bootstrap
     * can retain the original context loader even when the thread context loader is the replacement,
     * so keep both pinned to {@link GrailsReloadClassLoader} before SessionFactory construction.
     */
    static void pinReplacementLoader(final ConfigurableApplicationContext context) {
        if (context == null) {
            return;
        }
        final ClassLoader threadContextLoader = Thread.currentThread().getContextClassLoader();
        if (threadContextLoader instanceof GrailsReloadClassLoader) {
            context.setClassLoader(threadContextLoader);
            Thread.currentThread().setContextClassLoader(threadContextLoader);
            return;
        }
        final ClassLoader contextLoader = context.getClassLoader();
        if (contextLoader instanceof GrailsReloadClassLoader) {
            Thread.currentThread().setContextClassLoader(contextLoader);
        }
    }

    @Override
    public void ready(final ConfigurableApplicationContext context, final Duration timeTaken) {
        if (!isGrailsContext(context)
            || (GrailsReloadAttacher.rewrittenBindReserved() && !rewroteInternalBind)) {
            return;
        }
        final String[] originalArgsForHolder = publicPort == null ? arguments
            : GrailsContextRebuilder.withServerPort(arguments, publicPort);
        try {
            GrailsReloadAttacher.attachIfConfigured(context, originalArgsForHolder, rewroteInternalBind);
        } catch (final RuntimeException failure) {
            if (rewroteInternalBind && context != null && context.isActive()) {
                context.close();
            }
            throw failure;
        }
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

    static boolean isGrailsApplication(final SpringApplication application) {
        return application instanceof GrailsApp;
    }

    private Integer resolvePublicPort(final ConfigurableEnvironment environment) {
        Integer parsedPort = parsePublicPort(environment.getProperty("server.port"));
        if (parsedPort != null) {
            return parsedPort;
        }
        try {
            return GrailsContextRebuilder.parseServerPort(arguments);
        } catch (final NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer parsePublicPort(final String configuredPort) {
        if (configuredPort == null || configuredPort.isBlank()) {
            return null;
        }
        try {
            final int port = Integer.parseInt(configuredPort);
            return port > 0 && port <= 65_535 ? port : null;
        } catch (final NumberFormatException ignored) {
            return null;
        }
    }
}
