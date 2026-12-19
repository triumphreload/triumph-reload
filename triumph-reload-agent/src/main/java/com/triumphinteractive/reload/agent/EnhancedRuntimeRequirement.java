package com.triumphinteractive.reload.agent;

/**
 * Enforces the runtime contract for an actively started Triumph Reload engine.
 * Loading the packaged libraries or agent alone does not activate this check.
 */
public final class EnhancedRuntimeRequirement {
    private EnhancedRuntimeRequirement() {
    }

    /**
     * Requires JBR 21 or 25 with enhanced class redefinition enabled.
     *
     * @throws IllegalStateException when the active process cannot provide the required capability
     */
    public static void requireForActiveReload() {
        requireForDiagnostics(Runtime.version().feature(), CapabilityDetector.detect());
    }

    /**
     * Applies the same requirement to an explicit diagnostic snapshot. This overload exists so
     * tests and runtime diagnostics can exercise the contract without changing process properties.
     *
     * @param javaFeature Java feature version represented by the snapshot
     * @param capabilities detected runtime capabilities
     * @throws IllegalStateException when the snapshot does not satisfy the active runtime contract
     */
    public static void requireForDiagnostics(
        final int javaFeature,
        final RuntimeCapabilities capabilities
    ) {
        if ((javaFeature == 21 || javaFeature == 25) && capabilities.enhancedRedefinitionSupported()) {
            return;
        }
        throw new IllegalStateException(
            "Triumph Reload requires JetBrains Runtime (JBR) 21 or 25 with "
                + "-XX:+AllowEnhancedClassRedefinition when reload is active. Detected Java "
                + javaFeature + ", VM vendor '" + capabilities.vmVendor() + "', VM name '"
                + capabilities.vmName() + "', VM version '" + capabilities.vmVersion() + "'. "
                + "Use the Triumph Gradle plugin with the Foojay toolchain resolver; JBR 21 is the default, "
                + "or select JBR 25 with -Ptriumph.reload.jbr-version=25. Do not remove the enhanced-redefinition flag."
        );
    }
}
