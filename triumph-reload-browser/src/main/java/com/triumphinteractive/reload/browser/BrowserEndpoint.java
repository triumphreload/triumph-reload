package com.triumphinteractive.reload.browser;

import java.lang.reflect.Method;
import com.triumphinteractive.reload.agent.InstrumentationHolder;
import com.triumphinteractive.reload.core.ReloadListener;

/**
 * Installs the browser endpoint on a live application, or leaves the application untouched when
 * feedback is disabled.
 */
public final class BrowserEndpoint {
    /** Bean name used when the attacher registers the initializer. */
    public static final String BEAN_NAME = "triumphBrowserEndpoint";
    private static final String REGISTRY = "org.springframework.beans.factory.support.BeanDefinitionRegistry";
    private static final String DEFINITION = "org.springframework.beans.factory.support.RootBeanDefinition";
    private static final String BEAN_DEFINITION = "org.springframework.beans.factory.config.BeanDefinition";

    private BrowserEndpoint() {
    }

    /**
     * Wraps the console listener when browser feedback is enabled. Disabled mode returns the
     * console listener unchanged and does not allocate a browser listener.
     *
     * @param console existing console listener
     * @return the listener the engine should use
     */
    public static ReloadListener listener(final ReloadListener console) {
        if (!active()) {
            return console;
        }
        return new CompositeReloadListener(console, BrowserRuntime.listener());
    }

    /**
     * Registers the servlet-context initializer when feedback is enabled and the context is a
     * servlet web application. Disabled mode and non-web contexts register nothing.
     *
     * @param applicationContext Spring application context, or null
     */
    public static void registerInitializer(final Object applicationContext) {
        if (applicationContext == null || !active() || !isServletWeb(applicationContext)) {
            return;
        }
        try {
            final Class<?> registryType = Class.forName(REGISTRY);
            if (!registryType.isInstance(applicationContext)) {
                return;
            }
            final Method contains = registryType.getMethod("containsBeanDefinition", String.class);
            if (Boolean.TRUE.equals(contains.invoke(applicationContext, BEAN_NAME))) {
                return;
            }
            final Object definition = Class.forName(DEFINITION)
                .getConstructor(Class.class)
                .newInstance(Class.forName("com.triumphinteractive.reload.browser.BrowserServletContextInitializer"));
            final Method register = registryType.getMethod("registerBeanDefinition", String.class,
                Class.forName(BEAN_DEFINITION));
            register.invoke(applicationContext, BEAN_NAME, definition);
        } catch (final ReflectiveOperationException exception) {
            System.err.println("[triumph] browser endpoint was not registered: " + exception.getMessage());
        }
    }

    static boolean active() {
        return BrowserConfig.current().enabled() && InstrumentationHolder.isAvailable();
    }

    static boolean isServletWeb(final Object applicationContext) {
        for (Class<?> type = applicationContext.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().contains("ServletWebServer")) {
                return true;
            }
        }
        return false;
    }
}
