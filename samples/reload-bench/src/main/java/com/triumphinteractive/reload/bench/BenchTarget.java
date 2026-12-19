package com.triumphinteractive.reload.bench;

/** A minimal target whose method body is redefined during the reload benchmark. */
public final class BenchTarget {
    /** Returns the value installed by the current method body. */
    public int value() {
        return 0;
    }
}
