package com.triumphinteractive.reload.spring;

/** Ends a restart that nobody waits for any more, or an application that such a restart started. */
final class RestartCancelledException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    RestartCancelledException(final String message) {
        super(message);
    }
}
