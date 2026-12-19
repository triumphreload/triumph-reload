package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

class CapabilityDetectorTest {
    @Test
    void stockJvmProducesWellFormedCapabilitiesWithoutEnhancedRedefinition() {
        final RuntimeCapabilities capabilities = CapabilityDetector.detect(null);

        assertNotNull(capabilities.vmName());
        assertNotNull(capabilities.vmVendor());
        assertNotNull(capabilities.vmVersion());
        assertFalse(capabilities.enhancedRedefinitionSupported());
    }
}
