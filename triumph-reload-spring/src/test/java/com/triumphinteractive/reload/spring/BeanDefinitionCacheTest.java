package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class BeanDefinitionCacheTest {
    @Test
    void evictsPastBoundAndInvalidatesAllSnapshots() {
        final BeanDefinitionCache cache = new BeanDefinitionCache(2);
        cache.put(snapshot("first"));
        cache.put(snapshot("second"));
        cache.put(snapshot("third"));

        assertFalse(cache.get("first").isPresent());
        assertTrue(cache.get("second").isPresent());
        assertTrue(cache.get("third").isPresent());

        cache.invalidate();

        assertFalse(cache.get("second").isPresent());
        assertFalse(cache.get("third").isPresent());
    }

    private static BeanDefinitionSnapshot snapshot(final String hash) {
        return new BeanDefinitionSnapshot(hash, List.of(hash + "Bean"), Instant.EPOCH);
    }
}
