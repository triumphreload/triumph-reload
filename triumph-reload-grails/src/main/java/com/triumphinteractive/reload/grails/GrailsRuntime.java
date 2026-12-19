package com.triumphinteractive.reload.grails;

/**
 * Narrow, fakeable boundary over the Grails and Groovy APIs used during in-place reload.
 *
 * <p>The first two methods mirror {@code GrailsPluginManager.informOfClassChange(Class<?>)}
 * and {@code GrailsApplication.refresh()}, confirmed in the Grails source checkout at
 * {@code grails-core/src/main/groovy/grails/plugins/GrailsPluginManager.java:247} and
 * {@code grails-core/src/main/groovy/grails/core/DefaultGrailsApplication.java:407}.</p>
 */
public interface GrailsRuntime {
    /** Notifies Grails plugins that a loaded class changed; counts actual plugin recipients, not no-op calls. */
    GrailsOperationResult informOfClassChange(Class<?> changed);

    /** Reports actual plugin identities after a successful class notification, for per-recipient deduplication. */
    default GrailsOperationResult informOfClassChange(
        final Class<?> changed, final java.util.function.Consumer<grails.plugins.GrailsPlugin> delivered
    ) {
        return informOfClassChange(changed);
    }

    /** Rebuilds Grails artefact definitions. */
    GrailsOperationResult refreshApplication();

    /** Republishes the URL mappings holder. */
    GrailsOperationResult republishUrlMappings();

    /** Evicts GSP and tag library template caches. */
    GrailsOperationResult evictTemplateCaches();

    /** Evicts the reloadable Grails message-source cache. */
    GrailsOperationResult evictMessageSourceCache();

    /** Removes a Groovy MetaClass after framework state has been refreshed. */
    GrailsOperationResult removeMetaClass(Class<?> type);

    /**
     * Reads the default action and namespace Grails will serve for a controller.
     *
     * <p>Empty means no controller artefact is registered, or the cache could not be read.
     * A body-only edit of {@code getDefaultAction} or {@code getNamespace} leaves this cache
     * unchanged until plugins re-register the artefact.</p>
     *
     * @param controllerClass redefined controller class
     * @return cached metadata, or empty when Grails has none for this class
     */
    default java.util.Optional<ControllerMetadata> controllerMetadata(Class<?> controllerClass) {
        return java.util.Optional.empty();
    }

    /**
     * Bean definitions already registered on the active context.
     *
     * <p>Empty when no context is available, or when its definitions cannot be read without
     * instantiating a bean. Callers may read init and destroy method names from those definitions.
     * They must not call {@code getBean}, {@code getBeanNamesForType}, {@code FactoryBean.getObjectType},
     * or {@code getTarget}.</p>
     *
     * @return the active registry, or empty when it cannot be read safely
     */
    default java.util.Optional<org.springframework.beans.factory.support.BeanDefinitionRegistry> beanDefinitionRegistry() {
        return java.util.Optional.empty();
    }

    /**
     * Default action and namespace currently served by a Grails controller artefact.
     *
     * @param defaultAction served default action
     * @param namespace served namespace, or null when the controller has none
     */
    record ControllerMetadata(String defaultAction, String namespace) {
    }

}
