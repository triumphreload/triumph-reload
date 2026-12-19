package tools.jackson.databind.ser.extension;

/** Application extension in a Jackson-prefixed package, not a stock implementation. */
public final class RetainingSerializer extends tools.jackson.databind.ValueSerializer<Object> {
    private final tools.jackson.databind.ObjectWriter retained;

    public RetainingSerializer(final tools.jackson.databind.ObjectWriter retained) { this.retained = retained; }

    @Override public void serialize(final Object value, final tools.jackson.core.JsonGenerator generator,
        final tools.jackson.databind.SerializationContext context) {
        throw new AssertionError("extension serializer must not execute: " + retained.getClass());
    }
}
