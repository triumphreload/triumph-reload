package org.springframework.reload;

import com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest.StaleEvidenceController;

/**
 * Excluded holder whose static initializer stores {@code new Controller().helper()}.
 */
public final class FrameworkFieldCache {
    public static final String VALUE = new StaleEvidenceController().helper();

    private FrameworkFieldCache() {
    }
}
