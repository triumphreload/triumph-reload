package org.springframework.reload;

/**
 * Framework superclass whose constructor stores {@code this} in an {@code Object}
 * field and invokes {@code toString} on that field.
 */
public class FrameworkUnknownReceiverConstructor {
    public Object peer;
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkUnknownReceiverConstructor() {
        peer = this;
        cached = peer.toString();
    }
}
