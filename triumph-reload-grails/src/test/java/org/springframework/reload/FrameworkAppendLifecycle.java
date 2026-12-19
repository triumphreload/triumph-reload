package org.springframework.reload;

/**
 * Framework superclass whose {@code afterPropertiesSet} passes {@code this} to a method on another object.
 */
public class FrameworkAppendLifecycle {
    protected String cached;

    public void afterPropertiesSet() {
        cached = new StringBuilder().append(this).toString();
    }
}
