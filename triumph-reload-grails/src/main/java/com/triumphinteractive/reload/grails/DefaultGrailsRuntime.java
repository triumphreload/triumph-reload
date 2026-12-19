package com.triumphinteractive.reload.grails;

import grails.core.ArtefactHandler;
import grails.core.GrailsApplication;
import grails.core.GrailsClass;
import grails.core.GrailsControllerClass;
import grails.plugins.GrailsPlugin;
import grails.plugins.GrailsPluginManager;
import groovy.lang.GroovySystem;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Consumer;
import org.grails.core.artefact.ControllerArtefactHandler;
import org.grails.plugins.support.WatchPattern;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.engine.SpringMessageSourceCacheEvictor;

/**
 * Default bridge from Triumph Reload to a running Grails application.
 *
 * <p>The stable bindings are {@link GrailsPluginManager#informOfClassChange(Class)}
 * ({@code grails-core/grails-core/src/main/groovy/grails/plugins/GrailsPluginManager.java:247})
 * and {@link GrailsApplication#refresh()}
 * ({@code grails-core/grails-core/src/main/groovy/grails/core/GrailsApplication.java:141}).
 * Grails 8.0.0-M5 exposes no refresh operation on {@code UrlMappingsHolder}; URL mappings are
 * therefore republished by reproducing the holder construction and
 * {@code HotSwappableTargetSource.swap} sequence used by {@code UrlMappingsGrailsPlugin.onChange}
 * ({@code grails-core/grails-url-mappings/src/main/groovy/org/grails/plugins/web/mapping/}
 * {@code UrlMappingsGrailsPlugin.groovy:147-154}).</p>
 *
 * <p>Optional GSP cache operations bind to {@code GroovyPagesTemplateEngine.clearPageCache()}
 * ({@code grails-core/grails-gsp/core/src/main/groovy/org/grails/gsp/}
 * {@code GroovyPagesTemplateEngine.java:811}),
 * {@code GroovyPagesTemplateRenderer.clearCache()} ({@code grails-core/grails-gsp/}
 * {@code grails-web-gsp/src/main/groovy/org/grails/web/gsp/}
 * {@code GroovyPagesTemplateRenderer.java:120}), and {@code GroovyPageViewResolver.clearCache()}.
 * They are discovered by bean name so this module retains only a {@code compileOnly} dependency on
 * Grails core. {@code TagLibraryLookup.clear()} is not invoked: a body-only TagLib redefinition
 * must keep the registered instance so rendered GSP can re-invoke it.</p>
 *
 * <p>Every operation is isolated. Missing optional modules, changed milestone APIs, and runtime
 * failures are logged and do not interrupt the remaining reload sequence.</p>
 */
public final class DefaultGrailsRuntime implements GrailsRuntime {
    private static final System.Logger LOGGER = System.getLogger(DefaultGrailsRuntime.class.getName());
    private static final AtomicBoolean LIVE_MESSAGE_REREAD = new AtomicBoolean();
    private static final String TEMPLATE_ENGINE = "groovyPagesTemplateEngine";
    private static final String TEMPLATE_RENDERER = "groovyPagesTemplateRenderer";
    private static final String PAGE_VIEW_RESOLVER = "groovyPageViewResolver";

    private final Supplier<?> grailsApplication;
    private final Supplier<?> pluginManager;
    private final Set<Path> publishedResourceRoots;

    /**
     * Creates a runtime bridge for the active Grails application.
     *
     * @param grailsApplication active Grails application
     * @param pluginManager active Grails plugin manager
     */
    public DefaultGrailsRuntime(
        final GrailsApplication grailsApplication,
        final GrailsPluginManager pluginManager
    ) {
        this(grailsApplication, pluginManager, Set.of());
    }

