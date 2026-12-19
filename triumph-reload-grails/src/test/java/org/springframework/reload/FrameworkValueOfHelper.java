package org.springframework.reload;

/**
 * Framework superclass whose lifecycle root reaches a helper that passes {@code this} to a static call.
 */
public class FrameworkValueOfHelper {
    protected String cached;

    public void afterPropertiesSet() {
        capture();
    }

    private void capture() {
        cached = String.valueOf(this);
    }
}
