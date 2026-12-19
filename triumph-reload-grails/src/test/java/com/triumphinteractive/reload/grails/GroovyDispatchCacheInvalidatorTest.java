package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.codehaus.groovy.reflection.CachedClass;
import org.codehaus.groovy.reflection.CachedConstructor;
import org.codehaus.groovy.reflection.CachedMethod;
import org.codehaus.groovy.reflection.ReflectionCache;
import org.codehaus.groovy.util.LazyReference;
import org.codehaus.groovy.util.ReferenceBundle;
import org.junit.jupiter.api.Test;

class GroovyDispatchCacheInvalidatorTest {
    @Test
    void concurrentMethodRepopulationKeepsMopMethodsForSubclassInitialization() throws Exception {
        final CachedClass cached = ReflectionCache.getCachedClass(Parent.class);
        cached.getMethods();
        final var constructors = CachedClass.class.getDeclaredField("constructors");
        constructors.setAccessible(true);
        final Object previous = constructors.get(cached);
        final var repopulated = new java.util.concurrent.atomic.AtomicReference<CachedMethod[]>();
        constructors.set(cached, new LazyReference<CachedConstructor[]>(ReferenceBundle.getSoftBundle()) {
            @Override
            public CachedConstructor[] initValue() { return new CachedConstructor[0]; }

            @Override
            public void clear() {
                // Interleave traffic after methods.clear(), but before clearMembers returns.
                final FutureTask<CachedMethod[]> traffic = new FutureTask<>(cached::getMethods);
                final Thread thread = new Thread(traffic, "groovy-method-repopulation");
                thread.start();
                try {
                    repopulated.set(traffic.get(10, TimeUnit.SECONDS));
                } catch (final Exception failure) {
                    throw new AssertionError(failure);
                } finally {
                    thread.interrupt();
                }
            }
        });
        try {
            final var clear = GroovyDispatchCacheInvalidator.class.getDeclaredMethod("clearMembers", CachedClass.class);
            clear.setAccessible(true);
            clear.invoke(null, cached);
            assertSame(repopulated.get(), cached.getMethods(), "methods were already rebuilt by traffic");
            assertNotNull(cached.mopMethods, "the methods initializer owns the matching MOP array");
            new groovy.lang.MetaClassImpl(Child.class).initialize();
        } finally {
            constructors.set(cached, previous);
            final var methods = CachedClass.class.getDeclaredField("methods");
            methods.setAccessible(true);
            ((LazyReference<?>) methods.get(cached)).clear();
            cached.getMethods();
        }
    }

    public static class Parent {
        public String value() { return "parent"; }
    }

    public static class Child extends Parent { }
}
