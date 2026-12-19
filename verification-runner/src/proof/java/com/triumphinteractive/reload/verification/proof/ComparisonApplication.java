package com.triumphinteractive.reload.verification.proof;

import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;

/** Launch-only fixture: reports the target VM, prepares the JDWP control, then delegates unchanged. */
public final class ComparisonApplication {
    private ComparisonApplication() {
    }

    public static void main(final String[] args) throws Throwable {
        System.out.println("comparison.vm=" + System.getProperty("java.vm.name") + ";"
            + System.getProperty("java.vm.version") + ";java=" + System.getProperty("java.runtime.version")
            + ";vendor=" + System.getProperty("java.vendor"));
        System.out.println("comparison.flags=" + ManagementFactory.getRuntimeMXBean().getInputArguments());
        System.out.println("comparison.enhanced=" + ManagementFactory.getPlatformMXBean(
            com.sun.management.HotSpotDiagnosticMXBean.class).getVMOption("AllowEnhancedClassRedefinition").getValue());
        System.out.println("comparison.tieredStopAtLevel=" + ManagementFactory.getPlatformMXBean(
            com.sun.management.HotSpotDiagnosticMXBean.class).getVMOption("TieredStopAtLevel").getValue());
        System.out.println("comparison.control.loaded=" + new PlainControl().value());
        if (Boolean.getBoolean("triumph.comparison.native")) {
            verifyNativeIsolation(ManagementFactory.getRuntimeMXBean().getInputArguments(),
                devtoolsPresent());
            System.out.println("comparison.nativeIsolation=verified");
        }
        if (Boolean.getBoolean("triumph.comparison.devtools")) {
            verifyDevToolsIsolation(ManagementFactory.getRuntimeMXBean().getInputArguments(), devtoolsPresent());
            System.out.println("comparison.devtoolsIsolation=verified");
        }
        try {
            Class.forName(System.getProperty("triumph.comparison.application")).getMethod("main", String[].class)
                .invoke(null, (Object) args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    static void verifyNativeIsolation(final java.util.List<String> arguments, final boolean devtools) {
        if (devtools || arguments.stream().anyMatch(argument -> argument.startsWith("-javaagent:")
            || argument.startsWith("-agentlib:") || argument.startsWith("-agentpath:")
            || argument.startsWith("-Xrunjdwp"))) {
            throw new IllegalStateException("Native comparison requires no agents, JDWP, or DevTools");
        }
    }

    static void verifyDevToolsIsolation(final java.util.List<String> arguments, final boolean devtools) {
        verifyNativeIsolation(arguments, false);
        if (!devtools) {
            throw new IllegalStateException("DevTools missing from comparison classpath");
        }
    }

    private static boolean devtoolsPresent() {
        try {
            Class.forName("org.springframework.boot.devtools.restart.Restarter", false,
                ComparisonApplication.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException absent) {
            return false;
        }
    }

    public static final class PlainControl {
        public int value() {
            return 1;
        }
    }
}
