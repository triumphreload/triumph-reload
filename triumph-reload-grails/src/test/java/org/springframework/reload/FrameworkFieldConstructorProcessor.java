package org.springframework.reload;

import com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest.StaleEvidenceController;
import java.lang.reflect.Constructor;
import org.springframework.beans.factory.config.SmartInstantiationAwareBeanPostProcessor;

/**
 * Excluded processor whose constructor callback only reads {@link FrameworkFieldCache#VALUE}.
 */
public class FrameworkFieldConstructorProcessor implements SmartInstantiationAwareBeanPostProcessor {
    private String held;

    @Override
    public Constructor<?>[] determineCandidateConstructors(final Class<?> type, final String name) {
        if (type == StaleEvidenceController.class) {
            held = FrameworkFieldCache.VALUE;
        }
        return null;
    }

    @Override
    public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
        if (bean instanceof StaleEvidenceController controller && held != null) {
            controller.cached = held;
        }
        return bean;
    }
}
