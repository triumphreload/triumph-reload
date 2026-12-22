package com.triumphinteractive.reload.spring;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.LazyInitializationExcludeFilter;

/**
 * Marks application bean definitions lazy while retaining eagerly required infrastructure.
 *
 * <p>This is a DEVELOPMENT-ONLY optimisation. It reduces context restart latency by trading it
 * for first-request latency when a bean is first needed. It follows Spring Boot's own lazy
 * initialization: an explicit {@code @Lazy} or {@code @Lazy(false)}, every
 * {@link LazyInitializationExcludeFilter}, and {@link SmartInitializingSingleton} beans keep their mode.</p>
 */
public final class LazyInitializationPostProcessor implements BeanFactoryPostProcessor {
    /** Marks every non-infrastructure definition as lazy unless something asked for a mode. */
    @Override
    public void postProcessBeanFactory(final ConfigurableListableBeanFactory beanFactory) throws BeansException {
        final List<LazyInitializationExcludeFilter> filters = new ArrayList<>(
            beanFactory.getBeansOfType(LazyInitializationExcludeFilter.class, false, false).values());
        filters.add(LazyInitializationExcludeFilter.forBeanTypes(SmartInitializingSingleton.class));
        for (final String beanName : beanFactory.getBeanDefinitionNames()) {
            final BeanDefinition definition = beanFactory.getBeanDefinition(beanName);
            if (definition.getRole() == BeanDefinition.ROLE_INFRASTRUCTURE
                || definition instanceof AbstractBeanDefinition configured && configured.getLazyInit() != null) {
                continue;
            }
            final Class<?> beanType = beanType(beanFactory, beanName);
            if (beanType == null
                || filters.stream().noneMatch(filter -> filter.isExcluded(beanName, definition, beanType))) {
                definition.setLazyInit(true);
            }
        }
    }

    private static Class<?> beanType(final ConfigurableListableBeanFactory beanFactory, final String beanName) {
        try {
            return beanFactory.getType(beanName, false);
        } catch (final NoSuchBeanDefinitionException unknown) {
            return null;
        }
    }
}
