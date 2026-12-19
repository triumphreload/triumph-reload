package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class LazyInitializationPostProcessorTest {
    @Test
    void marksApplicationBeansLazyWithoutChangingInfrastructureBeans() {
        TrackedBean.INSTANCES.set(0);
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final RootBeanDefinition applicationBean = new RootBeanDefinition(TrackedBean.class);
        applicationBean.setLazyInit(false);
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

    static final class TrackedBean {
        private static final AtomicInteger INSTANCES = new AtomicInteger();

        TrackedBean() {
            INSTANCES.incrementAndGet();
        }
    }
}
