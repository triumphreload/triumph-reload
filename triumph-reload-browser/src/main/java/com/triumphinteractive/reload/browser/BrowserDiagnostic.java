package com.triumphinteractive.reload.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One compiler diagnostic shown in the browser overlay.
 *
 * @param file source filename
 * @param line 1-based line, or 0 when the compiler did not report one
 * @param message compiler message
 */
public record BrowserDiagnostic(String file, int line, String message) {
    private static final Pattern DIAGNOSTIC = Pattern.compile(
        "([^\\\\/:*?\"<>|\\r\\n]+\\.(?:java|groovy|kt)):\\s*(\\d+):\\s*(?:(?:error|warning|note|other):\\s*)?(.*)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern GROOVY_LOCATION = Pattern.compile("\\s*@ line \\d+, column \\d+\\.?\\s*$");

    /**
     * Parses Java and Groovy diagnostic lines out of a reload failure detail.
     *
     * <p>Java lines look like {@code Foo.java:12: error: message}. Groovy lines look like
     * {@code Foo.groovy: 12: unexpected token}. Unparsed text becomes one unknown diagnostic so
     * the overlay still has something to show.</p>
     *
     * @param detail failure detail, or null
     * @return at least one diagnostic when the detail is non-blank
     */
    public static List<BrowserDiagnostic> parse(final String detail) {
        final List<BrowserDiagnostic> diagnostics = new ArrayList<>();
        if (detail == null || detail.isBlank()) {
            return List.of(new BrowserDiagnostic("<unknown>", 0, "Reload failed."));
        }
        for (final String rawLine : detail.split("\\R")) {
            final String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            final Matcher matcher = DIAGNOSTIC.matcher(line);
            if (!matcher.find()) {
                continue;
            }
            final int reportedLine = Integer.parseInt(matcher.group(2));
            String message = matcher.group(3) == null ? "" : matcher.group(3).trim();
            message = GROOVY_LOCATION.matcher(message).replaceFirst("").trim();
            if (message.isEmpty()) {
                message = "compilation failed";
            }
            diagnostics.add(new BrowserDiagnostic(matcher.group(1), Math.max(0, reportedLine), message));
        }
        if (diagnostics.isEmpty()) {
            final String first = detail.strip().split("\\R", 2)[0].trim();
            diagnostics.add(new BrowserDiagnostic("<unknown>", 0, first.isEmpty() ? "Reload failed." : first));
        }
        return List.copyOf(diagnostics);
    }
}
