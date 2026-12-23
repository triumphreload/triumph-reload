package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.HierarchicalMessageSource;
import org.springframework.context.MessageSource;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.context.support.DelegatingMessageSource;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.context.support.ResourceBundleMessageSource;
import com.triumphinteractive.reload.core.FatalErrors;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.PublishedContent;
import com.triumphinteractive.reload.engine.ResourceEvictionHandler;
import com.triumphinteractive.reload.engine.SpringMessageSourceCacheEvictor;

/**
 * Publishes loose resources and evicts exposed Spring message and template caches.
 */
public final class SpringResourceEvictionHandler implements ResourceEvictionHandler {
    private static final Object RESOURCE_PUBLICATION_MONITOR = new Object();
    private static final String NO_MESSAGE_SOURCE = "No ReloadableResourceBundleMessageSource or "
        + "ResourceBundleMessageSource cache is exposed by the active Spring context.";
    private final Supplier<ConfigurableApplicationContext> contextSupplier;
    private final SpringResourceOutputPublisher resourceOutputPublisher;
    private SpringResourceOutputPublisher.InputSnapshot classifiedInputs;
    private List<Path> classifiedResources = List.of();

    /**
     * Creates a handler that publishes watched source resources into runtime output before eviction.
     *
     * @param contextSupplier non-null supplier of the active application context
     * @param sourceRoots source roots containing watched resources
     * @param outputDirectory runtime resource output directory
     */
    public SpringResourceEvictionHandler(
        final Supplier<ConfigurableApplicationContext> contextSupplier,
        final List<Path> sourceRoots,
        final Path outputDirectory
    ) {
        this.contextSupplier = Objects.requireNonNull(contextSupplier, "contextSupplier");
        this.resourceOutputPublisher = new SpringResourceOutputPublisher(sourceRoots, outputDirectory);
    }

    SpringResourceEvictionHandler(
        final Supplier<ConfigurableApplicationContext> contextSupplier,
        final SpringResourceOutputPublisher resourceOutputPublisher
    ) {
        this.contextSupplier = Objects.requireNonNull(contextSupplier, "contextSupplier");
        this.resourceOutputPublisher = Objects.requireNonNull(resourceOutputPublisher, "resourceOutputPublisher");
    }

    @Override
    public List<Path> resourcesThatDoNotRequireContextRebuild(final List<Path> changedResources) {
        synchronized (RESOURCE_PUBLICATION_MONITOR) {
            classifiedInputs = null;
            classifiedResources = List.copyOf(Objects.requireNonNull(changedResources, "changedResources"));
            try {
                final ConfigurableApplicationContext context = contextSupplier.get();
                if (context == null
                    || !(context.getEnvironment() instanceof org.springframework.core.env.ConfigurableEnvironment environment)) {
                    return List.of();
                }
                final SpringResourceOutputPublisher.InputSnapshot inputs = resourceOutputPublisher.newInputs();
                for (final Path resource : classifiedResources) {
                    inputs.read(resource);
                }
                final List<Path> relaxed = LoggingConfigurationReloader.relaxable(
                    classifiedResources,
                    resourceOutputPublisher,
                    environment,
                    context.getClassLoader(), inputs);
                if (!relaxed.isEmpty()) {
                    classifiedInputs = inputs;
                }
                return relaxed;
            } catch (final IOException | RuntimeException failure) {
                return List.of();
            }
        }
    }

    @Override
    public void discardClassification() {
        synchronized (RESOURCE_PUBLICATION_MONITOR) {
            classifiedInputs = null;
            classifiedResources = List.of();
        }
    }

    /**
     * Clears exposed {@link ReloadableResourceBundleMessageSource} and {@link ResourceBundleMessageSource}
     * caches and optional template caches.
     *
     * @param changedResources immutable, non-null resource paths in the reload batch
     * @return a non-null result with the number of cleared caches
     */
    @Override
    public EvictionOutcome evict(final List<Path> changedResources) {
        return evict(changedResources, content -> { });
    }

