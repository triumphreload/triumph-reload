package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ClassBytesCacheTest {
    @Test
    void diagnosticCacheEnforcesByteBudgetAndReclaimsReplacedBytes() {
        final ClassBytesCache cache = new ClassBytesCache(10, 4);
        cache.record(null, "first", new byte[] {1, 2, 3});
        cache.record(null, "second", new byte[] {4, 5, 6});
        assertTrue(cache.get(null, "first").isEmpty());
        cache.record(null, "second", new byte[] {1});
        cache.record(null, "third", new byte[] {2, 3, 4});
        assertArrayEquals(new byte[] {1}, cache.get(null, "second").orElseThrow());
        assertArrayEquals(new byte[] {2, 3, 4}, cache.get(null, "third").orElseThrow());
        cache.record(null, "oversized", new byte[5]);
        assertTrue(cache.size() == 0);
        final ClassBytesCache defaults = new ClassBytesCache(10);
        defaults.record(null, "oversized", new byte[(int) ClassBytesCache.DEFAULT_MAX_BYTES + 1]);
        assertTrue(defaults.size() == 0);
    }

    @Test
    void cacheRespectsBoundAndHandlesConcurrentWrites() throws Exception {
        final ClassBytesCache cache = new ClassBytesCache(128);
        final ExecutorService executor = Executors.newFixedThreadPool(8);
        final List<Callable<Void>> tasks = new ArrayList<>();
        for (int writer = 0; writer < 8; writer++) {
            final int writerId = writer;
            tasks.add(() -> {
                for (int index = 0; index < 200; index++) {
                    cache.record(getClass().getClassLoader(), "example.Type" + writerId + '_' + index,
                        new byte[] {(byte) index});
                }
                return null;
            });
        }
        try {
            executor.invokeAll(tasks);
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertTrue(cache.size() <= 128);
        cache.record(getClass().getClassLoader(), "example.Latest", new byte[] {1, 2, 3});
        assertArrayEquals(new byte[] {1, 2, 3}, cache.get(getClass().getClassLoader(), "example.Latest").orElseThrow());
    }

    @Test
    void cacheSeparatesClassesWithTheSameNameFromDistinctLoaders() {
        final ClassBytesCache cache = new ClassBytesCache(8);
        final ClassLoader firstLoader = new ClassLoader() { };
        final ClassLoader secondLoader = new ClassLoader() { };

        cache.record(firstLoader, "example.Shared", new byte[] {1});
        cache.record(secondLoader, "example.Shared", new byte[] {2});

        assertArrayEquals(new byte[] {1}, cache.get(firstLoader, "example.Shared").orElseThrow());
        assertArrayEquals(new byte[] {2}, cache.get(secondLoader, "example.Shared").orElseThrow());
    }

    @Test
    void cacheSupportsTheBootstrapLoader() {
        final ClassBytesCache cache = new ClassBytesCache(8);

        cache.record(null, "java.lang.Object", new byte[] {1});

        assertArrayEquals(new byte[] {1}, cache.get(null, "java.lang.Object").orElseThrow());
    }

    @Test
    void reentrantRecordWhilePollingReferenceQueueSkipsNestedPoll() {
        final ClassBytesCache cache = new ClassBytesCache(8);
        ClassBytesCache.warmupReferenceQueue();
        final boolean[] polling = ClassBytesCache.POLLING_REFERENCE_QUEUE.get();
        polling[0] = true;
        try {
            cache.record(null, "jdk.internal.vm.ContinuationSupport", new byte[] {1, 2});
            assertArrayEquals(new byte[] {1, 2},
                cache.get(null, "jdk.internal.vm.ContinuationSupport").orElseThrow());
        } finally {
            polling[0] = false;
        }
        assertArrayEquals(new byte[] {1, 2},
            cache.get(null, "jdk.internal.vm.ContinuationSupport").orElseThrow());
    }
}
