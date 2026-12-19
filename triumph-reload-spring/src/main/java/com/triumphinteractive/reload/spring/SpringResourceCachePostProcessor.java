package com.triumphinteractive.reload.spring;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.BeanInitializationException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.cache.Cache;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.CachingResourceResolver;
import org.springframework.web.servlet.resource.CachingResourceTransformer;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.servlet.resource.ResourceResolver;
import org.springframework.web.servlet.resource.ResourceTransformer;

final class SpringResourceCachePostProcessor implements BeanPostProcessor {
    private final Set<ResourceHttpRequestHandler> initialized = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Cache, GenerationResourceCache> decorators = new IdentityHashMap<>();

    @Override
    public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
        if (bean instanceof org.springframework.web.HttpRequestHandler) {
            final Object target = inspectableTarget(bean);
            if (target instanceof ResourceHttpRequestHandler handler) {
                decorate(handler, bean != target);
            }
        } else if (bean.getClass() == SimpleUrlHandlerMapping.class) {
            final SimpleUrlHandlerMapping mapping = (SimpleUrlHandlerMapping) bean;
            for (final Object candidate : mapping.getUrlMap().values()) {
                decorateTarget(candidate, true);
            }
            decorateTarget(mapping.getRootHandler(), true);
            decorateTarget(mapping.getDefaultHandler(), true);
        }
        return bean;
    }

    private void decorateTarget(final Object candidate, final boolean rebuildChains) {
        final Object target = inspectableTarget(candidate);
        if (target instanceof ResourceHttpRequestHandler handler) {
            decorate(handler, rebuildChains);
        }
    }

    /** Startup never rejects a handler; eviction fails closed for handlers it cannot inspect. */
    private Object inspectableTarget(final Object candidate) {
        try {
            return SpringResourceHandlerTargets.unwrap(candidate, getClass().getClassLoader());
        } catch (final IllegalStateException uninspectable) {
            return null;
        }
    }

    private void decorate(final ResourceHttpRequestHandler handler, final boolean rebuildChains) {
        if (handler.getClass() != ResourceHttpRequestHandler.class || !initialized.add(handler)) {
            return;
        }
        final List<ResourceResolver> resolvers = new ArrayList<>();
        final List<ResourceTransformer> transformers = new ArrayList<>();
        try {
            for (final ResourceResolver resolver : handler.getResourceResolvers()) {
                if (resolver.getClass() == CachingResourceResolver.class) {
                    final CachingResourceResolver original = (CachingResourceResolver) resolver;
                    final CachingResourceResolver replacement = new CachingResourceResolver(decorate(original.getCache()));
                    replacement.setContentCodings(original.getContentCodings());
                    resolvers.add(replacement);
                } else {
                    resolvers.add(resolver);
                }
            }
            for (final ResourceTransformer transformer : handler.getResourceTransformers()) {
                transformers.add(transformer.getClass() == CachingResourceTransformer.class
                    ? new CachingResourceTransformer(decorate(((CachingResourceTransformer) transformer).getCache()))
                    : transformer);
            }
        } catch (final IllegalStateException unsupportedCache) {
            return;
        }
        handler.setResourceResolvers(resolvers);
        handler.setResourceTransformers(transformers);
        if (rebuildChains) {
            try {
                handler.afterPropertiesSet();
            } catch (final Exception failure) {
                throw new BeanInitializationException("Cannot initialize Triumph MVC resource chains", failure);
            }
        }
    }

    private GenerationResourceCache decorate(final Cache cache) {
        return cache instanceof GenerationResourceCache existing ? existing
            : decorators.computeIfAbsent(cache, GenerationResourceCache::new);
    }
}
