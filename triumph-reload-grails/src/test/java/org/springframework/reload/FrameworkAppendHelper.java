package org.springframework.reload;

/**
 * Framework superclass whose constructor helper passes {@code this} to a method on another object.
 */
public class FrameworkAppendHelper {
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkAppendHelper() {
        capture();
    }

    private void capture() {
        cached = new StringBuilder().append(this).toString();
    }
}
