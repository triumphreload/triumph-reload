package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Coordinates a loopback-only public-port holder with Grails' internally bound web server.
 *
 * <p>This is not servlet connector transfer, does not preserve in-flight requests, and is not
 * zero-downtime.</p>
 */
public final class GrailsLoopbackPortHandoff {
    /** Disables the overlapping public-port holder when set to {@code false}. */
    public static final String HOLDER_PROPERTY = "triumph.reload.loopback-holder";
    /** Sample {@code Application.main} marker that asks the listener to rewrite the internal bind. */
    public static final String SAMPLE_REWRITE_PROPERTY = "triumph.reload.sample-holder";
    /** Captured public port when the listener rewrote {@code server.port} to {@code 0}. */
    public static final String PUBLIC_PORT_PROPERTY = "triumph.reload.public-port";
    static final String LOOPBACK_HOST = "127.0.0.1";
    private static final AtomicBoolean INITIAL_REWRITE_COMPLETED = new AtomicBoolean();

    private GrailsLoopbackPortHandoff() {
    }

    /** Whether the sample {@code Application.main} asked the listener to rewrite the internal bind. */
    public static boolean sampleRewriteEnabled() {
        return "true".equalsIgnoreCase(System.getProperty(SAMPLE_REWRITE_PROPERTY, "false"));
    }

