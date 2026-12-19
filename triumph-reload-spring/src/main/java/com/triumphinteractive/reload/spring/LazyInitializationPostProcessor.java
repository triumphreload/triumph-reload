package com.triumphinteractive.reload.spring;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

/**
 * Marks application bean definitions lazy while retaining eagerly required infrastructure.
 *
 * <p>This is a DEVELOPMENT-ONLY optimisation. It reduces context restart latency by trading it
 * for first-request latency when a bean is first needed.</p>
 */
public final class LazyInitializationPostProcessor implements BeanFactoryPostProcessor {
    /** Marks every non-infrastructure definition as lazy. */
    @Override
    public void postProcessBeanFactory(final ConfigurableListableBeanFactory beanFactory) throws BeansException {
        for (final String beanName : beanFactory.getBeanDefinitionNames()) {
            final BeanDefinition definition = beanFactory.getBeanDefinition(beanName);
            if (definition.getRole() != BeanDefinition.ROLE_INFRASTRUCTURE) {
                definition.setLazyInit(true);
            }
        }
    }
}
