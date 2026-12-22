package com.triumphinteractive.reload.agent;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;
import com.sun.management.HotSpotDiagnosticMXBean;

/**
 * Detects standard and explicitly enabled enhanced class-redefinition support.
 */
public final class CapabilityDetector {
    private static final String ENHANCED_REDEFINITION_OPTION = "AllowEnhancedClassRedefinition";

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
     * a runtime that implements it. A later {@code -XX:-} argument turns it off again.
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
        return enhancedRedefinitionEnabled(CapabilityDetector::effectiveVmOption,
            () -> ManagementFactory.getRuntimeMXBean().getInputArguments());
    }

    /**
     * Decides whether the opt-in flag is on. The value that the VM really uses wins. Without it, the last
     * matching argument wins, as it does in the VM itself.
     *
     * @param effectiveOption effective value of a VM option by name, or null where it cannot be read
     * @param inputArguments JVM input arguments in command-line order
     */
    static boolean enhancedRedefinitionEnabled(
        final Function<String, String> effectiveOption,
        final Supplier<List<String>> inputArguments
    ) {
        final String effective = effectiveOption.apply(ENHANCED_REDEFINITION_OPTION);
        if (effective != null) {
            return Boolean.parseBoolean(effective);
        }
        boolean enabled = false;
        try {
            for (final String argument : inputArguments.get()) {
                if (argument.equals("-XX:+" + ENHANCED_REDEFINITION_OPTION)) {
                    enabled = true;
                } else if (argument.equals("-XX:-" + ENHANCED_REDEFINITION_OPTION)) {
                    enabled = false;
                }
            }
        } catch (final SecurityException | LinkageError unavailable) {
            // A runtime image can lack java.management.
            return false;
        }
        return enabled;
    }

    /** Reads a VM option, or returns null when this VM does not know it or has no HotSpot diagnostics. */
    static String effectiveVmOption(final String name) {
        try {
            final HotSpotDiagnosticMXBean diagnostics =
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            return diagnostics == null ? null : diagnostics.getVMOption(name).getValue();
        } catch (final RuntimeException | LinkageError unavailable) {
            // An unknown option is an IllegalArgumentException. A runtime image can lack jdk.management.
            return null;
        }
    }
}
