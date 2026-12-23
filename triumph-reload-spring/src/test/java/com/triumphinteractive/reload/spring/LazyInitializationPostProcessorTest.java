package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.LazyInitializationExcludeFilter;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class LazyInitializationPostProcessorTest {
    @Test
    void marksApplicationBeansLazyWithoutChangingInfrastructureBeans() {
        TrackedBean.INSTANCES.set(0);
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final RootBeanDefinition applicationBean = new RootBeanDefinition(TrackedBean.class);

        final RootBeanDefinition infrastructureBean = new RootBeanDefinition(Object.class);
        infrastructureBean.setRole(BeanDefinition.ROLE_INFRASTRUCTURE);
        infrastructureBean.setLazyInit(false);
        context.registerBeanDefinition("applicationBean", applicationBean);
        context.registerBeanDefinition("infrastructureBean", infrastructureBean);
        context.addBeanFactoryPostProcessor(new LazyInitializationPostProcessor());

        context.refresh();

        assertTrue(context.getBeanFactory().getBeanDefinition("applicationBean").isLazyInit());
        assertFalse(context.getBeanFactory().getBeanDefinition("infrastructureBean").isLazyInit());
        assertTrue(TrackedBean.INSTANCES.get() == 0);
        context.close();
    }

    @Test
    void anExcludeFilterOfTheApplicationKeepsItsBeansEager() {
        TrackedBean.INSTANCES.set(0);
        final List<String> asked = new ArrayList<>();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBeanDefinition("excluded", new RootBeanDefinition(TrackedBean.class));
            context.registerBeanDefinition("ordinary", new RootBeanDefinition(TrackedBean.class));
            final RootBeanDefinition explicit = new RootBeanDefinition(TrackedBean.class);
            explicit.setLazyInit(true);
            context.registerBeanDefinition("explicitlyLazy", explicit);
            context.registerBean("filter", LazyInitializationExcludeFilter.class,
                () -> (beanName, definition, beanType) -> {
                    asked.add(beanName + ":" + beanType.getSimpleName());
                    return beanName.equals("excluded") || beanName.equals("explicitlyLazy");
                });
            context.addBeanFactoryPostProcessor(new LazyInitializationPostProcessor());

            context.refresh();

            assertFalse(context.getBeanFactory().getBeanDefinition("excluded").isLazyInit());
            assertTrue(context.getBeanFactory().getBeanDefinition("ordinary").isLazyInit());
            assertTrue(context.getBeanFactory().getBeanDefinition("explicitlyLazy").isLazyInit(),
                "an explicit mode wins over a filter");
            assertEquals(1, TrackedBean.INSTANCES.get(), "only the excluded bean is created at startup");
            assertTrue(asked.containsAll(List.of("excluded:TrackedBean", "ordinary:TrackedBean")), asked::toString);
        }
    }

    static final class TrackedBean {
        private static final AtomicInteger INSTANCES = new AtomicInteger();

        TrackedBean() {
            INSTANCES.incrementAndGet();
        }
    }
}
