package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.core.FatalErrors;
import grails.config.Config;
import grails.core.GrailsApplication;
import grails.plugins.GrailsPlugin;
import grails.plugins.GrailsPluginManager;
import grails.util.Environment;
import grails.util.Metadata;
import groovy.util.ConfigObject;
import groovy.util.ConfigSlurper;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.BiPredicate;
import org.grails.plugins.AbstractGrailsPluginManager;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.FileSystemResource;

/**
 * Dispatches Grails plugin watched-resource events after Triumph has published the new bytes.
 *
 * <p>This replaces the notification half of {@code GrailsApp.enableDevelopmentModeWatch} without
 * starting Grails' directory watcher or its Groovy compiler. Paths
 * {@link GrailsRefreshSequencer#refreshedByTriumph already refreshed by Triumph} are skipped, except a
 * loaded controller. An ordinary controller body does not re-enter the controllers plugin. Other
 * plugins that watch the file still receive {@code onChange}, and enabled observers of an enabled
 * controllers plugin receive that event with the loaded class even when they watch nothing. A plugin that both
 * watches the controller file and observes controllers receives that controllers-owned map once.
 * Paths whose loaded class the sequencer delivered through {@code informOfClassChange} are skipped
 * only for the owning plugin and the observers that call actually notified. Plugin {@code onChange} and {@code onConfigChange} failures
 * are returned, not logged and ignored.</p>
 */
public final class GrailsPluginChangeBridge {
    private final Supplier<? extends GrailsPluginManager> pluginManager;
    private final Supplier<? extends GrailsApplication> application;

    /**
     * Creates a bridge that reads the active plugin manager on each batch.
     *
     * <p>Without a {@link GrailsApplication} supplier an {@code application.groovy} change fails,
     * because {@code onConfigChange} must receive the live config.</p>
     *
     * @param pluginManager supplies the live Grails plugin manager
     */
    public GrailsPluginChangeBridge(final Supplier<? extends GrailsPluginManager> pluginManager) {
        this(pluginManager, () -> null);
    }

    /**
     * Creates a bridge that reads the active plugin manager and application on each batch.
     *
     * @param pluginManager supplies the live Grails plugin manager
     * @param application supplies the live Grails application whose config receives
     *     {@code application.groovy} changes
     */
    public GrailsPluginChangeBridge(
        final Supplier<? extends GrailsPluginManager> pluginManager,
        final Supplier<? extends GrailsApplication> application
    ) {
        this.pluginManager = Objects.requireNonNull(pluginManager, "pluginManager");
        this.application = Objects.requireNonNull(application, "application");
    }

    /**
     * Returns a bridge that does not notify plugins.
     *
     * @return a non-null inactive bridge
     */
    public static GrailsPluginChangeBridge none() {
        return new GrailsPluginChangeBridge(() -> null);
    }

    /**
     * Notifies interested plugins that published files changed.
     *
     * @param changed published source or resource paths
     * @return a non-null result; failures name the plugin and are not swallowed
     * @see #dispatch(List, Collection)
     */
    public GrailsOperationResult notifyPublished(final List<Path> changed) {
        return dispatch(changed, List.of()).result();
    }

    /**
     * Notifies interested plugins of published files the sequencer did not already deliver.
     *
     * @param changed published source or resource paths
     * @param notifiedBySequencer paths whose loaded class this reload delivered through
     *     {@code informOfClassChange}
     * @return a non-null result; failures name the plugin and are not swallowed
     * @see #dispatch(List, Collection)
     */
    public GrailsOperationResult notifyPublished(
        final List<Path> changed,
        final Collection<Path> notifiedBySequencer
    ) {
        return dispatch(changed, notifiedBySequencer).result();
    }