    /**
     * Clears the same caches as {@link #evict(List)} and reports the published bytes and deletions.
     *
     * @param changedResources immutable, non-null resource paths in the reload batch
     * @param published receives what a successful eviction wrote to the runtime output
     * @return a non-null result with the number of cleared caches
     */
    @Override
    public EvictionOutcome evict(final List<Path> changedResources, final Consumer<PublishedContent> published) {
        Objects.requireNonNull(published, "published");
        final List<Path> resources = List.copyOf(Objects.requireNonNull(changedResources, "changedResources"));
        final long startedAt = System.nanoTime();
        synchronized (RESOURCE_PUBLICATION_MONITOR) {
            final ConfigurableApplicationContext context;
            final List<GenerationResourceCache> resourceCaches;
            try {
                context = Objects.requireNonNull(contextSupplier.get(), "contextSupplier returned null");
                resourceCaches = context.isActive() ? resourceChainCaches(context) : List.of();
            } catch (final RuntimeException failure) {
                discardClassification();
                return EvictionOutcome.failure(0, Duration.ofNanos(System.nanoTime() - startedAt), failure.getMessage());
            }
            resourceCaches.forEach(GenerationResourceCache::beginPublication);
            try {
                return publishAndEvict(resources, startedAt, context, resourceCaches, published);
            } finally {
                resourceCaches.forEach(GenerationResourceCache::endPublication);
            }
        }
    }

    private EvictionOutcome publishAndEvict(
        final List<Path> resources,
        final long startedAt,
        final ConfigurableApplicationContext context,
        final List<GenerationResourceCache> resourceCaches,
        final Consumer<PublishedContent> published
    ) {
        final LoggingConfigurationReloader.Session loggingSession;
        final SpringResourceOutputPublisher.InputSnapshot inputs = classifiedInputs != null
            && classifiedResources.equals(resources) ? classifiedInputs : resourceOutputPublisher.newInputs();
        discardClassification();
        try {
            for (final Path resource : resources) {
                inputs.read(resource);
            }
            inputs.verifyUnchanged();
            loggingSession = LoggingConfigurationReloader.prepare(
                resources, resourceOutputPublisher, context.getEnvironment(), context.getClassLoader(), inputs,
                context.containsBean("springBootLoggerGroups")
                    ? context.getBean("springBootLoggerGroups", org.springframework.boot.logging.LoggerGroups.class) : null);
        } catch (final LoggingConfigurationReloader.ReloadRejected rejected) {
            return EvictionOutcome.failure(0, Duration.ofNanos(System.nanoTime() - startedAt), rejected.getMessage());
        } catch (final IOException failure) {
            return EvictionOutcome.failure(0, Duration.ofNanos(System.nanoTime() - startedAt), failure.getMessage());
        }
        // Find every cache that must be cleared before publishing. A request may cache the new files right
        // away, so an unreachable cache cannot be handled afterward without serving mixed content.
        final List<Object> messageSources;
        final List<Object> clearedResources = new ArrayList<>(resourceCaches);
        try {
            if (resources.stream().anyMatch(SpringResourceEvictionHandler::isTemplate)) {
                clearedResources.addAll(TemplateCacheEvictor.targets(context.getBeanFactory()));
            }
            messageSources = resources.stream().anyMatch(SpringResourceEvictionHandler::isLocalizationResource)
                ? localizationSources(context)
                : messageSources(context).stream().filter(SpringMessageSourceCacheEvictor::canClear).toList();
        } catch (final RuntimeException failure) {
            return EvictionOutcome.failure(0, Duration.ofNanos(System.nanoTime() - startedAt),
                String.valueOf(failure.getMessage()));
        }
        final SpringResourceOutputPublisher.Publication publication;
        try {
            publication = resourceOutputPublisher.publish(resources, inputs);
        } catch (final IOException | RuntimeException | Error failure) {
            // The files are restored, but a request may have cached one that was published before the failure.
            final Throwable reconciliationFailure = reconcileCaches(messageSources, clearedResources);
            FatalErrors.rethrow(FatalErrors.combine(failure, reconciliationFailure));
            final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
            final boolean restoreFailed = failure instanceof SpringResourceOutputPublisher.PublicationFailure publicationFailure
                && publicationFailure.restoreFailed();
            final String detail = failure instanceof SpringResourceOutputPublisher.PublicationFailure publicationFailure
                ? publicationFailure.diagnosticMessage() : failure.getMessage();
            if (reconciliationFailure != null) {
                return EvictionOutcome.terminalFailure(0, duration, detail + "; cache reconciliation failed: "
                    + SpringResourceOutputPublisher.diagnosticMessage(reconciliationFailure));
            }
            return restoreFailed ? EvictionOutcome.terminalFailure(0, duration, detail)
                : EvictionOutcome.failure(0, duration, detail);
        }
        boolean loggingApplied = false;
        try {
            loggingSession.apply();
            loggingApplied = loggingSession.active();
        } catch (final RuntimeException | Error failure) {
            return rollbackAndReconcile(
                publication, loggingSession, messageSources, clearedResources, 0, startedAt, failure);
        }
        int clearedMessageCaches = 0;
        int clearedResourceCaches = 0;
        try {
            for (final Object resourceCache : clearedResources) {
                clearResourceCache(resourceCache);
                clearedResourceCaches++;
            }
            for (final Object messageSource : messageSources) {
                SpringMessageSourceCacheEvictor.clear(messageSource);
                clearedMessageCaches++;
            }
        } catch (final RuntimeException | Error failure) {
            return rollbackAndReconcile(
                publication, loggingSession, messageSources, clearedResources,
                clearedMessageCaches + clearedResourceCaches, startedAt, failure);
        }
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        int clearedCacheCount = clearedMessageCaches + clearedResourceCaches;
        if (loggingApplied) {
            clearedCacheCount++;
        }
        if (clearedCacheCount == 0) {
            if (resources.stream().allMatch(path -> isWebResource(path) || isTemplate(path))) {
                published.accept(publication.content());
                return EvictionOutcome.success(0, duration, "Published Spring web resources; no cache exposed.");
            }
            if (resources.stream().allMatch(path -> isWebResource(path) || isTemplate(path) || loggingSession.handles(path))) {
                published.accept(publication.content());
                return EvictionOutcome.success(0, duration,
                    "Published Spring resources and logging configuration; no level changed for the active profiles.");
            }
            final String noCacheFailure = NO_MESSAGE_SOURCE;
            try {
                publication.rollback();
            } catch (final IOException | RuntimeException failure) {
                failure.addSuppressed(new IllegalStateException(noCacheFailure));
                return EvictionOutcome.terminalFailure(
                    0,
                    Duration.ofNanos(System.nanoTime() - startedAt),
                    noCacheFailure + " Resource rollback failed: "
                        + SpringResourceOutputPublisher.diagnosticMessage(failure));
            }
            return EvictionOutcome.failure(0, duration, noCacheFailure);
        }
        final String detail = loggingApplied
            ? "Reconfigured logging. Cleared " + (clearedCacheCount - 1) + " Spring resource cache(s)."
            : "Cleared " + clearedCacheCount + " Spring resource cache(s).";
        published.accept(publication.content());
        return EvictionOutcome.success(clearedCacheCount, duration, detail);
    }

