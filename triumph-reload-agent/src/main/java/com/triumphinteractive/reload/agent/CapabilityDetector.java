package com.triumphinteractive.reload.agent;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.util.Locale;

/**
 * Detects standard and explicitly enabled enhanced class-redefinition support.
 */
public final class CapabilityDetector {
    private static final String ENHANCED_REDEFINITION_FLAG = "-XX:+AllowEnhancedClassRedefinition";

    private CapabilityDetector() {
    }

    /**
     * Detects capabilities from the instrumentation installed in this process, if any.
     *
     * @return a complete capability snapshot
     */
    public static RuntimeCapabilities detect() {
        return detect(InstrumentationHolder.get().orElse(null));
    }

    /**
     * Detects runtime capabilities without assuming a vendor-specific VM is present.
     *
     * @param instrumentation instrumentation service, or {@code null} when no agent is attached
     * @return a complete capability snapshot
     */
    public static RuntimeCapabilities detect(final Instrumentation instrumentation) {
        final String vmName = System.getProperty("java.vm.name", "unknown");
        final String vmVendor = System.getProperty("java.vm.vendor", "unknown");
        final String vmVersion = System.getProperty("java.vm.version", "unknown");
        return new RuntimeCapabilities(
            instrumentation != null && instrumentation.isRedefineClassesSupported(),
            instrumentation != null && instrumentation.isRetransformClassesSupported(),
            hasEnhancedRedefinition(vmName, vmVendor), vmName, vmVendor, vmVersion);
    }

    /**
     * A JetBrains Runtime signature may appear in either the vendor or the name property. A stock
     * JBR build reports {@code java.vm.name = OpenJDK 64-Bit Server VM} and only differs in
     * {@code java.vm.vendor}, so requiring both would be a false negative. The opt-in flag, not the
     * vendor string, is the authoritative gate: enhanced redefinition is inactive without it even on
     * a runtime that implements it.
     */
    private static boolean hasEnhancedRedefinition(final String vmName, final String vmVendor) {
        final String normalizedName = vmName.toLowerCase(Locale.ROOT);
        final String normalizedVendor = vmVendor.toLowerCase(Locale.ROOT);
        final boolean jetBrainsRuntime = normalizedVendor.contains("jetbrains")
            || normalizedName.contains("jetbrains")
            || normalizedName.contains("jbr");
        if (!jetBrainsRuntime) {
            return false;
        }
        try {
            return ManagementFactory.getRuntimeMXBean().getInputArguments().contains(ENHANCED_REDEFINITION_FLAG);
        } catch (final SecurityException ignored) {
            return false;
        }
    }
}