    /**
     * Notifies interested plugins and records every delivery so it can be repeated after rollback.
     *
     * <p>The caller must invoke this only after the new bytes are visible in the runtime output.
     * This method does not compile, redefine, or copy classes. {@code application.groovy} is
     * parsed and merged into {@code grailsApplication.config}, {@code configChanged()} runs, and
     * every plugin then receives {@code onConfigChange} with that live config as the event source,
     * matching {@code AbstractGrailsPluginManager.informPluginsOfConfigChange}. Every other watched
     * file uses {@code onChange} with a {@link FileSystemResource}, which is the source Grails
     * passes when the file is not a loaded class. Paths in {@code notifiedBySequencer} already
     * received {@code onChange} with their {@link Class}, so they are skipped.</p>
     *
     * @param changed published source or resource paths
     * @param notifiedBySequencer paths whose loaded class this reload delivered through
     *     {@code informOfClassChange}
     * @return a non-null dispatch whose {@link Dispatch#result() result} names any failing plugin
     */
    public Dispatch dispatch(final List<Path> changed, final Collection<Path> notifiedBySequencer) {
        final Set<Path> alreadyNotified = new HashSet<>();
        for (final Path path : Objects.requireNonNull(notifiedBySequencer, "notifiedBySequencer")) {
            alreadyNotified.add(normalized(path));
        }
        return dispatch(changed.stream().filter(path -> !alreadyNotified.contains(normalized(path))).toList(),
            Map.of(), (type, plugin) -> false);
    }

    Dispatch dispatch(
        final List<Path> changed, final Map<Path, Class<?>> loadedClasses,
        final BiPredicate<Class<?>, GrailsPlugin> alreadyNotified
    ) {
        return dispatch(changed, loadedClasses, alreadyNotified, false);
    }

    GrailsOperationResult notifyRebuiltConfig(final List<Path> changed) {
        return dispatch(changed.stream().filter(path -> isApplicationConfig(path.toFile())).toList(),
            Map.of(), (type, plugin) -> false, true).result();
    }

    private Dispatch dispatch(
        final List<Path> changed, final Map<Path, Class<?>> loadedClasses,
        final BiPredicate<Class<?>, GrailsPlugin> alreadyNotified, final boolean configAlreadyLoaded
    ) {
        final List<Path> external = List.copyOf(Objects.requireNonNull(changed, "changed")).stream()
            .filter(path -> includePath(path, loadedClasses))
            .toList();
        if (external.isEmpty()) {
            return Dispatch.none();
        }
        final GrailsPluginManager manager;
        try {
            manager = pluginManager.get();
        } catch (final Throwable failure) {
            return Dispatch.failed("Grails plugin manager unavailable: " + describe(failure));
        }
        if (manager == null) {
            return Dispatch.none();
        }
        if (manager.isShutdown()) {
            return Dispatch.failed("Grails plugin manager is shut down; plugin onChange was not delivered");
        }
        final GrailsPlugin[] plugins = manager.getAllPlugins();
        if (plugins == null || plugins.length == 0) {
            return Dispatch.none();
        }
        final Dispatch dispatch = new Dispatch();
        for (final Path path : external) {
            final File file = normalized(path).toFile();
            if (isApplicationConfig(file)) {
                notifyConfigChange(plugins, file, dispatch, configAlreadyLoaded);
                continue;
            }
            notifyFileChange(manager, plugins, file, loadedClasses.get(normalized(path)), alreadyNotified, dispatch);
        }
        return dispatch;
    }

    private void notifyConfigChange(
        final GrailsPlugin[] plugins, final File file, final Dispatch dispatch, final boolean configAlreadyLoaded
    ) {
        final GrailsApplication grailsApplication;
        try {
            grailsApplication = application.get();
        } catch (final Throwable failure) {
            dispatch.failures.add("GrailsApplication unavailable for " + file + ": " + describe(failure));
            return;
        }
        if (grailsApplication == null) {
            dispatch.failures.add("GrailsApplication unavailable for " + file
                + "; onConfigChange requires the live config");
            return;
        }
        if (configAlreadyLoaded) {
            try {
                notifyConfigPlugins(plugins, file, dispatch, Objects.requireNonNull(grailsApplication.getConfig(), "live config"));
            } catch (final Throwable failure) {
                dispatch.failures.add("replacement application config unavailable for " + file + ": " + describe(failure));
            }
            return;
        }
        final ConfigObject parsed;
        try {
            parsed = configSlurper(grailsApplication).parse(file.toURI().toURL());
        } catch (final Throwable failure) {
            dispatch.failures.add("application config parse failed for " + file + ": " + describe(failure));
            return;
        }
        final Config config;
        try {
            dispatch.configMerged = true;
            config = grailsApplication.getConfig();
            config.merge(asConfigMap(parsed));
            config.merge(asConfigMap(parsed.flatten()));
            grailsApplication.configChanged();
        } catch (final Throwable failure) {
            dispatch.failures.add("application config merge failed for " + file + ": " + describe(failure));
            return;
        }
        notifyConfigPlugins(plugins, file, dispatch, config);
    }

