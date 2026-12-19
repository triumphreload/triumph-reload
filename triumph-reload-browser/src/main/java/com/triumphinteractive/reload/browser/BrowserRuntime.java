package com.triumphinteractive.reload.browser;

import com.triumphinteractive.reload.core.ReloadListener;

/**
 * Process-wide browser bus shared by the reload listener and the servlet installed in the
 * application context.
 */
public final class BrowserRuntime {
    private static final BrowserEventBus BUS = new BrowserEventBus();
    private static final BrowserReloadListener LISTENER = new BrowserReloadListener(BUS);

    private BrowserRuntime() {
    }

    /**
     * Shared event bus.
     *
     * @return the process bus
     */
    public static BrowserEventBus bus() {
        return BUS;
    }

    /**
     * Listener that publishes to {@link #bus()}.
     *
     * @return the shared listener
     */
    public static ReloadListener listener() {
        return LISTENER;
    }
}
