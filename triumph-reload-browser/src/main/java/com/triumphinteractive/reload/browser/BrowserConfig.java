package com.triumphinteractive.reload.browser;

/**
 * Development browser-feedback settings.
 *
 * <p>Absent properties keep feedback on, at {@code /__triumph}, and loopback-only. The attachers
 * consult this only after Triumph is attached, so a production process that never attaches does
 * not read these flags into a live endpoint.</p>
 *
 * @param enabled whether connected browsers should receive reload and error events
 * @param path reserved application path prefix, without a trailing slash
 */
public record BrowserConfig(boolean enabled, String path) {
    /** System property that turns browser feedback off when set to {@code false}. */
    public static final String ENABLED = "triumph.reload.browser.enabled";
    /** System property for the reserved path prefix. Default {@code /__triumph}. */
    public static final String PATH = "triumph.reload.browser.path";
    /** Default reserved path prefix. */
    public static final String DEFAULT_PATH = "/__triumph";

    /**
     * Reads the current JVM system properties.
     *
     * @return the active browser configuration
     */
    public static BrowserConfig current() {
        return from(
            System.getProperty(ENABLED),
            System.getProperty(PATH));
    }

    /**
     * Builds a configuration from raw property values. Invalid paths fall back to the default
     * rather than failing application startup.
     *
     * @param enabledProperty raw enabled flag, or null for the default
     * @param pathProperty raw path, or null for the default
     * @return a validated configuration
     */
    public static BrowserConfig from(
        final String enabledProperty,
        final String pathProperty
    ) {
        return new BrowserConfig(parseEnabled(enabledProperty), normalizePath(pathProperty));
    }

    /**
     * Server-sent event path under {@link #path()}.
     *
     * @return the events path
     */
    public String eventsPath() {
        return path + "/events";
    }

    /**
     * One-line client script path under {@link #path()}.
     *
     * @return the client script path
     */
    public String clientPath() {
        return path + "/client.js";
    }

    private static boolean parseEnabled(final String raw) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return !"false".equalsIgnoreCase(raw) && !"0".equals(raw) && !"no".equalsIgnoreCase(raw);
    }

    static String normalizePath(final String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PATH;
        }
        String path = raw.trim();
        if (!path.matches("/[A-Za-z0-9_/-]+") || path.contains("//")) {
            return DEFAULT_PATH;
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }
}