    private static void notifyConfigPlugins(
        final GrailsPlugin[] plugins, final File file, final Dispatch dispatch, final Config config
    ) {
        for (final GrailsPlugin plugin : plugins) {
            if (plugin == null) {
                continue;
            }
            try {
                plugin.notifyOfEvent(GrailsPlugin.EVENT_ON_CONFIG_CHANGE, config);
                dispatch.notified++;
            } catch (final Throwable failure) {
                dispatch.failures.add(pluginName(plugin) + " onConfigChange failed for " + file + ": "
                    + describe(failure));
            }
        }
    }

    private void notifyFileChange(
        final GrailsPluginManager manager, final GrailsPlugin[] plugins, final File file, final Class<?> loadedClass,
        final BiPredicate<Class<?>, GrailsPlugin> alreadyNotified, final Dispatch dispatch
    ) {
        final String absolutePath = file.getAbsolutePath();
        final boolean controllerFile = ArtefactClassifier.classify(file.toPath()) == GrailsArtefactType.CONTROLLER;
        final String[] profiles;
        if (controllerFile) {
            profiles = controllerObserverProfiles(file, dispatch);
            if (profiles == null) {
                return;
            }
        } else {
            profiles = null;
        }
        final Set<GrailsPlugin> delivered = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<GrailsPlugin> blocked = Collections.newSetFromMap(new IdentityHashMap<>());
        if (controllerFile && loadedClass != null) {
            final List<GrailsPlugin> controllersPlugins = new ArrayList<>();
            for (final GrailsPlugin plugin : plugins) {
                if (plugin == null || !controllerPlugin(plugin) || alreadyNotified.test(loadedClass, plugin)) {
                    continue;
                }
                if (!controllerPluginEnabled(plugin, profiles, file, dispatch, blocked)) {
                    continue;
                }
                controllersPlugins.add(plugin);
            }
            if (!controllersPlugins.isEmpty()) {
                deliverControllerObservers(manager, controllersPlugins, file, loadedClass, alreadyNotified, delivered,
                    blocked, profiles, dispatch);
            }
        }
        for (final GrailsPlugin plugin : plugins) {
            if (plugin == null || delivered.contains(plugin)
                || loadedClass != null && alreadyNotified.test(loadedClass, plugin)) {
                continue;
            }
            if (controllerFile && controllerPlugin(plugin)) {
                continue;
            }
            final boolean interested;
            try {
                interested = plugin.hasInterestInChange(absolutePath);
            } catch (final Throwable failure) {
                dispatch.failures.add(pluginName(plugin) + " watchedResources match failed for " + file + ": "
                    + describe(failure));
                continue;
            }
            if (!interested) {
                continue;
            }
            if (controllerFile && !controllerPluginEnabled(plugin, profiles, file, dispatch, blocked)) {
                continue;
            }
            final Collection<?> watcherObservers;
            try {
                watcherObservers = manager.getPluginObservers(plugin);
            } catch (final Throwable failure) {
                dispatch.failures.add(pluginName(plugin) + " observers unavailable for " + file + ": "
                    + describe(failure));
                continue;
            }
            if (sharesDeliveredObserver(watcherObservers, delivered, loadedClass, alreadyNotified)) {
                deliverWatcherWithoutRepeatedObservers(
                    plugin, watcherObservers, file, loadedClass, alreadyNotified, delivered, blocked, profiles,
                    controllerFile, dispatch);
                continue;
            }
            if (recordDelivery(dispatch, plugin, file, loadedClass, null, delivered)
                && hasPluginObserver(watcherObservers)
                && ownerForwardsObservers(plugin, file, profiles, dispatch, blocked)) {
                addForwardedObservers(
                    watcherObservers, file, profiles, controllerFile, dispatch, delivered, blocked);
            }
        }
    }