    /**
     * Creates a runtime bridge with transaction-owned resource outputs eligible for uncached reads.
     *
     * @param grailsApplication active Grails application
     * @param pluginManager active Grails plugin manager
     * @param publishedResourceRoots resource roots written by the reload transaction
     */
    public DefaultGrailsRuntime(
        final GrailsApplication grailsApplication,
        final GrailsPluginManager pluginManager,
        final Set<Path> publishedResourceRoots
    ) {
        final GrailsApplication application = Objects.requireNonNull(grailsApplication, "grailsApplication");
        final GrailsPluginManager manager = Objects.requireNonNull(pluginManager, "pluginManager");
        this.grailsApplication = () -> application;
        this.pluginManager = () -> manager;
        this.publishedResourceRoots = normalizedRoots(publishedResourceRoots);
    }

    /**
     * Creates a runtime bridge whose suppliers follow replacement application contexts.
     *
     * @param grailsApplication supplies the active Grails application
     * @param pluginManager supplies the active Grails plugin manager
     */
    public DefaultGrailsRuntime(
        final Supplier<? extends GrailsApplication> grailsApplication,
        final Supplier<? extends GrailsPluginManager> pluginManager
    ) {
        this(grailsApplication, pluginManager, Set.of());
    }

    /**
     * Creates a replacement-aware runtime bridge with transaction-owned resource outputs.
     *
     * @param grailsApplication supplies the active Grails application
     * @param pluginManager supplies the active Grails plugin manager
     * @param publishedResourceRoots resource roots written by the reload transaction
     */
    public DefaultGrailsRuntime(
        final Supplier<? extends GrailsApplication> grailsApplication,
        final Supplier<? extends GrailsPluginManager> pluginManager,
        final Set<Path> publishedResourceRoots
    ) {
        this.grailsApplication = Objects.requireNonNull(grailsApplication, "grailsApplication");
        this.pluginManager = Objects.requireNonNull(pluginManager, "pluginManager");
        this.publishedResourceRoots = normalizedRoots(publishedResourceRoots);
    }

    private DefaultGrailsRuntime(
        final Object grailsApplication,
        final Object pluginManager,
        final Set<Path> publishedResourceRoots
    ) {
        final Object application = Objects.requireNonNull(grailsApplication, "grailsApplication");
        final Object manager = Objects.requireNonNull(pluginManager, "pluginManager");
        this.grailsApplication = () -> application;
        this.pluginManager = () -> manager;
        this.publishedResourceRoots = normalizedRoots(publishedResourceRoots);
    }

    static DefaultGrailsRuntime forTesting(final Object grailsApplication, final Object pluginManager) {
        return new DefaultGrailsRuntime(grailsApplication, pluginManager, Set.of());
    }

    static DefaultGrailsRuntime forTesting(
        final Object grailsApplication,
        final Object pluginManager,
        final Set<Path> publishedResourceRoots
    ) {
        return new DefaultGrailsRuntime(grailsApplication, pluginManager, publishedResourceRoots);
    }

    @Override
    public GrailsOperationResult informOfClassChange(final Class<?> changed) {
        return informOfClassChange(changed, plugin -> { });
    }

    @Override
    public GrailsOperationResult informOfClassChange(final Class<?> changed, final Consumer<GrailsPlugin> delivered) {
        return safely("notify Grails plugins of a class change", () -> {
            final GrailsApplication application = (GrailsApplication) active(grailsApplication, "grailsApplication");
            final GrailsPluginManager manager = (GrailsPluginManager) active(pluginManager, "pluginManager");
            final List<GrailsPlugin> recipients = classChangeRecipients(application, manager, Objects.requireNonNull(changed, "changed"));
            manager.informOfClassChange(changed);
            recipients.forEach(delivered);
            return recipients.size();
        });
    }

