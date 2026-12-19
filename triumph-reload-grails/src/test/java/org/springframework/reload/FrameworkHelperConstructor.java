package org.springframework.reload;

/**
 * Framework superclass whose constructor reaches an application method through two instance helpers.
 */
public class FrameworkHelperConstructor {
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkHelperConstructor() {
        prepare();
    }

    protected void prepare() {
        initialize();
    }

    protected void initialize() {
        cached = message();
    }

    protected String message() {
        return "framework";
    }
}