    private static boolean sharesDeliveredObserver(
        final Collection<?> observers,
        final Set<GrailsPlugin> delivered,
        final Class<?> loadedClass,
        final BiPredicate<Class<?>, GrailsPlugin> alreadyNotified
    ) {
        if (observers == null) {
            return false;
        }
        for (final Object candidate : observers) {
            if (!(candidate instanceof final GrailsPlugin observer)) {
                continue;
            }
            if (delivered.contains(observer)
                || loadedClass != null && alreadyNotified.test(loadedClass, observer)) {
                return true;
            }
        }
        return false;
    }

    private void deliverWatcherWithoutRepeatedObservers(
        final GrailsPlugin watcher,
        final Collection<?> watcherObservers,
        final File file,
        final Class<?> loadedClass,
        final BiPredicate<Class<?>, GrailsPlugin> alreadyNotified,
        final Set<GrailsPlugin> delivered,
        final Set<GrailsPlugin> blocked,
        final String[] profiles,
        final boolean controllerFile,
        final Dispatch dispatch
    ) {
        final Object instance;
        try {
            instance = watcher.getInstance();
        } catch (final Throwable failure) {
            dispatch.failures.add(pluginName(watcher) + " instance unavailable for " + file + ": "
                + describe(failure));
            return;
        }
        final Map<String, Object> event;
        try {
            final Object source = loadedClass != null ? loadedClass : new FileSystemResource(file);
            event = ownedEvent(watcher, instance, source);
        } catch (final Throwable failure) {
            dispatch.failures.add(pluginName(watcher) + " onChange failed for " + file + ": " + describe(failure));
            return;
        }
        if (!recordDelivery(dispatch, watcher, file, loadedClass, event, delivered)) {
            return;
        }
        if (!ownerForwardsObservers(watcher, file, profiles, dispatch, blocked)) {
            return;
        }
        if (watcherObservers == null) {
            return;
        }
        final String[] observerProfiles;
        if (controllerFile) {
            observerProfiles = profiles;
        } else {
            observerProfiles = controllerObserverProfiles(file, dispatch);
            if (observerProfiles == null) {
                return;
            }
        }
        for (final Object candidate : watcherObservers) {
            if (!(candidate instanceof final GrailsPlugin observer) || observer == watcher
                || delivered.contains(observer) || blocked.contains(observer)
                || loadedClass != null && alreadyNotified.test(loadedClass, observer)) {
                continue;
            }
            if (controllerFile) {
                if (!controllerPluginEnabled(observer, observerProfiles, file, dispatch, blocked)) {
                    continue;
                }
            } else if (!plainObserverEnabled(observer, observerProfiles, file, dispatch, blocked)) {
                continue;
            }
            recordDelivery(dispatch, observer, file, loadedClass, event, delivered);
        }
    }

    private static boolean hasPluginObserver(final Collection<?> observers) {
        if (observers == null) {
            return false;
        }
        for (final Object candidate : observers) {
            if (candidate instanceof GrailsPlugin) {
                return true;
            }
        }
        return false;
    }

    private boolean ownerForwardsObservers(
        final GrailsPlugin owner,
        final File file,
        final String[] profiles,
        final Dispatch dispatch,
        final Set<GrailsPlugin> blocked
    ) {
        final String[] activeProfiles = profiles != null ? profiles : controllerObserverProfiles(file, dispatch);
        if (activeProfiles == null) {
            return false;
        }
        return plainObserverEnabled(owner, activeProfiles, file, dispatch, blocked);
    }

    private boolean plainObserverEnabled(
        final GrailsPlugin plugin,
        final String[] profiles,
        final File file,
        final Dispatch dispatch,
        final Set<GrailsPlugin> blocked
    ) {
        if (blocked.contains(plugin)) {
            return false;
        }
        try {
            return plugin.isEnabled(profiles);
        } catch (final Throwable failure) {
            blocked.add(plugin);
            dispatch.failures.add(pluginName(plugin) + " enabled check failed for " + file + ": "
                + describe(failure));
            return false;
        }
    }

