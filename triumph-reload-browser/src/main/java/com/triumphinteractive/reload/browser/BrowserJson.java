package com.triumphinteractive.reload.browser;

import java.util.List;

/**
 * Tiny JSON encoder for browser event payloads. Avoids a parser dependency on the reload path.
 */
public final class BrowserJson {
    private static final int MAX_DIAGNOSTICS = 20;
    private static final int MAX_MESSAGE = 500;

    private BrowserJson() {
    }

    /**
     * Quotes a string as a JSON string literal, including the surrounding quotes.
     *
     * @param value raw text, or null
     * @return a JSON string
     */
    public static String quote(final String value) {
        final String text = value == null ? "" : value;
        final StringBuilder json = new StringBuilder(text.length() + 2);
        json.append('"');
        for (int index = 0; index < text.length(); index++) {
            final char character = text.charAt(index);
            switch (character) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                case '<' -> json.append("\\u003c");
                default -> {
                    if (character < 0x20) {
                        json.append("\\u00");
                        json.append(Character.forDigit((character >> 4) & 0xF, 16));
                        json.append(Character.forDigit(character & 0xF, 16));
                    } else {
                        json.append(character);
                    }
                }
            }
        }
        json.append('"');
        return json.toString();
    }

    /**
     * Builds the reload event payload.
     *
     * @param tier applied tier name
     * @return JSON object
     */
    public static String reload(final String tier) {
        return "{\"tier\":" + quote(tier) + ",\"applied\":true}";
    }

    /**
     * Builds the stylesheet hot-swap payload.
     *
     * @param files stylesheet filenames
     * @return JSON object
     */
    public static String stylesheets(final List<String> files) {
        final StringBuilder json = new StringBuilder("{\"files\":[");
        for (int index = 0; index < files.size(); index++) {
            if (index > 0) {
                json.append(',');
            }
            json.append(quote(files.get(index)));
        }
        json.append("]}");
        return json.toString();
    }

    /**
     * Builds the compile-error overlay payload.
     *
     * @param lastGood last successful tier, or {@code none}
     * @param message summary message
     * @param diagnostics parsed compiler diagnostics
     * @return JSON object
     */
    public static String error(
        final String lastGood,
        final String message,
        final List<BrowserDiagnostic> diagnostics
    ) {
        final StringBuilder json = new StringBuilder();
        json.append("{\"lastGood\":").append(quote(lastGood));
        json.append(",\"message\":").append(quote(limit(message)));
        json.append(",\"diagnostics\":[");
        final int count = Math.min(diagnostics.size(), MAX_DIAGNOSTICS);
        for (int index = 0; index < count; index++) {
            if (index > 0) {
                json.append(',');
            }
            final BrowserDiagnostic diagnostic = diagnostics.get(index);
            json.append("{\"file\":").append(quote(diagnostic.file()));
            json.append(",\"line\":").append(Math.max(0, diagnostic.line()));
            json.append(",\"message\":").append(quote(limit(diagnostic.message())));
            json.append('}');
        }
        json.append("]}");
        return json.toString();
    }

    private static String limit(final String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_MESSAGE ? value : value.substring(0, MAX_MESSAGE);
    }
}
