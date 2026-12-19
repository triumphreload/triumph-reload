package com.fasterxml.jackson.databind.ser.extension;

/** Application extension in a Jackson-prefixed package, not a stock implementation. */
public final class RetainingSerializer extends com.fasterxml.jackson.databind.JsonSerializer<Object> {
    private final com.fasterxml.jackson.databind.ObjectWriter retained;

    public RetainingSerializer(final com.fasterxml.jackson.databind.ObjectWriter retained) { this.retained = retained; }

    @Override public void serialize(final Object value, final com.fasterxml.jackson.core.JsonGenerator generator,
        final com.fasterxml.jackson.databind.SerializerProvider provider) {
        throw new AssertionError("extension serializer must not execute: " + retained.getClass());
    }
}
