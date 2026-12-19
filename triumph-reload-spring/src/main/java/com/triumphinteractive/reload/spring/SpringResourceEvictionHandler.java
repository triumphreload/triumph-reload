package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Locale;
import java.util.function.Supplier;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.ResourceEvictionHandler;
import com.triumphinteractive.reload.engine.SpringMessageSourceCacheEvictor;

/**
 * Publishes loose resources and evicts exposed Spring message and template caches.
 */
public final class SpringResourceEvictionHandler implements ResourceEvictionHandler {
    private static final Object RESOURCE_PUBLICATION_MONITOR = new Object();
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
                final SpringResourceOutputPublisher.InputSnapshot inputs = new SpringResourceOutputPublisher.InputSnapshot();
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
     * Clears exposed {@link ReloadableResourceBundleMessageSource} caches and optional template caches.
     *
     * @param changedResources immutable, non-null resource paths in the reload batch
     * @return a non-null result with the number of cleared caches
     */
    @Override
    public EvictionOutcome evict(final List<Path> changedResources) {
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
                return publishAndEvict(resources, startedAt, context, resourceCaches);
            } finally {
                resourceCaches.forEach(GenerationResourceCache::endPublication);
            }
        }
    }

    private EvictionOutcome publishAndEvict(
        final List<Path> resources,
        final long startedAt,
        final ConfigurableApplicationContext context,
        final List<GenerationResourceCache> resourceCaches
    ) {
        final LoggingConfigurationReloader.Session loggingSession;
        final SpringResourceOutputPublisher.InputSnapshot inputs = classifiedInputs != null
            && classifiedResources.equals(resources) ? classifiedInputs : new SpringResourceOutputPublisher.InputSnapshot();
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
        final SpringResourceOutputPublisher.Publication publication;
        try {
            publication = resourceOutputPublisher.publish(resources, inputs);
        } catch (final SpringResourceOutputPublisher.PublicationFailure failure) {
            final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
            if (failure.restoreFailed()) {
                return EvictionOutcome.terminalFailure(0, duration, failure.diagnosticMessage());
            }
            return EvictionOutcome.failure(0, duration, failure.diagnosticMessage());
        } catch (final IOException | RuntimeException failure) {
            return EvictionOutcome.failure(0, Duration.ofNanos(System.nanoTime() - startedAt), failure.getMessage());
        }
        Map<String, ReloadableResourceBundleMessageSource> messageSources = Map.of();
        final List<Object> clearedResources = new ArrayList<>(resourceCaches);
        boolean loggingApplied = false;
        try {
            // Discover owning caches before logging initialization: requests may cache the new files
            // even when logging fails before the normal cache-clearing phase.
            if (resources.stream().anyMatch(SpringResourceEvictionHandler::isTemplate)) {
                clearedResources.addAll(TemplateCacheEvictor.targets(context.getBeanFactory()));
            }
            messageSources = context.getBeansOfType(ReloadableResourceBundleMessageSource.class);
            loggingSession.apply();
            loggingApplied = loggingSession.active();
        } catch (final RuntimeException failure) {
            return rollbackAndReconcile(
                publication, loggingSession, List.copyOf(messageSources.values()), clearedResources, 0, startedAt, failure);
        }
        int clearedMessageCaches = 0;
        int clearedResourceCaches = 0;
        try {
            for (final Object resourceCache : clearedResources) {
                clearResourceCache(resourceCache);
                clearedResourceCaches++;
            }
            for (final ReloadableResourceBundleMessageSource messageSource : messageSources.values()) {
                SpringMessageSourceCacheEvictor.clear(messageSource);
                clearedMessageCaches++;
            }
        } catch (final RuntimeException failure) {
            return rollbackAndReconcile(
                publication, loggingSession, List.copyOf(messageSources.values()), clearedResources,
                clearedMessageCaches + clearedResourceCaches, startedAt, failure);
        }
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        int clearedCacheCount = clearedMessageCaches + clearedResourceCaches;
        if (loggingApplied) {
            clearedCacheCount++;
        }
        if (resources.stream().anyMatch(SpringResourceEvictionHandler::isLocalizationResource)
            && clearedMessageCaches == 0) {
            return rollbackAndReconcile(
                publication,
                loggingSession,
                List.copyOf(messageSources.values()),
                clearedResources,
                clearedCacheCount,
                startedAt,
                new IllegalStateException(
                    "No ReloadableResourceBundleMessageSource cache is exposed by the active Spring context."));
        }
        if (clearedCacheCount == 0) {
            if (resources.stream().allMatch(path -> isWebResource(path) || isTemplate(path))) {
                return EvictionOutcome.success(0, duration, "Published Spring web resources; no cache exposed.");
            }
            if (resources.stream().allMatch(path -> isWebResource(path) || isTemplate(path) || loggingSession.handles(path))) {
                return EvictionOutcome.success(0, duration,
                    "Published Spring resources and logging configuration; no level changed for the active profiles.");
            }
            final String noCacheFailure =
                "No ReloadableResourceBundleMessageSource cache is exposed by the active Spring context.";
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
        return EvictionOutcome.success(clearedCacheCount, duration, detail);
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
        final List<ReloadableResourceBundleMessageSource> messageSources,
        final List<Object> clearedResources,
        final int clearedCacheCount,
        final long startedAt,
        final RuntimeException originalFailure
    ) {
        Throwable rollbackFailure = null;
        try {
            publication.rollback();
        } catch (final IOException | RuntimeException failure) {
            rollbackFailure = failure;
        }
        if (rollbackFailure == null) {
            try {
                loggingSession.restore();
            } catch (final RuntimeException failure) {
                rollbackFailure = failure;
            }
        }
        Throwable reconciliationFailure = null;
        for (final ReloadableResourceBundleMessageSource messageSource : messageSources) {
            try {
                SpringMessageSourceCacheEvictor.clear(messageSource);
            } catch (final RuntimeException failure) {
                if (reconciliationFailure == null) {
                    reconciliationFailure = failure;
                } else {
                    reconciliationFailure.addSuppressed(failure);
                }
            }
        }
        for (final Object resourceCache : clearedResources) {
            try {
                clearResourceCache(resourceCache);
            } catch (final RuntimeException failure) {
                if (reconciliationFailure == null) {
                    reconciliationFailure = failure;
                } else {
                    reconciliationFailure.addSuppressed(failure);
                }
            }
        }
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        if (rollbackFailure != null || reconciliationFailure != null) {
            final Throwable terminalFailure = rollbackFailure != null ? rollbackFailure : reconciliationFailure;
            terminalFailure.addSuppressed(originalFailure);
            if (rollbackFailure != null && reconciliationFailure != null) {
                terminalFailure.addSuppressed(reconciliationFailure);
            }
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

}

