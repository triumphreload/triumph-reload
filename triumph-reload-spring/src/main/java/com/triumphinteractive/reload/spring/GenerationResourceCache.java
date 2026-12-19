package com.triumphinteractive.reload.spring;

import java.util.Map;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.core.io.Resource;

final class GenerationResourceCache implements Cache {
    private static final ReferenceQueue<Resource> RETIRED_RESOURCES = new ReferenceQueue<>();
    private static final Map<ResourceIdentity, Origin> ORIGINS = new ConcurrentHashMap<>();
    private static final Object STALE = new Object();
    private final Cache delegate;
    private final ThreadLocal<Map<Object, Object>> misses = ThreadLocal.withInitial(WeakHashMap::new);
    private volatile Object generation = new Object();
    private volatile boolean publishing;

    GenerationResourceCache(final Cache delegate) {
        if (!(delegate instanceof ConcurrentMapCache concurrent) || concurrent.isStoreByValue()
            || concurrent.getNativeCache().getClass() != ConcurrentHashMap.class) {
            throw new IllegalStateException("Unsupported Spring MVC resource cache: " + delegate.getClass().getName());
        }
        try {
            for (Class<?> type = delegate.getClass(); type != ConcurrentMapCache.class; type = type.getSuperclass()) {
                for (final java.lang.reflect.Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals("clear")) {
                        throw new IllegalStateException("Unsupported Spring MVC resource cache overrides: " + type.getName());
                    }
                }
            }
            if (delegate.getClass().getMethod("put", Object.class, Object.class).getDeclaringClass() != ConcurrentMapCache.class
                || delegate.getClass().getMethod("get", Object.class, Class.class).getDeclaringClass()
                    != org.springframework.cache.support.AbstractValueAdaptingCache.class) {
                throw new IllegalStateException("Unsupported Spring MVC resource cache overrides: " + delegate.getClass().getName());
            }
        } catch (final NoSuchMethodException failure) {
            throw new IllegalStateException("Cannot verify Spring MVC resource cache", failure);
        }
        this.delegate = delegate;
    }

    synchronized void beginPublication() {
        publishing = true;
        generation = new Object();
    }

    synchronized void endPublication() {
        ((ConcurrentMapCache) delegate).getNativeCache().clear();
        generation = new Object();
        publishing = false;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public Object getNativeCache() {
        return delegate.getNativeCache();
    }

    @Override
    public synchronized ValueWrapper get(final Object key) {
        final Object observed = observedGeneration(key);
        final ValueWrapper value = publishing || observed == STALE ? null : delegate.get(new GenerationKey(generation, key));
        if (value == null) {
            misses.get().putIfAbsent(key, observed);
        }
        return value;
    }

    @Override
    public synchronized <T> T get(final Object key, final Class<T> type) {
        final Object observed = observedGeneration(key);
        final T value = publishing || observed == STALE ? null : delegate.get(new GenerationKey(generation, key), type);
        if (value == null) {
            misses.get().putIfAbsent(key, observed);
        }
        return value;
    }

    @Override
    public <T> T get(final Object key, final Callable<T> valueLoader) {
        throw new UnsupportedOperationException("Spring MVC resource caches require synchronous get/compute/put");
    }

    @Override
    public synchronized void put(final Object key, final Object value) {
        final Map<Object, Object> pending = misses.get();
        final Object observed = pending.remove(key);
        if (pending.isEmpty()) {
            misses.remove();
        }
        if (value instanceof Resource resource) {
            ORIGINS.putIfAbsent(new ResourceIdentity(resource), new Origin(new WeakReference<>(this), observed));
        }
        if (!publishing && observed == generation) {
            delegate.put(new GenerationKey(generation, key), value);
        }
    }

    @Override
    public synchronized void evict(final Object key) {
        delegate.evict(new GenerationKey(generation, key));
    }

    @Override
    public synchronized void clear() {
        generation = new Object();
        delegate.clear();
    }

    private Object observedGeneration(final Object key) {
        ResourceIdentity retired;
        while ((retired = (ResourceIdentity) RETIRED_RESOURCES.poll()) != null) {
            ORIGINS.remove(retired);
        }
        if (key instanceof Resource resource) {
            final Origin origin = ORIGINS.get(new ResourceIdentity(resource));
            if (origin == null) {
                return STALE;
            }
            final GenerationResourceCache owner = origin.cache().get();
            if (owner == null || owner.publishing || origin.generation() != owner.generation) {
                return STALE;
            }
        }
        return generation;
    }

    private record Origin(WeakReference<GenerationResourceCache> cache, Object generation) { }

    private static final class ResourceIdentity extends WeakReference<Resource> {
        private final int hash;

        ResourceIdentity(final Resource resource) {
            super(resource, RETIRED_RESOURCES);
            hash = System.identityHashCode(resource);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object other) {
            return this == other || other instanceof ResourceIdentity identity && get() != null && get() == identity.get();
        }
    }

    private record GenerationKey(Object generation, Object key) { }
}
