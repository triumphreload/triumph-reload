package org.springframework.reload;

/**
 * Framework superclass whose constructor stores a static call that receives {@code this}.
 */
public class FrameworkValueOfConstructor {
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkValueOfConstructor() {
        cached = String.valueOf(this);
    }
}
