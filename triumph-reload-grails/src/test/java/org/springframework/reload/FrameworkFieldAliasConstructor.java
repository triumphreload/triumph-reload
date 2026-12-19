package org.springframework.reload;

/**
 * Framework superclass whose constructor stores {@code this} in an object field and appends that field.
 */
public class FrameworkFieldAliasConstructor {
    public Object peer;
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkFieldAliasConstructor() {
        peer = this;
        cached = new StringBuilder().append(peer).toString();
    }
}