    private static List<Object> messageSources(final ConfigurableApplicationContext context) {
        final List<Object> sources = new ArrayList<>();
        sources.addAll(context.getBeansOfType(ReloadableResourceBundleMessageSource.class).values());
        sources.addAll(context.getBeansOfType(ResourceBundleMessageSource.class).values());
        return sources;
    }

    /**
     * Returns every message source that must be cleared for a localization edit.
     *
     * @throws IllegalStateException when a cache is missing or out of reach, so the edit must be rejected
     */
    private static List<Object> localizationSources(final ConfigurableApplicationContext context) {
        final java.util.Set<Object> sources = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        sources.addAll(messageSources(context));
        final String unsupported = addServingSources(context, sources);
        if (sources.isEmpty()) {
            throw new IllegalStateException(NO_MESSAGE_SOURCE);
        }
        if (unsupported != null) {
            throw new IllegalStateException("The application message source " + unsupported
                + " cannot be refreshed. Restart to apply messages.");
        }
        if (!sources.stream().allMatch(SpringMessageSourceCacheEvictor::canClear)) {
            throw new IllegalStateException(
                "The Spring message source caches are not accessible in this JVM. Restart to apply messages.");
        }
        // Keep the discovery order of the beans, then add parents that are not beans themselves.
        final List<Object> ordered = new ArrayList<>(messageSources(context));
        sources.stream().filter(source -> ordered.stream().noneMatch(known -> known == source)).forEach(ordered::add);
        return ordered;
    }

