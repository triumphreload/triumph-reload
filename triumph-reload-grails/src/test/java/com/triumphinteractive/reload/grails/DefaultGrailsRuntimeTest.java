package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import grails.core.ArtefactHandler;
import grails.core.GrailsApplication;
import grails.plugins.GrailsPlugin;
import grails.plugins.GrailsPluginManager;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.grails.plugins.support.WatchPattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.core.env.Environment;

class DefaultGrailsRuntimeTest {
    @BeforeEach
    void resetLiveMessageReread() {
        DefaultGrailsRuntime.resetLiveMessageRereadForTests();
    }

    @Test
    void clearsTheActualMessageSourceCache() {
        final ClearableMessageSource messageSource = new ClearableMessageSource();
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new MessageApplication(new MessageContext(messageSource)), new Object());

        final GrailsOperationResult result = runtime.evictMessageSourceCache();

        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals(1, result.completedCount());
        assertEquals(1, messageSource.clearCount);
    }

    @Test
    void clearsLocaleRootFromTheActualGrailsMessageSource(@TempDir final Path directory) throws IOException {
        final Path messages = directory.resolve("messages.properties");
        Files.writeString(messages, "message=old");
        final ReloadableResourceBundleMessageSource messageSource = new ReloadableResourceBundleMessageSource();
        messageSource.setBasename(directory.resolve("messages").toUri().toString());
        assertEquals("old", messageSource.getMessage("message", null, Locale.ROOT));
        Files.writeString(messages, "message=new");
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new MessageApplication(new MessageContext(messageSource)), new Object());

        final GrailsOperationResult result = runtime.evictMessageSourceCache();

        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals("new", messageSource.getMessage("message", null, Locale.ROOT));
    }

    @Test
    void liveMessageRereadSeesLaterEditsWithoutAnotherClear(@TempDir final Path directory) throws IOException {
        final Path messages = directory.resolve("messages.properties");
        writeAt(messages, "message=old", 1_000L);
        final ReloadableResourceBundleMessageSource messageSource = new ReloadableResourceBundleMessageSource();
        messageSource.setBasename(directory.resolve("messages").toUri().toString());
        messageSource.setCacheMillis(-1);
        assertEquals("old", messageSource.getMessage("message", null, Locale.ROOT));
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new MessageApplication(new MessageContext(messageSource)), new Object(), Set.of(directory));

        assertFalse(DefaultGrailsRuntime.liveMessageRereadRequested());
        final GrailsOperationResult enabled = runtime.enableLiveMessageReread();

        assertTrue(enabled.successful(), () -> String.join("; ", enabled.failures()));
        assertTrue(DefaultGrailsRuntime.liveMessageRereadRequested());
        assertEquals(1, enabled.completedCount());
        writeAt(messages, "message=new", 3_000L);
        assertEquals("new", messageSource.getMessage("message", null, Locale.ROOT));
        writeAt(messages, "message=newer", 5_000L);
        assertEquals("newer", messageSource.getMessage("message", null, Locale.ROOT));
    }

    @Test
    void refusesUncachedReadsFromEditableSourceDirectories(@TempDir final Path directory) throws IOException {
        final Path editable = Files.createDirectories(directory.resolve("grails-app/i18n"));
        final Path published = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path messages = editable.resolve("messages.properties");
        writeAt(messages, "message=old", 1_000L);
        final ReloadableResourceBundleMessageSource messageSource = new ReloadableResourceBundleMessageSource();
        messageSource.setBasename(editable.resolve("messages").toUri().toString());
        messageSource.setCacheMillis(-1);
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new MessageApplication(new MessageContext(messageSource)), new Object(), Set.of(published));

        final GrailsOperationResult result = runtime.enableLiveMessageReread();

        assertTrue(result.successful());
        assertEquals(0, result.completedCount());
        assertFalse(DefaultGrailsRuntime.liveMessageRereadRequested());
        assertEquals("old", messageSource.getMessage("message", null, Locale.ROOT));
        writeAt(messages, "message=unpublished", 3_000L);
        assertEquals("old", messageSource.getMessage("message", null, Locale.ROOT));
    }

    @Test
    void failedEnableDoesNotDisableProductionMessageCaching() {
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(new Object(), new Object());

        final GrailsOperationResult result = runtime.enableLiveMessageReread();

        assertFalse(result.successful());
        assertFalse(DefaultGrailsRuntime.liveMessageRereadRequested());
    }

    @Test
    void strandsAnInFlightCustomLocaleLoadInTheReplacedCache(@TempDir final Path directory) throws Exception {
        final Path messages = directory.resolve("messages.properties");
        Files.writeString(messages, "message=old");
        final Locale customLocale = Locale.forLanguageTag("zz-ZZ");
        final BlockingMessageSource messageSource = new BlockingMessageSource(customLocale);
        messageSource.setBasename(directory.resolve("messages").toUri().toString());
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new MessageApplication(new MessageContext(messageSource)), new Object());
        final AtomicReference<String> inFlightValue = new AtomicReference<>();
        final AtomicReference<Throwable> inFlightFailure = new AtomicReference<>();
        final Thread inFlight = Thread.ofPlatform().start(() -> {
            try {
                inFlightValue.set(messageSource.getMessage("message", null, customLocale));
            } catch (final Throwable failure) {
                inFlightFailure.set(failure);
            }
        });
        assertTrue(messageSource.collected.await(10, TimeUnit.SECONDS));

        Files.writeString(messages, "message=new");
        final GrailsOperationResult result = runtime.evictMessageSourceCache();
        messageSource.release.countDown();
        inFlight.join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(inFlight.isAlive());
        assertEquals(null, inFlightFailure.get());
        assertEquals("old", inFlightValue.get());
        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals("new", messageSource.getMessage("message", null, customLocale));
    }

    @Test
    void evictTemplateCachesClearsPageCachesWithoutDroppingTagLibraryLookup() {
        final CountingCache pages = new CountingCache();
        final CountingCache renderer = new CountingCache();
        final CountingCache views = new CountingCache();
        final CountingLookup lookup = new CountingLookup();
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new MessageApplication(new TemplateContext(pages, renderer, views, lookup)), new Object());

        final GrailsOperationResult result = runtime.evictTemplateCaches();

        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals(3, result.completedCount());
        assertEquals(1, pages.clearPageCacheCount);
        assertEquals(1, renderer.clearCacheCount);
        assertEquals(1, views.clearCacheCount);
        assertEquals(0, lookup.clearCount);
    }

    @Test
    void deliversEnabledObserversNotifiedThroughInformObservers() {
        final GrailsPlugin owner = plugin("controllers", true, List.of());
        final GrailsPlugin enabledObserver = plugin("logging", true, List.of());
        final GrailsPlugin disabledObserver = plugin("metrics", false, List.of());
        final List<GrailsPlugin> delivered = new ArrayList<>();
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            artefactApplication("controllers"),
            observingManager(owner, List.of(owner, enabledObserver, disabledObserver)));

        final GrailsOperationResult result = runtime.informOfClassChange(String.class, delivered::add);

        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals(List.of(owner, enabledObserver), delivered);
        assertEquals(2, result.completedCount());
    }

    @Test
    void deliversEnabledObserversOfWatchedPluginsWhenTheOwnerIsMissing(@TempDir final Path directory) throws IOException {
        final Path classFile = directory.resolve(String.class.getName().replace('.', File.separatorChar) + ".groovy");
        Files.createDirectories(classFile.getParent());
        Files.writeString(classFile, "class String {}");
        final WatchPattern pattern = new WatchPattern();
        pattern.setDirectory(directory.toFile());
        pattern.setExtension("groovy");
        final GrailsPlugin watcher = plugin("custom", true, List.of(pattern));
        final GrailsPlugin enabledObserver = plugin("logging", true, List.of());
        final GrailsPlugin disabledObserver = plugin("metrics", false, List.of());
        final List<GrailsPlugin> delivered = new ArrayList<>();
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            artefactApplication("missing"),
            watchingManager(watcher, List.of(enabledObserver, disabledObserver)));

        final GrailsOperationResult result = runtime.informOfClassChange(String.class, delivered::add);

        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals(List.of(watcher, enabledObserver), delivered);
        assertEquals(2, result.completedCount());
    }

    @Test
    void doesNotDeliverObserversWhenTheOwningPluginIsDisabled() {
        final GrailsPlugin owner = plugin("controllers", false, List.of());
        final GrailsPlugin observer = plugin("logging", true, List.of());
        final List<GrailsPlugin> delivered = new ArrayList<>();
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            artefactApplication("controllers"),
            observingManager(owner, List.of(observer)));

        final GrailsOperationResult result = runtime.informOfClassChange(String.class, delivered::add);

        assertTrue(result.successful(), () -> String.join("; ", result.failures()));
        assertEquals(List.of(), delivered);
        assertEquals(0, result.completedCount());
    }

    @Test
    void safelyDegradesWhenRuntimeApisAreAbsent() {
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(new Object(), new Object());

        assertFalse(assertDoesNotThrow(() -> runtime.informOfClassChange(DefaultGrailsRuntimeTest.class)).successful());
        assertFalse(assertDoesNotThrow(runtime::refreshApplication).successful());
        assertFalse(assertDoesNotThrow(runtime::republishUrlMappings).successful());
        assertFalse(assertDoesNotThrow(runtime::evictTemplateCaches).successful());
        assertFalse(assertDoesNotThrow(runtime::evictMessageSourceCache).successful());
    }

    @Test
    void safelyDegradesWhenRuntimeApisFail() {
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new FailingApplication(), new FailingPluginManager());

        assertFalse(assertDoesNotThrow(() -> runtime.informOfClassChange(DefaultGrailsRuntimeTest.class)).successful());
        assertFalse(assertDoesNotThrow(runtime::refreshApplication).successful());
        assertFalse(assertDoesNotThrow(runtime::republishUrlMappings).successful());
        assertFalse(assertDoesNotThrow(runtime::evictTemplateCaches).successful());
        assertFalse(assertDoesNotThrow(runtime::evictMessageSourceCache).successful());
        assertDoesNotThrow(() -> runtime.removeMetaClass(DefaultGrailsRuntimeTest.class));
    }

    public static final class FailingApplication {
        public void refresh() {
            throw new IllegalStateException("refresh unavailable");
        }

        public Object getMainContext() {
            throw new IllegalStateException("context unavailable");
        }
    }

    public static final class FailingPluginManager {
        public void informOfClassChange(final Class<?> changed) {
            throw new IllegalStateException("plugin API unavailable for " + changed.getName());
        }
    }

    public record MessageApplication(Object mainContext) {
        public Object getMainContext() {
            return mainContext;
        }
    }

    public record MessageContext(Object messageSource) {
        public boolean containsBean(final String beanName) {
            return "messageSource".equals(beanName);
        }

        public Object getBean(final String beanName) {
            return messageSource;
        }
    }

    public record TemplateContext(
        CountingCache groovyPagesTemplateEngine,
        CountingCache groovyPagesTemplateRenderer,
        CountingCache groovyPageViewResolver,
        CountingLookup gspTagLibraryLookup
    ) {
        public boolean containsBean(final String beanName) {
            return "groovyPagesTemplateEngine".equals(beanName)
                || "groovyPagesTemplateRenderer".equals(beanName)
                || "groovyPageViewResolver".equals(beanName)
                || "gspTagLibraryLookup".equals(beanName);
        }

        public Object getBean(final String beanName) {
            return switch (beanName) {
                case "groovyPagesTemplateEngine" -> groovyPagesTemplateEngine;
                case "groovyPagesTemplateRenderer" -> groovyPagesTemplateRenderer;
                case "groovyPageViewResolver" -> groovyPageViewResolver;
                case "gspTagLibraryLookup" -> gspTagLibraryLookup;
                default -> throw new IllegalArgumentException(beanName);
            };
        }
    }

    public static final class CountingCache {
        private int clearPageCacheCount;
        private int clearCacheCount;

        public void clearPageCache() {
            clearPageCacheCount++;
        }

        public void clearCache() {
            clearCacheCount++;
        }
    }

    public static final class CountingLookup {
        private int clearCount;

        public void clear() {
            clearCount++;
        }
    }

    public static final class ClearableMessageSource {
        private int clearCount;

        public void clearCache() {
            clearCount++;
        }
    }

    static final class BlockingMessageSource extends ReloadableResourceBundleMessageSource {
        private final Locale blockedLocale;
        private final CountDownLatch collected = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        BlockingMessageSource(final Locale blockedLocale) {
            this.blockedLocale = blockedLocale;
        }

        @Override
        protected List<PropertiesHolder> collectPropertiesToMerge(final Locale locale) {
            final List<PropertiesHolder> holders = super.collectPropertiesToMerge(locale);
            if (blockedLocale.equals(locale) && collected.getCount() > 0) {
                collected.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to finish the in-flight locale load");
                    }
                } catch (final InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }
            return holders;
        }
    }

    private static void writeAt(final Path path, final String contents, final long timestampMillis)
        throws IOException {
        Files.writeString(path, contents);
        Files.setLastModifiedTime(path, FileTime.fromMillis(timestampMillis));
    }

    private static Object artefactApplication(final String pluginName) {
        final Object environment = proxy(Environment.class, (proxy, method, args) ->
            "getActiveProfiles".equals(method.getName()) ? new String[] {"development"} : defaultValue(method.getReturnType()));
        final Object context = proxy(ApplicationContext.class, (proxy, method, args) ->
            "getEnvironment".equals(method.getName()) ? environment : defaultValue(method.getReturnType()));
        final Object handler = proxy(ArtefactHandler.class, (proxy, method, args) ->
            "getPluginName".equals(method.getName()) ? pluginName : defaultValue(method.getReturnType()));
        return proxy(GrailsApplication.class, (proxy, method, args) -> switch (method.getName()) {
            case "getArtefactType" -> handler;
            case "getMainContext" -> context;
            default -> defaultValue(method.getReturnType());
        });
    }

    private static GrailsPluginManager observingManager(final GrailsPlugin owner, final Collection<GrailsPlugin> observers) {
        return (GrailsPluginManager) proxy(GrailsPluginManager.class, (proxy, method, args) -> switch (method.getName()) {
            case "getGrailsPlugin" -> args != null && args.length == 1 ? owner : null;
            case "getPluginObservers" -> observers;
            case "informOfClassChange" -> null;
            default -> defaultValue(method.getReturnType());
        });
    }

    private static GrailsPluginManager watchingManager(final GrailsPlugin watcher, final Collection<GrailsPlugin> observers) {
        return (GrailsPluginManager) proxy(GrailsPluginManager.class, (proxy, method, args) -> switch (method.getName()) {
            case "getGrailsPlugin" -> null;
            case "getAllPlugins" -> new GrailsPlugin[] {watcher};
            case "getPluginObservers" -> observers;
            case "informOfClassChange" -> null;
            default -> defaultValue(method.getReturnType());
        });
    }

    private static GrailsPlugin plugin(final String name, final boolean enabled, final List<WatchPattern> patterns) {
        return (GrailsPlugin) proxy(GrailsPlugin.class, (proxy, method, args) -> switch (method.getName()) {
            case "getName" -> name;
            case "isEnabled" -> args != null && args.length == 1 && enabled;
            case "getWatchedResourcePatterns" -> patterns;
            case "toString" -> name;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> args != null && args.length == 1 && proxy == args[0];
            default -> defaultValue(method.getReturnType());
        });
    }

    private static Object proxy(final Class<?> type, final ProxyCall call) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, call::invoke);
    }

    @FunctionalInterface
    private interface ProxyCall {
        Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) throws Throwable;
    }

    private static Object defaultValue(final Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class || type == short.class || type == byte.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == double.class) {
            return 0D;
        }
        return '\0';
    }
}
