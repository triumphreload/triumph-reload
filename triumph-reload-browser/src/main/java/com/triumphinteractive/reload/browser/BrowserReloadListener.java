package com.triumphinteractive.reload.browser;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.FileChange;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;

/**
 * Publishes browser events only from terminal reload callbacks.
 *
 * <p>The engine invokes {@link #onReloadCompleted} after a successful commit and
 * {@link #onReloadFailed} when compilation or a veto leaves the previous generation running.
 * {@link #onReloadStarted} and {@link #onClassified} never publish, so a connected browser cannot
 * refresh before the new code or resources are served.</p>
 */
public final class BrowserReloadListener implements ReloadListener {
    private final BrowserEventBus bus;
    private final Object classifiedLock = new Object();
    private ChangeSet classified;
    private String lastGood = "none";

    /**
     * Creates a listener that publishes to the given bus.
     *
     * @param bus shared event bus
     */
    public BrowserReloadListener(final BrowserEventBus bus) {
        this.bus = bus;
    }

    @Override
    public void onClassified(final ChangeSet set, final ReloadTier tier) {
        if (!BrowserConfig.current().enabled()) {
            return;
        }
        synchronized (classifiedLock) {
            classified = set;
        }
    }

    @Override
    public void onReloadStarted(final ReloadTier tier) {
        // Intentionally silent. A refresh here would run against the previous generation.
    }

    @Override
    public void onReloadCompleted(
        final ReloadTier tier,
        final boolean applied,
        final String detail,
        final Duration duration
    ) {
        if (!BrowserConfig.current().enabled()) {
            clearClassified();
            return;
        }
        if (!applied) {
            publishError(detail);
            return;
        }
        lastGood = tier.name();
        final ChangeSet changes = takeClassified();
        if (tier == ReloadTier.RESOURCE && cssOnly(changes)) {
            bus.publish("stylesheet", BrowserJson.stylesheets(cssNames(changes)));
            return;
        }
        bus.publish("reload", BrowserJson.reload(tier.name()));
    }

    @Override
    public void onReloadFailed(final ReloadTier tier, final Throwable error) {
        if (!BrowserConfig.current().enabled()) {
            clearClassified();
            return;
        }
        final String detail = error == null || error.getMessage() == null
            ? "Reload failed."
            : error.getMessage();
        publishError(detail);
    }

    private void publishError(final String detail) {
        clearClassified();
        bus.publish("error", BrowserJson.error(lastGood, detail, BrowserDiagnostic.parse(detail)));
    }

    private ChangeSet takeClassified() {
        synchronized (classifiedLock) {
            final ChangeSet current = classified;
            classified = null;
            return current;
        }
    }

    private void clearClassified() {
        synchronized (classifiedLock) {
            classified = null;
        }
    }

    private static boolean cssOnly(final ChangeSet changes) {
        if (changes == null || changes.changes().isEmpty()) {
            return false;
        }
        for (final FileChange change : changes.changes()) {
            if (change.kind() == com.triumphinteractive.reload.core.ChangeKind.DELETED || !isCss(change.path())) {
                return false;
            }
        }
        return true;
    }

    private static List<String> cssNames(final ChangeSet changes) {
        final List<String> names = new ArrayList<>();
        for (final FileChange change : changes.changes()) {
            // Keep source identity intact. Unknown source-to-URL mappings must reload, not guess by basename.
            final String name = change.path().normalize().toString().replace('\\', '/');
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    private static boolean isCss(final java.nio.file.Path path) {
        final java.nio.file.Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".css");
    }
}