    /**
     * Follows the message source that serves the application, and its parents.
     *
     * <p>Another supported bean must not hide that this one cannot be refreshed.</p>
     *
     * @return the type name of the first message source of an unknown kind, or null
     */
    private static String addServingSources(final ApplicationContext context, final java.util.Set<Object> sources) {
        final String name = AbstractApplicationContext.MESSAGE_SOURCE_BEAN_NAME;
        if (!context.containsBean(name)) {
            return null;
        }
        final java.util.Set<Object> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        MessageSource source = context.getBean(name, MessageSource.class);
        while (source != null && visited.add(source)) {
            if (source instanceof ApplicationContext parent) {
                return parent == context ? null : addServingSources(parent, sources);
            }
            if (source instanceof ReloadableResourceBundleMessageSource || source instanceof ResourceBundleMessageSource) {
                sources.add(source);
            } else if (source.getClass() != DelegatingMessageSource.class) {
                return source.getClass().getName();
            }
            source = source instanceof HierarchicalMessageSource child ? child.getParentMessageSource() : null;
        }
        return null;
    }

    private static boolean isWebResource(final Path path) {
        final String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return List.of(".gsp", ".gson", ".html", ".htm", ".css", ".js", ".png", ".jpg", ".jpeg",
            ".gif", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".map")
            .stream().anyMatch(name::endsWith);
    }

    private static List<GenerationResourceCache> resourceChainCaches(
        final ConfigurableApplicationContext context
    ) {
        final java.util.Set<Object> handlers = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        final java.util.Set<GenerationResourceCache> caches =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        try {
            final ClassLoader loader = context.getClassLoader();
            final Class<?> handlerType;
            try {
                handlerType = Class.forName("org.springframework.web.servlet.resource.ResourceHttpRequestHandler", false, loader);
            } catch (final ClassNotFoundException absentMvc) {
                return List.of();
            }
            handlers.addAll(context.getBeansOfType(handlerType).values());
            for (final Object candidate : context.getBeansOfType(
                Class.forName("org.springframework.web.HttpRequestHandler", false, loader)).values()) {
                addResourceHandler(candidate, handlerType, loader, handlers);
            }
            for (final String type : List.of("org.springframework.web.servlet.resource.ResourceUrlProvider",
                "org.springframework.web.servlet.handler.AbstractUrlHandlerMapping")) {
                for (final Object bean : context.getBeansOfType(Class.forName(type, false, loader)).values()) {
                    final Map<?, ?> mappings = (Map<?, ?>) bean.getClass().getMethod("getHandlerMap").invoke(bean);
                    for (final Object candidate : mappings.values()) {
                        addResourceHandler(candidate, handlerType, loader, handlers);
                    }
                    if (type.endsWith("AbstractUrlHandlerMapping")) {
                        for (final String getter : List.of("getRootHandler", "getDefaultHandler")) {
                            final Object handler = bean.getClass().getMethod(getter).invoke(bean);
                            addResourceHandler(handler, handlerType, loader, handlers);
                        }
                    }
                }
            }
            final Class<?> resolverType = Class.forName(
                "org.springframework.web.servlet.resource.CachingResourceResolver", false, loader);
            final Class<?> transformerType = Class.forName(
                "org.springframework.web.servlet.resource.CachingResourceTransformer", false, loader);
            for (final Object handler : handlers) {
                for (final String getter : List.of("getResourceResolvers", "getResourceTransformers")) {
                    for (final Object component : (List<?>) handlerType.getMethod(getter).invoke(handler)) {
                        if (SpringResourceHandlerTargets.unwrap(component, loader) != component) {
                            throw new IllegalStateException("Cannot evict resources with a proxied Spring MVC resource component: "
                                + component.getClass().getName());
                        }
                        if (resolverType.isInstance(component) || transformerType.isInstance(component)) {
                            final Class<?> componentType = resolverType.isInstance(component) ? resolverType : transformerType;
                            if (component.getClass() != componentType) {
                                throw new IllegalStateException("Unsupported Spring MVC caching component: " + component.getClass().getName());
                            }
                            final org.springframework.cache.Cache original =
                                (org.springframework.cache.Cache) componentType.getMethod("getCache").invoke(component);
                            if (!(original instanceof GenerationResourceCache decorated)) {
                                throw new IllegalStateException("Spring MVC resource chain was not decorated at initialization; "
                                    + "resource eviction not applied. Enable triumph.reload.attach=auto before startup.");
                            }
                            caches.add(decorated);
                        }
                    }
                }
            }
            return List.copyOf(caches);
        } catch (final ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot discover Spring MVC resource-chain caches", failure);
        }
    }

    private static void addResourceHandler(final Object candidate, final Class<?> handlerType,
        final ClassLoader loader, final java.util.Set<Object> handlers) {
        final Object target = SpringResourceHandlerTargets.unwrap(candidate, loader);
        if (handlerType.isInstance(target)) {
            handlers.add(target);
        }
    }