    /** Whether the overlapping public-port holder is enabled. Default is enabled. */
    public static boolean holderEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty(HOLDER_PROPERTY, "true"));
    }

    /**
     * Whether this launch should use the loopback holder.
     *
     * <p>A configured address other than {@code 127.0.0.1} keeps Grails on that address and uses
     * close-then-start. The holder binds {@code 127.0.0.1} only.</p>
     */
    public static boolean loopbackHolderApplicable(final String[] arguments) {
        return loopbackHolderApplicable(arguments, null);
    }

    static boolean loopbackHolderApplicable(
        final String[] arguments,
        final ConfigurableEnvironment environment
    ) {
        if (!holderEnabled()) {
            return false;
        }
        String address = GrailsContextRebuilder.parseServerAddress(arguments);
        if ((address == null || address.isBlank()) && environment != null) {
            address = environment.getProperty("server.address");
        }
        return isSupportedPublicAddress(address);
    }

    static boolean claimInitialRewrite() {
        return INITIAL_REWRITE_COMPLETED.compareAndSet(false, true);
    }

    static boolean initialRewriteCompleted() {
        return INITIAL_REWRITE_COMPLETED.get();
    }

    static void markInitialRewriteCompleted() {
        INITIAL_REWRITE_COMPLETED.set(true);
    }

    static void resetForTests() {
        INITIAL_REWRITE_COMPLETED.set(false);
    }

    static boolean isSupportedPublicAddress(final String address) {
        return address == null || address.isBlank() || LOOPBACK_HOST.equals(address);
    }

    /** Returns environment overrides that bind Grails internally on loopback. */
    public static Map<String, Object> internalBindProperties(final int publicPort) {
        if (publicPort < 1 || publicPort > 65_535) {
            throw new IllegalArgumentException("publicPort must be between 1 and 65535");
        }
        return Map.of(
            "server.port", "0",
            "server.address", LOOPBACK_HOST,
            PUBLIC_PORT_PROPERTY, Integer.toString(publicPort));
    }

    /** Enables the sample rewrite marker for the duration of the returned scope. */
    public static SampleRewriteScope enableSampleRewrite() {
        final String previous = System.getProperty(SAMPLE_REWRITE_PROPERTY);
        System.setProperty(SAMPLE_REWRITE_PROPERTY, "true");
        return new SampleRewriteScope(previous);
    }

    /** Restores the previous sample rewrite marker when closed. */
    public static final class SampleRewriteScope implements AutoCloseable {
        private final String previous;

        SampleRewriteScope(final String previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                System.clearProperty(SAMPLE_REWRITE_PROPERTY);
            } else {
                System.setProperty(SAMPLE_REWRITE_PROPERTY, previous);
            }
        }
    }

    /** Returns startup arguments that request an ephemeral internal loopback bind when a public port was supplied. */
    public static String[] launchArgumentsForInternalBind(final String[] originalArgs) {
        if (!loopbackHolderApplicable(originalArgs) || initialRewriteCompleted()) {
            return originalArgs.clone();
        }
        final Integer publicPort = GrailsContextRebuilder.parseServerPort(originalArgs);
        return publicPort != null && publicPort > 0
            ? GrailsContextRebuilder.withInternalBind(originalArgs, 0) : originalArgs.clone();
    }

    /** Returns the local web-server port reported by the context. */
    public static int localServerPort(final ConfigurableApplicationContext context) {
        final Integer port = findLocalServerPort(context);
        if (port == null || port <= 0) {
            throw new IllegalStateException("Grails web server local port is unavailable");
        }
        return port;
    }

    /** Binds the requested public loopback port to the context's internal web-server port. */
    public static GrailsLoopbackPortHolder bindPublicPort(
        final ConfigurableApplicationContext context,
        final String[] originalArgs
    ) {
        final Integer publicPort = requestedPublicPort(context, originalArgs);
        if (publicPort == null) {
            return null;
        }
        final int internalPort = localServerPort(context);
        if (internalPort == publicPort) {
            return null;
        }
        try {
            return new GrailsLoopbackPortHolder(publicPort, LOOPBACK_HOST, internalPort);
        } catch (final IOException exception) {
            throw new IllegalStateException("Unable to bind Grails public loopback port " + publicPort, exception);
        }
    }

    static Integer requestedPublicPort(
        final ConfigurableApplicationContext context,
        final String[] originalArgs
    ) {
        Integer publicPort = GrailsContextRebuilder.parseServerPort(originalArgs);
        if (publicPort == null || publicPort <= 0) {
            publicPort = parsePublicPortProperty(context);
        }
        return publicPort != null && publicPort > 0 ? publicPort : null;
    }

    /** Returns arguments that identify the initial context's actual internal port. */
    public static String[] servingArguments(
        final String[] originalArgs,
        final ConfigurableApplicationContext context
    ) {
        return GrailsContextRebuilder.withServerPort(originalArgs, localServerPort(context));
    }

    private static Integer parsePublicPortProperty(final ConfigurableApplicationContext context) {
        if (context == null) {
            return null;
        }
        final String configuredPort = context.getEnvironment().getProperty(PUBLIC_PORT_PROPERTY);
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

    private static Integer findLocalServerPort(final ConfigurableApplicationContext context) {
        if (context == null) {
            throw new IllegalStateException("Grails application context is unavailable");
        }
        final String configuredPort = context.getEnvironment().getProperty("local.server.port");
        if (configuredPort != null && !configuredPort.isBlank()) {
            try {
                return Integer.valueOf(configuredPort);
            } catch (final NumberFormatException exception) {
                throw new IllegalStateException("Grails web server local port is invalid: " + configuredPort, exception);
            }
        }
        final Method getWebServer;
        try {
            getWebServer = context.getClass().getMethod("getWebServer");
        } catch (final NoSuchMethodException ignored) {
            return null;
        }
        try {
            final Object webServer = getWebServer.invoke(context);
            if (webServer == null) {
                throw new IllegalStateException("Grails web server is unavailable");
            }
            final Object port = webServer.getClass().getMethod("getPort").invoke(webServer);
            if (!(port instanceof Integer integerPort)) {
                throw new IllegalStateException("Grails web server port is unavailable");
            }
            return integerPort;
        } catch (final IllegalAccessException | InvocationTargetException | NoSuchMethodException exception) {
            throw new IllegalStateException("Unable to read Grails web server local port", exception);
        }
    }
}
