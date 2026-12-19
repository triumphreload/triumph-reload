package com.triumphinteractive.reload.verification.proof;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ComparisonMeasurements {
    private ComparisonMeasurements() {
    }

    record Timings(Double compileMillis, Double applyMillis, Double visibleMillis, Double totalMillis,
                   Double observationMillis, Double rejectionMillis, Double engineMillis, String applyBasis) {
    }

    static Timings timings(final boolean applied, final Double compile, final Double apply,
                           final double elapsed, final double observation, final Double rejection,
                           final Double engine, final String basis) {
        return new Timings(compile, apply, applied ? elapsed : null, applied ? elapsed : null,
            observation, rejection, engine, basis);
    }

    static String outcome(final boolean applied, final String change, final String detail) {
        if (applied) {
            return "applied";
        }
        if (detail.startsWith("run-failed:") || detail.startsWith("did-not-start:")) {
            return "run-failed";
        }
        return "not-supported";
    }

    static String outcomeLabel(final String outcome) {
        return switch (outcome) {
            case "applied" -> "applied";
            case "not-supported" -> "Not supported";
            case "run-failed" -> "Run failed";
            default -> throw new IllegalArgumentException("Unknown outcome " + outcome);
        };
    }

    static int devtoolsRestarts(final String text) {
        return (int) text.lines().filter(line -> line.contains("Restarting due to ")
            || line.contains("Restarting application")).count();
    }

    static String devtoolsDetail(final boolean applied, final String text) {
        final int restarts = devtoolsRestarts(text);
        final boolean failed = !applied && restarts > 0
            && (text.contains("Application run failed") || text.contains("APPLICATION FAILED TO START"));
        return (failed ? "restart-failed" : restarts > 0 ? "devtools-restart" : "no-restart-log")
            + ";devtoolsRestarts=" + restarts;
    }

    static Double duration(final String text, final String expression, final double multiplier) {
        final Matcher matcher = Pattern.compile(expression).matcher(text);
        return matcher.find() ? Double.parseDouble(matcher.group(1)) * multiplier : null;
    }

    static String nativeDetail(final String text) {
        final String evidence = text.lines().filter(line -> line.matches(".*File .+ changed, recompiling\\.\\.\\..*")
            || line.contains("Compilation Error:")).map(ComparisonMeasurements::sanitize)
            .collect(java.util.stream.Collectors.joining(";"));
        if (evidence.contains("Compilation Error:")) {
            return "compile-failed:grails-native;" + evidence;
        }
        return evidence.isEmpty() ? "grails-native-no-recompile-log" : "grails-native-recompile-observed;" + evidence;
    }

    static Double engineMillis(final String text) {
        return duration(text, "\\[triumph] tier=\\w+ applied=true in (\\d+)ms", 1);
    }

    static Double compileMillis(final String text) {
        return duration(text, "compiled \\d+ of \\d+ sources in (\\d+)ms", 1);
    }

    static Double applyMillis(final String text) {
        final Double engine = engineMillis(text);
        if (text.contains("tier=CONTEXT_REBUILD ")) {
            return engine;
        }
        final Double compile = compileMillis(text);
        return engine == null || compile == null ? null : Math.max(0, engine - compile);
    }

    static String applyBasis(final String text) {
        return text.contains("tier=CONTEXT_REBUILD ") ? "rebuild-handler-duration-excludes-compile"
            : "engine-enclosing-total-minus-compile-if-logged";
    }

    static String number(final Double value) {
        return value == null ? "" : String.format(Locale.ROOT, "%.3f", value);
    }

    static String timingCsv(final Timings timing) {
        return String.join(",", number(timing.compileMillis()), number(timing.applyMillis()),
            number(timing.visibleMillis()), number(timing.totalMillis()), number(timing.observationMillis()),
            number(timing.rejectionMillis()), number(timing.engineMillis()), csv(timing.applyBasis()));
    }

    static Double nearestRank(final List<Double> values, final double percentile) {
        if (!(percentile > 0 && percentile <= 1)) {
            throw new IllegalArgumentException("Percentile must be in (0, 1]");
        }
        final List<Double> sorted = values.stream().filter(Objects::nonNull).sorted().toList();
        return sorted.isEmpty() ? null : sorted.get((int) Math.ceil(percentile * sorted.size()) - 1);
    }

    static String distribution(final List<Double> values) {
        final List<Double> present = values.stream().filter(Objects::nonNull).toList();
        return present.isEmpty() ? "" : number(nearestRank(present, 1.0 / present.size())) + "/"
            + number(nearestRank(present, 0.5)) + "/" + number(nearestRank(present, 1))
            + " (n=" + present.size() + ")";
    }

    static String sanitize(final String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("(?i)[a-z]:[\\\\/][^\\s,;\\]\\\"<>]*", "<path>")
            .replaceAll("(?<![a-zA-Z0-9])/(?:home|Users|mnt|tmp|opt|var)/[^\\s,;\\]\\\"<>]*", "<path>")
            .replaceAll("(?i)-Dtriumph\\.proof\\.token=[^,;\\]\\s]+", "<proof-id>")
            .replaceAll("(?i)\\b(?:PASSWORD|TOKEN|SECRET|API[_-]?(?:KEY|TOKEN)|ACCESS[_-]?KEY)\\s*[=:]\\s*\\S+", "<redacted>")
            .replace('\r', ' ').replace('\n', ' ');
    }

    static String csv(final String value) {
        return '"' + sanitize(value).replace("\"", "\"\"") + '"';
    }
}
