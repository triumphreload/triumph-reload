package org.springframework.reload;

/**
 * Framework superclass whose {@code prepare} stores {@code toString()}.
 * The overriding subclass calls this implementation with {@code invokespecial}.
 */
public class FrameworkPrepareParent {
    protected String cached;

    protected void prepare() {
        cached = toString();
    }
}
