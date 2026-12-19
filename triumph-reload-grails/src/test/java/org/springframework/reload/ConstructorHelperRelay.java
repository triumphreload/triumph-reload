package org.springframework.reload;

import com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest.StaleEvidenceController;

/**
 * Excluded static relay whose body calls the application helper and returns the cached value.
 */
public final class ConstructorHelperRelay {
    private static String cached;

    private ConstructorHelperRelay() {
    }

    public static String read() {
        final StaleEvidenceController created = new StaleEvidenceController();
        cached = created.helper();
        return cached;
    }
}
