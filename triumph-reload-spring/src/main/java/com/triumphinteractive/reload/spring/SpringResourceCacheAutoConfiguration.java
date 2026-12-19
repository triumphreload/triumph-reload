package com.triumphinteractive.reload.spring;

import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Role;

/** Installs resource-cache fencing while MVC handler mappings are being initialized. */
@AutoConfiguration
@ConditionalOnClass(name = "org.springframework.web.servlet.resource.ResourceHttpRequestHandler")
@ConditionalOnProperty(name = "triumph.reload.attach", havingValue = "auto")
public final class SpringResourceCacheAutoConfiguration {
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static BeanPostProcessor triumphResourceCachePostProcessor() {
        return new SpringResourceCachePostProcessor();
    }
}