    @Override
    public Optional<GrailsRuntime.ControllerMetadata> controllerMetadata(final Class<?> controllerClass) {
        try {
            final GrailsApplication application = (GrailsApplication) active(grailsApplication, "grailsApplication");
            final GrailsClass[] artefacts = application.getArtefacts(ControllerArtefactHandler.TYPE);
            if (artefacts == null) {
                return Optional.empty();
            }
            for (final GrailsClass artefact : artefacts) {
                if (artefact != null && artefact.getClazz() == controllerClass
                    && artefact instanceof GrailsControllerClass controller) {
                    return Optional.of(new GrailsRuntime.ControllerMetadata(
                        controller.getDefaultAction(), controller.getNamespace()));
                }
            }
            return Optional.empty();
        } catch (final RuntimeException | LinkageError exception) {
            LOGGER.log(System.Logger.Level.WARNING,
                "Unable to read cached Grails controller metadata; class notification will not be skipped.",
                exception);
            return Optional.empty();
        }
    }

    @Override
    public Optional<BeanDefinitionRegistry> beanDefinitionRegistry() {
        try {
            final Object application = active(grailsApplication, "grailsApplication");
            final Object context = invoke(application, "getMainContext");
            if (!(context instanceof ConfigurableApplicationContext configurable)) {
                return Optional.empty();
            }
            final Object factory = configurable.getBeanFactory();
            if (factory instanceof BeanDefinitionRegistry registry) {
                return Optional.of(registry);
            }
            return Optional.empty();
        } catch (final ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return Optional.empty();
        }
    }

    private static List<GrailsPlugin> classChangeRecipients(
        final GrailsApplication application, final GrailsPluginManager manager, final Class<?> changed
    ) {
        final ArtefactHandler handler = application.getArtefactType(changed);
        if (handler == null || handler.getPluginName() == null) {
            return List.of();
        }
        final String[] profiles = application.getMainContext().getEnvironment().getActiveProfiles();
        final GrailsPlugin owner = manager.getGrailsPlugin(handler.getPluginName());
        if (owner != null) {
            // notifyOfEvent informs enabled observers; record them so the bridge does not notify twice.
            return owner.isEnabled(profiles) ? notifiedIdentities(manager, owner, profiles) : List.of();
        }
        final List<GrailsPlugin> recipients = new ArrayList<>();
        final String classPath = changed.getName().replace('.', File.separatorChar);
        for (final GrailsPlugin plugin : manager.getAllPlugins()) {
            if (!watchesClass(plugin, classPath)) {
                continue;
            }
            addNotifiedIdentities(recipients, manager, plugin, profiles, plugin.isEnabled(profiles));
        }
        return recipients;
    }

    private static List<GrailsPlugin> notifiedIdentities(
        final GrailsPluginManager manager, final GrailsPlugin plugin, final String[] profiles
    ) {
        final List<GrailsPlugin> recipients = new ArrayList<>();
        addNotifiedIdentities(recipients, manager, plugin, profiles, true);
        return List.copyOf(recipients);
    }

    private static void addNotifiedIdentities(
        final List<GrailsPlugin> recipients,
        final GrailsPluginManager manager,
        final GrailsPlugin plugin,
        final String[] profiles,
        final boolean notifyObservers
    ) {
        addIdentity(recipients, plugin);
        if (!notifyObservers) {
            return;
        }
        final Collection<?> observers = manager.getPluginObservers(plugin);
        if (observers == null) {
            return;
        }
        for (final Object observer : observers) {
            if (observer instanceof final GrailsPlugin observing && observing.isEnabled(profiles)) {
                addIdentity(recipients, observing);
            }
        }
    }

    private static void addIdentity(final List<GrailsPlugin> recipients, final GrailsPlugin plugin) {
        for (final GrailsPlugin existing : recipients) {
            if (existing == plugin) {
                return;
            }
        }
        recipients.add(plugin);
    }

