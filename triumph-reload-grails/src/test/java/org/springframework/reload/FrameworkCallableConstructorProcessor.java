package org.springframework.reload;

import com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest.StaleEvidenceController;
import java.lang.reflect.Constructor;
import java.util.concurrent.Callable;
import org.springframework.beans.factory.config.SmartInstantiationAwareBeanPostProcessor;

/**
 * Excluded processor whose constructor callback hides the helper behind a method reference.
 */
public class FrameworkCallableConstructorProcessor implements SmartInstantiationAwareBeanPostProcessor {
    private final StaleEvidenceController sample = new StaleEvidenceController();
    private String held;

    @Override
    public Constructor<?>[] determineCandidateConstructors(final Class<?> type, final String name) {
        if (type == StaleEvidenceController.class) {
            final Callable<String> callback = sample::helper;
            try {
                held = callback.call();
            } catch (final Exception exception) {
                throw new IllegalStateException(exception);
            }
        }
        return null;
    }

    @Override
    public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
        if (bean instanceof StaleEvidenceController controller) {
            controller.cached = held;
        }
        return bean;
    }
}