    private void addForwardedObservers(
        final Collection<?> watcherObservers,
        final File file,
        final String[] profiles,
        final boolean controllerFile,
        final Dispatch dispatch,
        final Set<GrailsPlugin> delivered,
        final Set<GrailsPlugin> blocked
    ) {
        if (watcherObservers == null) {
            return;
        }
        String[] activeProfiles = profiles;
        for (final Object candidate : watcherObservers) {
            if (!(candidate instanceof final GrailsPlugin observer) || delivered.contains(observer)) {
                continue;
            }
            if (activeProfiles == null) {
                activeProfiles = controllerObserverProfiles(file, dispatch);
                if (activeProfiles == null) {
                    return;
                }
            }
            final boolean enabled = controllerFile
                ? controllerPluginEnabled(observer, activeProfiles, file, dispatch, blocked)
                : plainObserverEnabled(observer, activeProfiles, file, dispatch, blocked);
            if (enabled) {
                delivered.add(observer);
            }
        }
    }

    private static boolean recordDelivery(
        final Dispatch dispatch,
        final GrailsPlugin plugin,
        final File file,
        final Class<?> loadedClass,
        final Map<String, Object> observerEvent,
        final Set<GrailsPlugin> delivered
    ) {
        delivered.add(plugin);
        final FileChange delivery = new FileChange(plugin, file, loadedClass, observerEvent);
        dispatch.fileChanges.add(delivery);
        final String failure = delivery.deliver();
        if (failure == null) {
            dispatch.notified++;
            return true;
        }
        dispatch.failures.add(failure);
        return false;
    }

    private boolean controllerPluginEnabled(
        final GrailsPlugin plugin,
        final String[] profiles,
        final File file,
        final Dispatch dispatch,
        final Set<GrailsPlugin> blocked
    ) {
        if (blocked.contains(plugin)) {
            return false;
        }
        try {
            return plugin.isEnabled(profiles);
        } catch (final Throwable failure) {
            blocked.add(plugin);
            dispatch.failures.add(pluginName(plugin) + " enabled check failed for " + file + ": "
                + describe(failure));
            return false;
        }
    }

    private void deliverControllerObservers(
        final GrailsPluginManager manager,
        final List<GrailsPlugin> controllersPlugins,
        final File file,
        final Class<?> loadedClass,
        final BiPredicate<Class<?>, GrailsPlugin> alreadyNotified,
        final Set<GrailsPlugin> delivered,
        final Set<GrailsPlugin> blocked,
        final String[] profiles,
        final Dispatch dispatch
    ) {
        for (final GrailsPlugin controllers : controllersPlugins) {
            final Collection<?> observers;
            try {
                observers = manager.getPluginObservers(controllers);
            } catch (final Throwable failure) {
                dispatch.failures.add(pluginName(controllers) + " observers unavailable for " + file + ": "
                    + describe(failure));
                continue;
            }
            if (observers == null) {
                dispatch.failures.add(pluginName(controllers) + " observers unavailable for " + file
                    + "; controller onChange was not delivered");
                continue;
            }
            Object pluginInstance = null;
            boolean instanceResolved = false;
            for (final Object candidate : observers) {
                if (!(candidate instanceof final GrailsPlugin observer) || observer == controllers
                    || controllerPlugin(observer)) {
                    continue;
                }
                if (delivered.contains(observer) || blocked.contains(observer)
                    || alreadyNotified.test(loadedClass, observer)) {
                    continue;
                }
                if (!controllerPluginEnabled(observer, profiles, file, dispatch, blocked)) {
                    continue;
                }
                if (!instanceResolved) {
                    instanceResolved = true;
                    try {
                        pluginInstance = controllers.getInstance();
                    } catch (final Throwable failure) {
                        dispatch.failures.add(pluginName(controllers) + " instance unavailable for " + file + ": "
                            + describe(failure));
                        break;
                    }
                    if (pluginInstance == null) {
                        dispatch.failures.add(pluginName(controllers) + " instance unavailable for " + file);
                        break;
                    }
                }
                final Map<String, Object> event;
                try {
                    event = controllerOwnedEvent(controllers, pluginInstance, loadedClass);
                } catch (final Throwable failure) {
                    dispatch.failures.add(pluginName(observer) + " onChange failed for " + file + ": "
                        + describe(failure));
                    continue;
                }
                delivered.add(observer);
                final FileChange delivery = new FileChange(observer, file, loadedClass, event);
                dispatch.fileChanges.add(delivery);
                final String failure = delivery.deliver();
                if (failure == null) {
                    dispatch.notified++;
                } else {
                    dispatch.failures.add(failure);
                }
            }
        }
    }

