package com.triumphinteractive.reload.browser;

/**
 * Loopback gate for the browser endpoint and script injection.
 */
public final class BrowserAccess {
    private BrowserAccess() {
    }

    /**
     * Whether a remote address may use browser feedback.
     *
     * @param remoteAddress servlet remote address, or null
     * @return whether the request is permitted
     */
    public static boolean allows(final String remoteAddress) {
        return isLoopback(remoteAddress);
    }

    static boolean allowsTransportPeer(final jakarta.servlet.ServletRequest request) {
        jakarta.servlet.ServletRequest transport = request;
        // ForwardedHeaderFilter rewrites wrapper addresses, not the container request's peer.
        while (transport instanceof jakarta.servlet.ServletRequestWrapper wrapper) {
            transport = wrapper.getRequest();
        }
        // Tomcat native forwarding rewrites even the container request and may consume its headers.
        // Its forwarding marker is independent of the optional access-log request attributes.
        if (Boolean.TRUE.equals(transport.getAttribute("org.apache.tomcat.request.forwarded"))) {
            return false;
        }
        // Jetty native forwarding wraps core connection metadata, not the servlet request.
        // Reject wrapped metadata even with custom forwarding header names. Keep Jetty optional.
        if (transport.getClass().getName().startsWith("org.eclipse.jetty.")) {
            try {
                final ClassLoader loader = transport.getClass().getClassLoader();
                final Class<?> coreRequest = Class.forName("org.eclipse.jetty.server.Request", false, loader);
                final Object core = transport.getClass().getMethod("getRequest").invoke(transport);
                final Object metadata = coreRequest.getMethod("getConnectionMetaData").invoke(core);
                if (Class.forName("org.eclipse.jetty.server.ConnectionMetaData$Wrapper", false, loader)
                    .isInstance(metadata)) {
                    return false;
                }
            } catch (final ReflectiveOperationException | LinkageError | SecurityException unavailable) {
                // An unknown Jetty API cannot establish an unmodified transport peer.
                return false;
            }
        }
        return allows(transport.getRemoteAddr());
    }

    /**
     * Whether the address is an IPv4 or IPv6 loopback address.
     *
     * @param remoteAddress servlet remote address, or null
     * @return whether the address is loopback
     */
    public static boolean isLoopback(final String remoteAddress) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return false;
        }
        final String address = stripZone(remoteAddress.trim());
        return "127.0.0.1".equals(address)
            || "::1".equals(address)
            || "0:0:0:0:0:0:0:1".equals(address)
            || address.matches("127\\.(?:[0-9]{1,3}\\.){2}[0-9]{1,3}");
    }

    private static String stripZone(final String address) {
        final int zone = address.indexOf('%');
        final String withoutZone = zone < 0 ? address : address.substring(0, zone);
        if (withoutZone.startsWith("[") && withoutZone.endsWith("]")) {
            return withoutZone.substring(1, withoutZone.length() - 1);
        }
        return withoutZone;
    }
}
