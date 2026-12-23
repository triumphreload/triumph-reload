package com.triumphinteractive.reload.engine;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Collects the warnings of one class while a test runs. */
final class WarningCapture extends Handler implements AutoCloseable {
    private final Logger logger;
    private final List<String> messages = new CopyOnWriteArrayList<>();

    WarningCapture(final Class<?> source) {
        logger = Logger.getLogger(source.getName());
        logger.addHandler(this);
    }

    long count(final String text) {
        return messages.stream().filter(message -> message.contains(text)).count();
    }

    List<String> messages() {
        return List.copyOf(messages);
    }

    @Override
    public void publish(final LogRecord record) {
        if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            messages.add(String.valueOf(record.getMessage()));
        }
    }

    @Override
    public void flush() {
        // Nothing is buffered.
    }

    @Override
    public void close() {
        logger.removeHandler(this);
    }
}