    private Map<String, Object> controllerOwnedEvent(
        final GrailsPlugin controllers, final Object pluginInstance, final Class<?> loadedClass
    ) {
        return ownedEvent(controllers, pluginInstance, loadedClass);
    }

    private Map<String, Object> ownedEvent(
        final GrailsPlugin owner, final Object pluginInstance, final Object source
    ) {
        final Map<String, Object> event = new HashMap<>();
        event.put("source", source);
        event.put("plugin", pluginInstance);
        event.put("manager", owner.getManager());
        GrailsApplication grailsApplication = null;
        try {
            grailsApplication = application.get();
        } catch (final Throwable failure) {
            grailsApplication = null;
        }
        ApplicationContext context = null;
        if (grailsApplication != null) {
            try {
                context = grailsApplication.getMainContext();
            } catch (final Throwable failure) {
                context = null;
            }
        }
        if (grailsApplication == null) {
            if (pluginMember(owner, "grailsApplication") instanceof final GrailsApplication stored) {
                grailsApplication = stored;
            }
        }
        if (context == null && pluginMember(owner, "applicationContext") instanceof final ApplicationContext stored) {
            context = stored;
        }
        event.put("application", grailsApplication);
        event.put("ctx", context);
        return event;
    }

    private static Object pluginMember(final GrailsPlugin plugin, final String name) {
        if (plugin == null || name == null) {
            return null;
        }
        for (Class<?> type = plugin.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                final java.lang.reflect.Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(plugin);
            } catch (final NoSuchFieldException notDeclared) {
                continue;
            } catch (final ReflectiveOperationException | SecurityException failure) {
                return null;
            }
        }
        return null;
    }

    private String[] controllerObserverProfiles(final File file, final Dispatch dispatch) {
        final GrailsApplication grailsApplication;
        try {
            grailsApplication = application.get();
        } catch (final Throwable failure) {
            dispatch.failures.add("controller observer profiles unavailable for " + file + ": " + describe(failure));
            return null;
        }
        if (grailsApplication == null) {
            return new String[0];
        }
        try {
            final ApplicationContext context = grailsApplication.getMainContext();
            if (context == null || context.getEnvironment() == null) {
                dispatch.failures.add("Grails application context unavailable for " + file
                    + "; controller observers were not delivered");
                return null;
            }
            final String[] profiles = context.getEnvironment().getActiveProfiles();
            return profiles == null ? new String[0] : profiles;
        } catch (final Throwable failure) {
            dispatch.failures.add("controller observer profiles unavailable for " + file + ": " + describe(failure));
            return null;
        }
    }

    // Mirrors the package-private AbstractGrailsPluginManager.getConfigSlurper binding.
    private static ConfigSlurper configSlurper(final GrailsApplication grailsApplication) {
        final ConfigSlurper slurper = new ConfigSlurper(Environment.getCurrent().getName());
        final Map<String, Object> binding = new HashMap<>();
        binding.put("userHome", System.getProperty("user.home"));
        final Metadata metadata = grailsApplication.getMetadata();
        if (metadata != null) {
            binding.put("appName", metadata.getApplicationName());
            binding.put("appVersion", metadata.getApplicationVersion());
        }
        binding.put("grailsApplication", grailsApplication);
        slurper.setBinding(binding);
        return slurper;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asConfigMap(final Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static Path normalized(final Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static boolean includePath(final Path path, final Map<Path, Class<?>> loadedClasses) {
        if (!GrailsRefreshSequencer.refreshedByTriumph(path)) {
            return true;
        }
        if (ArtefactClassifier.classify(path) != GrailsArtefactType.CONTROLLER) {
            return false;
        }
        return loadedClasses.get(normalized(path)) != null;
    }

    private static boolean controllerPlugin(final GrailsPlugin plugin) {
        try {
            return "controllers".equals(plugin.getName());
        } catch (final Throwable failure) {
            return false;
        }
    }

    private static boolean isApplicationConfig(final File file) {
        return AbstractGrailsPluginManager.CONFIG_FILE.equals(file.getName());
    }

    private static String pluginName(final GrailsPlugin plugin) {
        try {
            final String name = plugin.getName();
            return name == null || name.isBlank() ? plugin.getClass().getName() : name;
        } catch (final Throwable failure) {
            return plugin.getClass().getName();
        }
    }

    private static String describe(final Throwable failure) {
        final String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /**
     * The plugin deliveries attempted for one batch, including the one that failed.
     *
     * <p>A plugin can update its own state before {@code onChange} throws, and earlier plugins in
     * the batch have already applied the new generation. After the caller restores the published
     * files, {@link #renotifyAfterRollback()} repeats those deliveries so plugin state follows the
     * restored files.</p>
     */
    public static final class Dispatch {
        private final List<FileChange> fileChanges = new ArrayList<>();
        private final List<String> failures = new ArrayList<>();
        private int notified;
        private boolean configMerged;

        private Dispatch() {
        }

        /**
         * Returns a dispatch that delivered nothing.
         *
         * @return a non-null successful empty dispatch
         */
        public static Dispatch none() {
            return new Dispatch();
        }

        private static Dispatch failed(final String failure) {
            final Dispatch dispatch = new Dispatch();
            dispatch.failures.add(failure);
            return dispatch;
        }

        /**
         * Returns the outcome of the forward delivery.
         *
         * @return a non-null result naming every failing plugin
         */
        public GrailsOperationResult result() {
            return failures.isEmpty()
                ? GrailsOperationResult.completed(notified)
                : new GrailsOperationResult(false, notified, failures);
        }

        boolean attempted() {
            return configMerged || !fileChanges.isEmpty();
        }

        /**
         * Fails closed for attempted {@code onChange} deliveries without runtime resource provenance.
         *
         * <p>An {@code application.groovy} merge cannot be reverted in place, because
         * {@code Config.merge} only adds and overwrites keys. That case, and any plugin that fails
         * again, is reported as a failure: plugin state no longer matches the restored files.</p>
         *
         * @return a non-null result; unsuccessful when plugin state could not be restored
         */
        public GrailsOperationResult renotifyAfterRollback() {
            return renotifyAfterRollback(ResourcePublisher.PublishedResources.none());
        }

        /**
         * Repeats attempted deliveries using the publisher's restored runtime resources, never the
         * edited source files. Unknown runtime representations fail closed.
         *
         * @param publication the publication whose rollback has already succeeded
         * @return a non-null result; unsuccessful when plugin state could not be restored
         */
        public GrailsOperationResult renotifyAfterRollback(final ResourcePublisher.PublishedResources publication) {
            Objects.requireNonNull(publication, "publication");
            final List<String> restoreFailures = new ArrayList<>();
            int restored = 0;
            for (final FileChange delivery : fileChanges) {
                final Path runtimeResource = publication.restoredResource(delivery.file().toPath()).orElse(null);
                if (delivery.loadedClass() != null || runtimeResource == null
                    || !normalized(runtimeResource).equals(normalized(delivery.file().toPath()))) {
                    restoreFailures.add("No identity-preserving restored runtime resource is known for " + delivery.file());
                    continue;
                }
                final String failure = delivery.deliver();
                if (failure == null) {
                    restored++;
                } else {
                    restoreFailures.add(failure);
                }
            }
            if (configMerged) {
                restoreFailures.add("application.groovy was already merged into the live Grails config"
                    + " and cannot be reverted in place");
            }
            return restoreFailures.isEmpty()
                ? GrailsOperationResult.completed(restored)
                : new GrailsOperationResult(false, restored, restoreFailures);
        }
    }

    private record FileChange(
        GrailsPlugin plugin,
        File file,
        Class<?> loadedClass,
        Map<String, Object> observerEvent
    ) {
        String deliver() {
            try {
                if (observerEvent != null) {
                    plugin.notifyOfEvent(observerEvent);
                } else {
                    plugin.notifyOfEvent(GrailsPlugin.EVENT_ON_CHANGE,
                        loadedClass != null ? loadedClass : new FileSystemResource(file));
                }
                return null;
            } catch (final Throwable failure) {
                FatalErrors.rethrow(failure);
                return pluginName(plugin) + " onChange failed for " + file + ": " + describe(failure);
            }
        }
    }
}
