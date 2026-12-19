package com.triumphinteractive.reload.verify;

import java.lang.instrument.Instrumentation;

/**
 * Minimal agent used only to obtain an {@link Instrumentation} handle so the
 * verification harness can call {@code redefineClasses} directly.
 */
public final class ProbeAgent {

    private static volatile Instrumentation instrumentation;

    private ProbeAgent() {
    }

    public static void premain(String args, Instrumentation inst) {
        instrumentation = inst;
    }

    public static Instrumentation instrumentation() {
        return instrumentation;
    }
}
