package org.springframework.reload;

/**
 * Framework superclass whose final instance method calls a protected method an application can override.
 */
public class FrameworkFinalCallback {
    protected String cached;

    public final void seal() {
        remember();
    }

    protected void remember() {
    }
}
