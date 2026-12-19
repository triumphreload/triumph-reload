package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import java.util.Map;
import java.util.HashMap;
import grails.plugins.GrailsPlugin;

/**
 * Records which plugins one sequencer run delivered through {@code informOfClassChange}.
 *
 * <p>Grails notifies the owning plugin and its enabled observers. The bridge skips only those
 * recipients. An independent plugin that watches the file and was not one of them still receives
 * {@code onChange}. The record is per batch: create one instance for each refresh.</p>
 */
final class ClassChangeTrackingRuntime implements GrailsRuntime {
    private final GrailsRuntime delegate;
    private final Map<Class<?>, Set<GrailsPlugin>> informed = new IdentityHashMap<>();
    private boolean attempted;

    ClassChangeTrackingRuntime(final GrailsRuntime delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public GrailsOperationResult informOfClassChange(final Class<?> changed) {
        final boolean previouslyAttempted = attempted;
        // A failed or throwing callback can mutate plugins without reporting any recipients.
        attempted = true;
        final Set<GrailsPlugin> recipients = Collections.newSetFromMap(new IdentityHashMap<>());
        final GrailsOperationResult result = delegate.informOfClassChange(changed, recipients::add);
        informed.put(changed, recipients);
        attempted = previouslyAttempted || !result.successful() || result.completedCount() > 0 || !recipients.isEmpty();
        return result;
    }

    @Override
    public GrailsOperationResult refreshApplication() {
        return delegate.refreshApplication();
    }

    @Override
    public GrailsOperationResult republishUrlMappings() {
        return delegate.republishUrlMappings();
    }

    @Override
    public GrailsOperationResult evictTemplateCaches() {
        return delegate.evictTemplateCaches();
    }

    @Override
    public GrailsOperationResult evictMessageSourceCache() {
        return delegate.evictMessageSourceCache();
    }

    @Override
    public GrailsOperationResult removeMetaClass(final Class<?> type) {
        return delegate.removeMetaClass(type);
    }

    @Override
    public Optional<GrailsRuntime.ControllerMetadata> controllerMetadata(final Class<?> controllerClass) {
        return delegate.controllerMetadata(controllerClass);
    }

    @Override
    public Optional<BeanDefinitionRegistry> beanDefinitionRegistry() {
        return delegate.beanDefinitionRegistry();
    }

    boolean attempted() {
        return attempted;
    }

    GrailsPluginChangeBridge.Dispatch dispatch(
        final GrailsPluginChangeBridge bridge, final List<Path> sources,
        final List<GrailsRefreshSequencer.ChangedArtefact> artefacts
    ) {
        final Map<Path, Class<?>> loaded = new HashMap<>();
        for (final GrailsRefreshSequencer.ChangedArtefact artefact : artefacts) {
            final Class<?> type = artefact.loadedClass();
            if (type == null) {
                continue;
            }
            loaded.put(artefact.path().toAbsolutePath().normalize(), type);
        }
        return bridge.dispatch(sources, loaded,
            (type, plugin) -> informed.getOrDefault(type, Set.of()).contains(plugin));
    }
}
