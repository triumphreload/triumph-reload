package org.springframework.reload;

/**
 * Framework superclass whose {@code afterPropertiesSet} stores a static call that receives {@code this}.
 */
public class FrameworkValueOfLifecycle {
    protected String cached;

    public void afterPropertiesSet() {
        cached = String.valueOf(this);
    }
}