    static boolean isLocalizationResource(final Path path) {
        final Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        final String name = fileName.toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".properties")) {
            return false;
        }
        if (name.startsWith("messages")) {
            return true;
        }
        final int start = projectRelativeSegmentStart(path);
        if (start < 0) {
            return false;
        }
        int index = 0;
        for (final Path part : path) {
            if (index >= start) {
                final String segment = part.toString().toLowerCase(Locale.ROOT);
                if (segment.equals("i18n") || segment.equals("messages")) {
                    return true;
                }
            }
            index++;
        }
        return false;
    }

    /** Ignores checkout ancestors, matching {@code ChangeClassifier}'s project-marker boundary. */
    private static int projectRelativeSegmentStart(final Path path) {
        if (path.getRoot() == null) {
            return 0;
        }
        int index = 0;
        int best = -1;
        String previous = null;
        for (final Path part : path) {
            final String segment = part.toString();
            if (previous != null && previous.equalsIgnoreCase("src")
                && (segment.equalsIgnoreCase("main") || segment.equalsIgnoreCase("test"))) {
                best = Math.max(best, index - 1);
            }
            if (segment.equalsIgnoreCase("grails-app")) {
                best = Math.max(best, index);
            }
            previous = segment;
            index++;
        }
        return best;
    }

    private static boolean isTemplate(final Path path) {
        final String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".html") || name.endsWith(".htm")
            || name.endsWith(".ftlh") || name.endsWith(".ftl")
            || name.endsWith(".mustache") || name.endsWith(".peb");
    }

    private static void clearResourceCache(final Object bean) {
        if (bean instanceof org.springframework.cache.Cache cache) {
            cache.clear();
            return;
        }
        TemplateCacheEvictor.clear(bean);
    }

    private static EvictionOutcome rollbackAndReconcile(
        final SpringResourceOutputPublisher.Publication publication,
        final LoggingConfigurationReloader.Session loggingSession,
        final List<Object> messageSources,
        final List<Object> clearedResources,
        final int clearedCacheCount,
        final long startedAt,
        final Throwable originalFailure
    ) {
        Throwable rollbackFailure = null;
        try {
            publication.rollback();
        } catch (final IOException | RuntimeException | Error failure) {
            rollbackFailure = failure;
        }
        if (rollbackFailure == null) {
            try {
                loggingSession.restore();
            } catch (final RuntimeException | Error failure) {
                rollbackFailure = failure;
            }
        }
        final Throwable reconciliationFailure = reconcileCaches(messageSources, clearedResources);
        for (final Throwable failure : new Throwable[] {originalFailure, rollbackFailure, reconciliationFailure}) {
            if (FatalErrors.isFatal(failure)) {
                for (final Throwable other : new Throwable[] {originalFailure, rollbackFailure, reconciliationFailure}) {
                    FatalErrors.combine(failure, other);
                }
                throw (Error) failure;
            }
        }
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        if (rollbackFailure != null || reconciliationFailure != null) {
            // A cache may throw the same exception again, which must not suppress itself.
            final Throwable terminalFailure = FatalErrors.combine(
                FatalErrors.combine(rollbackFailure, originalFailure), reconciliationFailure);
            return EvictionOutcome.terminalFailure(
                clearedCacheCount,
                duration,
                "Spring resource rollback or cache reconciliation failed: "
                    + SpringResourceOutputPublisher.diagnosticMessage(terminalFailure));
        }
            return EvictionOutcome.failure(
                clearedCacheCount,
                duration,
                "Spring resource cache eviction failed; output and caches were restored: "
                        + originalFailure.getMessage());
    }

    /** Clears every cache, even after one fails, and returns the combined failure or null. */
    private static Throwable reconcileCaches(final List<Object> messageSources, final List<Object> clearedResources) {
        Throwable combined = null;
        for (final Object messageSource : messageSources) {
            try {
                SpringMessageSourceCacheEvictor.clear(messageSource);
            } catch (final RuntimeException | Error failure) {
                combined = FatalErrors.combine(combined, failure);
            }
        }
        for (final Object resourceCache : clearedResources) {
            try {
                clearResourceCache(resourceCache);
            } catch (final RuntimeException | Error failure) {
                combined = FatalErrors.combine(combined, failure);
            }
        }
        return combined;
    }

}