    private static boolean watchesClass(final GrailsPlugin plugin, final String classPath) {
        final List<WatchPattern> patterns = plugin.getWatchedResourcePatterns();
        if (patterns == null) {
            return false;
        }
        for (final WatchPattern pattern : patterns) {
            final File directory = pattern.getDirectory();
            final String extension = pattern.getExtension();
            if (directory != null && extension != null
                && (watchedClassExists(directory, classPath + ".groovy", extension)
                    || watchedClassExists(directory, classPath + ".java", extension))) {
                return true;
            }
        }
        return false;
    }

    private static boolean watchedClassExists(final File directory, final String classFile, final String extension) {
        final File file = new File(directory, classFile);
        return file.exists() && file.getName().endsWith(extension);
    }

    @Override
    public GrailsOperationResult refreshApplication() {
        return safely("refresh Grails application artefacts", () -> {
            invoke(active(grailsApplication, "grailsApplication"), "refresh");
            return 1;
        });
    }

    @Override
    public GrailsOperationResult republishUrlMappings() {
        return safely("republish Grails URL mappings", () -> {
            final Object context = mainContext();
            final ClassLoader loader = context.getClass().getClassLoader();
            final Class<?> factoryType = Class.forName(
                "org.grails.web.mapping.UrlMappingsHolderFactoryBean", true, loader);
            final Object factory = factoryType.getDeclaredConstructor().newInstance();
            invoke(factory, "setApplicationContext", context);
            invoke(factory, "afterPropertiesSet");
            final Object holder = invoke(factory, "getObject");
            final Object targetSource = getBean(context, "urlMappingsTargetSource");
            invoke(targetSource, "swap", holder);
            clearOptionalBean(context, "grailsLinkGenerator", "clearCache");
            return 1;
        });
    }

    @Override
    public GrailsOperationResult evictTemplateCaches() {
        return GrailsOperationResult.combine(List.of(
            safely("clear GSP page cache", () -> clearBean(TEMPLATE_ENGINE, "clearPageCache")),
            safely("clear GSP template renderer cache", () -> clearBean(TEMPLATE_RENDERER, "clearCache")),
            safely("clear GSP view resolver cache", () -> clearBean(PAGE_VIEW_RESOLVER, "clearCache"))));
    }

    @Override
    public GrailsOperationResult evictMessageSourceCache() {
        return safely("clear Grails message source cache", () -> {
            final Object context = mainContext();
            final Object present = invoke(context, "containsBean", "messageSource");
            if (!(present instanceof Boolean containsBean) || !containsBean) {
                return 0;
            }
            SpringMessageSourceCacheEvictor.clear(getBean(context, "messageSource"));
            return 1;
        });
    }

    /** Returns whether an attached reload runtime requested uncached message reads. */
    public static boolean liveMessageRereadRequested() {
        return LIVE_MESSAGE_REREAD.get();
    }

    /** Enables uncached message reads on the active context and records the successful request. */
    public GrailsOperationResult enableLiveMessageReread() {
        final GrailsOperationResult result = safely("enable live message re-read", () -> {
            final Object context = mainContext();
            final Object present = invoke(context, "containsBean", "messageSource");
            if (!(present instanceof Boolean containsBean) || !containsBean) {
                return 0;
            }
            final Object messageSource = getBean(context, "messageSource");
            if (!readsOnlyFromPublishedOutput(messageSource)) {
                return 0;
            }
            setCacheMillis(messageSource, 0L);
            SpringMessageSourceCacheEvictor.clear(messageSource);
            return 1;
        });
        if (result.successful() && result.completedCount() > 0) {
            LIVE_MESSAGE_REREAD.set(true);
        }
        return result;
    }

    static void resetLiveMessageRereadForTests() {
        LIVE_MESSAGE_REREAD.set(false);
    }

    @Override
    public GrailsOperationResult removeMetaClass(final Class<?> type) {
        return safely("remove Groovy MetaClass", () -> {
            GroovySystem.getMetaClassRegistry().removeMetaClass(Objects.requireNonNull(type, "type"));
            return 1;
        });
    }

