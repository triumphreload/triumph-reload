package org.springframework.reload;

/**
 * Framework superclass whose constructor appends an {@code Object} alias of {@code this}.
 */
public class FrameworkReturnedAliasConstructor {
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkReturnedAliasConstructor() {
        cached = new StringBuilder().append(alias()).toString();
    }

    private Object alias() {
        return this;
    }
}
