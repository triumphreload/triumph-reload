package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class EnhancedRuntimeRequirementTest {
    @Test
    void acceptsOnlySupportedEnhancedJbrFeatureVersions() {
        for (final int feature : new int[] {21, 25}) {
            assertDoesNotThrow(() -> EnhancedRuntimeRequirement.requireForDiagnostics(feature,
                diagnostics(true, "JetBrains s.r.o.")));
        }
    }

    @Test
    void rejectsStockUnsupportedAndUnflaggedRuntimesWithActionableDetails() {
        final IllegalStateException stock = assertThrows(IllegalStateException.class,
            () -> EnhancedRuntimeRequirement.requireForDiagnostics(21, diagnostics(false, "Eclipse Adoptium")));
        final IllegalStateException unsupported = assertThrows(IllegalStateException.class,
            () -> EnhancedRuntimeRequirement.requireForDiagnostics(24, diagnostics(true, "JetBrains s.r.o.")));

        assertTrue(stock.getMessage().contains("JBR) 21 or 25"));
        assertTrue(stock.getMessage().contains("-XX:+AllowEnhancedClassRedefinition"));
        assertTrue(stock.getMessage().contains("Foojay"));
        assertTrue(unsupported.getMessage().contains("-Ptriumph.reload.jbr-version=25"));
    }

    private static RuntimeCapabilities diagnostics(final boolean enhanced, final String vendor) {
        return new RuntimeCapabilities(true, true, enhanced, "OpenJDK 64-Bit Server VM", vendor, "test");
    }
}
