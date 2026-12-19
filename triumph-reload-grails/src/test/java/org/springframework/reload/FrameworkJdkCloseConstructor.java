package org.springframework.reload;

import java.io.IOException;
import java.nio.channels.spi.AbstractInterruptibleChannel;

/**
 * Framework superclass whose constructor calls final JDK {@code close()}, which calls
 * overridable {@code implCloseChannel()}.
 */
public class FrameworkJdkCloseConstructor extends AbstractInterruptibleChannel {
    protected String cached;

    @SuppressWarnings("this-escape")
    public FrameworkJdkCloseConstructor() {
        try {
            close();
        } catch (final IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Override
    protected void implCloseChannel() {
    }
}
