package com.triumphinteractive.reload.spring;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable metadata identifying bean definitions captured for one component-set cache key.
 *
 * <p>The snapshot belongs to a newly created replacement context and is never applied by
 * refreshing an existing context a second time.</p>
 */
public record BeanDefinitionSnapshot(String componentSetHash, List<String> beanNames, Instant capturedAt) {
    /**
     * Creates an immutable snapshot.
     *
     * @param componentSetHash caller-supplied {@link ComponentSetHasher} key over selected compiled-class discovery metadata
     * @param beanNames bean names recorded from the fresh context
     * @param capturedAt capture timestamp
     */
    public BeanDefinitionSnapshot {
        Objects.requireNonNull(componentSetHash, "componentSetHash");
        beanNames = List.copyOf(beanNames);
        Objects.requireNonNull(capturedAt, "capturedAt");
    }
}
