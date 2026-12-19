package com.triumphinteractive.reload.spring;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

final class SpringResourceHandlerTargets {
    private SpringResourceHandlerTargets() { }

    static Object unwrap(final Object candidate, final ClassLoader loader) {
        Object target = candidate;
        final Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            final Class<?> advised = Class.forName("org.springframework.aop.framework.Advised", false, loader);
            final Class<?> targetSource = Class.forName("org.springframework.aop.TargetSource", false, loader);
            final Class<?> aopUtils = Class.forName("org.springframework.aop.support.AopUtils", false, loader);
            while (target != null && visited.add(target)) {
                if (advised.isInstance(target)) {
                    final Object source = advised.getMethod("getTargetSource").invoke(target);
                    if (!Boolean.TRUE.equals(targetSource.getMethod("isStatic").invoke(source))) {
                        throw new IllegalStateException("Cannot inspect dynamic Spring MVC handler target before resource publication");
                    }
                    target = targetSource.getMethod("getTarget").invoke(source);
                    if (target == null) {
                        throw new IllegalStateException("Cannot inspect empty Spring MVC handler proxy target before resource publication");
                    }
                } else if (java.lang.reflect.Proxy.isProxyClass(target.getClass())
                    || Boolean.TRUE.equals(aopUtils.getMethod("isAopProxy", Object.class).invoke(null, target))) {
                    throw new IllegalStateException("Cannot inspect opaque Spring MVC handler proxy before resource publication");
                } else {
                    return target;
                }
            }
            if (target != null) {
                throw new IllegalStateException("Cyclic Spring MVC handler proxy target");
            }
            return null;
        } catch (final ClassNotFoundException absentAop) {
            if (target != null && java.lang.reflect.Proxy.isProxyClass(target.getClass())) {
                throw new IllegalStateException("Cannot inspect Spring MVC handler proxy without Spring AOP", absentAop);
            }
            return target;
        } catch (final ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot inspect Spring MVC handler proxy target", failure);
        }
    }
}
