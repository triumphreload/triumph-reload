package org.springframework.reload;

/**
 * Framework superclass whose constructor passes {@code this} to a method on another object.
 */
public class FrameworkAppendConstructor {
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkAppendConstructor() {
        cached = new StringBuilder().append(this).toString();
    }
}
