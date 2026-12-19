package com.triumphinteractive.reload.browser;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.DispatcherType;
import java.util.EnumSet;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;

/**
 * Spring Boot hook that installs the browser endpoint while the servlet context is starting.
 *
 * <p>The attacher registers this bean only when Triumph is attached and browser feedback is
 * enabled. {@link #onStartup} also no-ops when feedback was turned off before the context
 * refreshed.</p>
 */
public final class BrowserServletContextInitializer implements ServletContextInitializer,
    ApplicationContextAware, ApplicationListener<ContextClosedEvent> {
    private ApplicationContext applicationContext;
    private BrowserEventsServlet eventsServlet;
    /**
     * Creates the initializer. Spring instantiates it from the registered bean definition.
     */
    public BrowserServletContextInitializer() {
    }

    @Override
    public void setApplicationContext(final ApplicationContext context) {
        applicationContext = context;
    }

    @Override
    public void onApplicationEvent(final ContextClosedEvent event) {
        if (event.getApplicationContext() == applicationContext && eventsServlet != null) {
            eventsServlet.closeStreams();
        }
    }

    @Override
    public void onStartup(final ServletContext servletContext) throws ServletException {
        if (!BrowserEndpoint.active()) {
            return;
        }
        final BrowserConfig config = BrowserConfig.current();
        eventsServlet = new BrowserEventsServlet(BrowserRuntime.bus(), config);
        final var servlet = servletContext.addServlet("triumph-browser-events", eventsServlet);
        if (servlet != null) {
            servlet.addMapping(config.eventsPath(), config.clientPath());
            servlet.setAsyncSupported(true);
        }
        final var filter = servletContext.addFilter("triumph-browser-script", new BrowserScriptFilter(config));
        if (filter != null) {
            filter.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
            filter.setAsyncSupported(true);
        }
    }
}
