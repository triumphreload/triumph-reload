package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CapabilityDetectorTest {
    @Test
    void stockJvmProducesWellFormedCapabilitiesWithoutEnhancedRedefinition() {
        final RuntimeCapabilities capabilities = CapabilityDetector.detect(null);

        assertNotNull(capabilities.vmName());
        assertNotNull(capabilities.vmVendor());
        assertNotNull(capabilities.vmVersion());
        assertFalse(capabilities.enhancedRedefinitionSupported());
    }

    @ParameterizedTest
    @CsvSource({"'',false", "+,true", "-,false", "+-,false", "-+,true", "+-+,true", "-+-,false"})
    void lastInputArgumentWinsWhenTheEffectiveOptionIsUnknown(final String signs, final boolean expected) {
        final List<String> arguments = new java.util.ArrayList<>(List.of("-Xmx1g", "-XX:+UseG1GC"));
        Arrays.stream(signs.split("")).filter(sign -> !sign.isEmpty())
            .forEach(sign -> arguments.add("-XX:" + sign + "AllowEnhancedClassRedefinition"));

        assertEquals(expected, CapabilityDetector.enhancedRedefinitionEnabled(name -> null, () -> arguments));
    }

    @ParameterizedTest
    @CsvSource({"true,-,true", "false,+,false"})
    void effectiveOptionWinsOverInputArguments(final String effective, final String sign, final boolean expected) {
        assertEquals(expected, CapabilityDetector.enhancedRedefinitionEnabled(name -> {
            assertEquals("AllowEnhancedClassRedefinition", name);
            return effective;
        }, () -> List.of("-XX:" + sign + "AllowEnhancedClassRedefinition")));
    }

    @Test
    void unreadableInputArgumentsMeanDisabled() {
        assertFalse(CapabilityDetector.enhancedRedefinitionEnabled(name -> null, () -> {
            throw new SecurityException("denied");
        }));
    }

    @Test
    void aRuntimeWithoutTheManagementModuleMeansDisabled() {
        assertFalse(CapabilityDetector.enhancedRedefinitionEnabled(name -> null, () -> {
            throw new NoClassDefFoundError("java/lang/management/ManagementFactory");
        }));
    }

    @Test
    void readsEffectiveOptionsOfThisVirtualMachine() {
        assertNotNull(CapabilityDetector.effectiveVmOption("MaxHeapSize"));
        assertNull(CapabilityDetector.effectiveVmOption("TriumphUnknownOption"));
    }
}