    private Object mainContext() throws ReflectiveOperationException {
        final Object context = invoke(active(grailsApplication, "grailsApplication"), "getMainContext");
        if (context == null) {
            throw new IllegalStateException("Grails application has no initialized main context");
        }
        return context;
    }

    private int clearBean(final String beanName, final String methodName) throws ReflectiveOperationException {
        return clearOptionalBean(mainContext(), beanName, methodName) ? 1 : 0;
    }

    private static boolean clearOptionalBean(
        final Object context,
        final String beanName,
        final String methodName
    ) throws ReflectiveOperationException {
        final Object present = invoke(context, "containsBean", beanName);
        if (!(present instanceof Boolean containsBean) || !containsBean) {
            return false;
        }
        final Object bean = getBean(context, beanName);
        invoke(bean, methodName);
        return true;
    }

    private static Object getBean(final Object context, final String beanName) throws ReflectiveOperationException {
        return invoke(context, "getBean", beanName);
    }

    private static void setCacheMillis(final Object messageSource, final long cacheMillis)
        throws ReflectiveOperationException {
        final Method method = messageSource.getClass().getMethod("setCacheMillis", long.class);
        method.invoke(messageSource, cacheMillis);
    }

    private boolean readsOnlyFromPublishedOutput(final Object messageSource) throws ReflectiveOperationException {
        if (publishedResourceRoots.isEmpty()) {
            return false;
        }
        final Object configured = invoke(messageSource, "getBasenameSet");
        if (!(configured instanceof Iterable<?> basenames)) {
            return false;
        }
        boolean found = false;
        for (final Object basename : basenames) {
            if (!(basename instanceof String value)) {
                return false;
            }
            final URI uri = URI.create(value);
            if (!"file".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            final Path path = Path.of(uri).toAbsolutePath().normalize();
            if (publishedResourceRoots.stream().noneMatch(path::startsWith)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static Set<Path> normalizedRoots(final Set<Path> roots) {
        return Objects.requireNonNull(roots, "publishedResourceRoots").stream()
            .map(root -> Objects.requireNonNull(root, "publishedResourceRoots must not contain null"))
            .map(Path::toAbsolutePath)
            .map(Path::normalize)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static Object invoke(final Object target, final String methodName, final Object... arguments)
        throws ReflectiveOperationException {
        final Method method = Arrays.stream(target.getClass().getMethods())
            .filter(candidate -> candidate.getName().equals(methodName))
            .filter(candidate -> compatible(candidate.getParameterTypes(), arguments))
            .findFirst()
            .orElseThrow(() -> new NoSuchMethodException(
                target.getClass().getName() + '.' + methodName + " with " + arguments.length + " argument(s)"));
        try {
            return method.invoke(target, arguments);
        } catch (final InvocationTargetException exception) {
            final Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw exception;
        }
    }

    private static boolean compatible(final Class<?>[] parameterTypes, final Object[] arguments) {
        if (parameterTypes.length != arguments.length) {
            return false;
        }
        for (int index = 0; index < parameterTypes.length; index++) {
            if (arguments[index] != null && !parameterTypes[index].isInstance(arguments[index])) {
                return false;
            }
        }
        return true;
    }

    private static Object active(final Supplier<?> supplier, final String name) {
        return Objects.requireNonNull(supplier.get(), name + " supplier returned null");
    }

    private static GrailsOperationResult safely(final String operation, final ThrowingOperation work) {
        try {
            return GrailsOperationResult.completed(work.run());
        } catch (final ReflectiveOperationException | RuntimeException | LinkageError exception) {
            LOGGER.log(System.Logger.Level.WARNING,
                "Unable to " + operation + "; continuing the Grails reload sequence.", exception);
            final String message = exception.getMessage();
            return GrailsOperationResult.failed(operation + (message == null || message.isBlank()
                ? "" : ": " + message));
        }
    }

    @FunctionalInterface
    private interface ThrowingOperation {
        int run() throws ReflectiveOperationException;
    }
}
