package com.triumphinteractive.reload.browser;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.FileChange;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.SourceRootsProperty;

/**
 * Publishes browser events only from terminal reload callbacks.
 *
 * <p>The engine invokes {@link #onReloadCompleted} after a successful commit and
 * {@link #onReloadFailed} when compilation or a veto leaves the previous generation running.
 * {@link #onReloadStarted} and {@link #onClassified} never publish, so a connected browser cannot
 * refresh before the new code or resources are served.</p>
 */
public final class BrowserReloadListener implements ReloadListener {
    /** Plain source roots of the running application, for launches that don't use the Gradle plugin. */
    static final String SOURCE_ROOTS = SourceRootsProperty.NAME;
    // The lookbehind leaves the separator unconsumed, so directly nested roots are all found.
    private static final Pattern GRAILS_ASSET_ROOT = Pattern.compile("(?<=^|/)grails-app/assets/[^/]+/");
    private static final Pattern WEBAPP_ROOT = Pattern.compile("(?<=^|/)src/main/webapp/");
    private static final Pattern RESOURCE_ROOT =
        Pattern.compile("(?<=^|/)(?:src/[^/]+/resources|build/resources/[^/]+)/");
    /** Spring Boot's default classpath locations for static content. */
    private static final Pattern SPRING_STATIC_LOCATION =
        Pattern.compile("(?:META-INF/resources|resources|static|public)/");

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
            final Optional<List<String>> names = cssNames(changes);
            if (names.isPresent()) {
                bus.publish("stylesheet", BrowserJson.stylesheets(names.get()));
                return;
            }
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

    /** Returns the served path of every changed stylesheet, or empty when one of them is unknown. */
    private static Optional<List<String>> cssNames(final ChangeSet changes) {
        final List<Path> sourceRoots = sourceRoots();
        final List<String> names = new ArrayList<>();
        for (final FileChange change : changes.changes()) {
            final Optional<String> name = webPath(change.path().normalize().toString(), sourceRoots);
            if (name.isEmpty()) {
                return Optional.empty();
            }
            if (!names.contains(name.get())) {
                names.add(name.get());
            }
        }
        return Optional.of(names);
    }

    /** The roots that the attachers watch. {@link SourceRootsProperty} never returns a blank one. */
    static List<Path> sourceRoots() {
        return SourceRootsProperty.configured().orElse(List.of()).stream()
            .map(root -> Path.of(root).toAbsolutePath().normalize())
            .toList();
    }

    /**
     * Maps a watched stylesheet file to the context-relative URL path that serves it.
     *
     * <p>The root nearest to the file decides, because a project can be inside another project's
     * {@code src/main/webapp}. Outside the conventional roots, only a configured source root is evidence
     * that a folder such as {@code static} is served.</p>
     *
     * @param file stylesheet path as reported by the engine
     * @param sourceRoots configured source roots, which can include custom resource directories
     * @return the served path, or empty when it is unknown and the page must reload
     */
    static Optional<String> webPath(final String file, final List<Path> sourceRoots) {
        final String path = file.replace('\\', '/');
        final int asset = lastEnd(GRAILS_ASSET_ROOT, path);
        final int webapp = lastEnd(WEBAPP_ROOT, path);
        int resources = lastEnd(RESOURCE_ROOT, path);
        for (final Path root : sourceRoots) {
            final String prefix = root.toString().replace('\\', '/').replaceFirst("/*$", "/");
            if (path.startsWith(prefix)) {
                resources = Math.max(resources, prefix.length());
            }
        }
        if (asset >= 0 && asset >= Math.max(webapp, resources)) {
            return Optional.of("/assets/" + path.substring(asset));
        }
        if (webapp >= 0 && webapp >= resources) {
            return Optional.of("/" + path.substring(webapp));
        }
        if (resources < 0) {
            return Optional.empty();
        }
        final Matcher served = SPRING_STATIC_LOCATION.matcher(path).region(resources, path.length());
        return served.lookingAt() ? Optional.of("/" + path.substring(served.end())) : Optional.empty();
    }

    private static int lastEnd(final Pattern root, final String path) {
        return root.matcher(path).results().mapToInt(MatchResult::end).reduce(-1, (first, last) -> last);
    }

    private static boolean isCss(final Path path) {
        final Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".css");
    }
}
