package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.core.io.ByteArrayResource;

final class GenerationResourceCacheTest {
    @Test
    void doesNotConfuseEqualResourceIdentitiesAcrossGenerations() {
        final GenerationResourceCache resolver = new GenerationResourceCache(new ConcurrentMapCache("resolver"));
        final GenerationResourceCache transformer = new GenerationResourceCache(new ConcurrentMapCache("transformer"));
        final ByteArrayResource oldResource = new ByteArrayResource(new byte[] {1});
        final ByteArrayResource newResource = new ByteArrayResource(new byte[] {1});
        assertEquals(oldResource, newResource);
        resolver.get("old");
        resolver.put("old", oldResource);
        resolver.beginPublication();
        transformer.beginPublication();
        resolver.endPublication();
        transformer.endPublication();
        resolver.get("new");
        resolver.put("new", newResource);
        assertNull(transformer.get(oldResource));
        transformer.put(oldResource, oldResource);
        assertNull(transformer.get(newResource));
        transformer.put(newResource, newResource);
        assertEquals(newResource, transformer.get(newResource, ByteArrayResource.class));
        assertNull(transformer.get(oldResource));
    }

    @Test
    void transformerCacheDoesNotStoreResourcesWithoutResolverProvenance() {
        final GenerationResourceCache transformer = new GenerationResourceCache(new ConcurrentMapCache("transformer"));
        final ByteArrayResource untracked = new ByteArrayResource(new byte[] {1});
        assertNull(transformer.get(untracked));
        transformer.put(untracked, untracked);
        assertNull(transformer.get(untracked), "resources with unknown resolving generation must not be cached");
    }

    @Test
    void discardedCacheHoldingAResolvedResourceCanBeCollected() throws InterruptedException {
        java.lang.ref.WeakReference<GenerationResourceCache> discarded = cacheHoldingAResource();
        for (int attempt = 0; attempt < 50 && discarded.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(discarded.get(), "provenance registry must not retain a discarded cache");
    }

    private static java.lang.ref.WeakReference<GenerationResourceCache> cacheHoldingAResource() {
        final GenerationResourceCache cache = new GenerationResourceCache(new ConcurrentMapCache("rebuilt"));
        cache.get("site.js");
        cache.put("site.js", new ByteArrayResource(new byte[] {1}));
        return new java.lang.ref.WeakReference<>(cache);
    }

    @Test
    void measuresTenThousandCacheHits() {
        measure("resolver-string", "site.js");
        measure("transformer-resource", new ByteArrayResource(new byte[] {1}));
    }

    private static void measure(final String label, final Object key) {
        final Cache plain = new ConcurrentMapCache("plain");
        final Cache decorated = new GenerationResourceCache(new ConcurrentMapCache("decorated"));
        final Cache resolver = new GenerationResourceCache(new ConcurrentMapCache("resolver"));
        if (key instanceof ByteArrayResource) {
            resolver.get("site.js");
            resolver.put("site.js", key);
        }
        plain.put(key, "cached");
        decorated.get(key, String.class);
        decorated.put(key, "cached");
        for (int warmup = 0; warmup < 20; warmup++) {
            hits(plain, key);
            hits(decorated, key);
        }
        final long[] baseline = new long[21];
        final long[] fenced = new long[21];
        for (int round = 0; round < baseline.length; round++) {
            if (round % 2 == 0) {
                baseline[round] = hits(plain, key);
                fenced[round] = hits(decorated, key);
            } else {
                fenced[round] = hits(decorated, key);
                baseline[round] = hits(plain, key);
            }
        }
        java.lang.ref.Reference.reachabilityFence(resolver);
        Arrays.sort(baseline);
        Arrays.sort(fenced);
        System.out.printf(java.util.Locale.ROOT,
            "CACHE_HITS %s n=10000 rounds=21 median plain=%dns decorated=%dns overhead=%.1fns/hit%n",
            label, baseline[10], fenced[10], (fenced[10] - baseline[10]) / 10000.0);
    }

    private static long hits(final Cache cache, final Object key) {
        int length = 0;
        final long start = System.nanoTime();
        for (int lookup = 0; lookup < 10000; lookup++) {
            length += cache.get(key, String.class).length();
        }
        final long elapsed = System.nanoTime() - start;
        assertEquals(60000, length);
        return elapsed;
    }
}
