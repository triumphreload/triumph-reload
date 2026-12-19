package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ProbeOutputValidator {
    private static final String VERDICT = "VERDICT: engine routing behaved as detected capability requires";
    private static final Pattern SOURCE_KEY = Pattern.compile("System\\.out\\.println\\(\\\"([A-Za-z][A-Za-z0-9.]*)[= :]" );
    private static final Pattern STRUCTURED_OUTPUT = Pattern.compile("[a-z][A-Za-z0-9.]*[= ].*");
    private static final Map<String, Pattern> STOCK_LINES = Map.of(
        "vm.vendor", Pattern.compile("vm\\.vendor=.+"),
        "vm.version", Pattern.compile("vm\\.version=.+"),
        "enhancedRedefinitionSupported", Pattern.compile("enhancedRedefinitionSupported=false"),
        "before", Pattern.compile("before=v1"),
        "outcome", Pattern.compile("outcome tier=CONTEXT_REBUILD applied=false detail=.+"),
        "after", Pattern.compile("after=v1"),
        "origin", Pattern.compile("origin=constructed-before-redefinition"),
        "preservedState", Pattern.compile("preservedState=7:preserved-object:preserved-array"),
        "VERDICT", Pattern.compile(Pattern.quote(VERDICT)));
    private static final Map<String, Pattern> ENHANCED_LINES = Map.ofEntries(
        Map.entry("vm.vendor", Pattern.compile("vm\\.vendor=.+")),
        Map.entry("vm.version", Pattern.compile("vm\\.version=.+")),
        Map.entry("enhancedRedefinitionSupported", Pattern.compile("enhancedRedefinitionSupported=true")),
        Map.entry("before", Pattern.compile("before=v1")),
        Map.entry("outcome", Pattern.compile("outcome tier=IN_PLACE_ENHANCED applied=true detail=.+")),
        Map.entry("after", Pattern.compile("after=v2-enhanced")),
        Map.entry("origin", Pattern.compile("origin=constructed-before-redefinition")),
        Map.entry("preservedState", Pattern.compile("preservedState=7:preserved-object:preserved-array")),
        Map.entry("addedMethod", Pattern.compile("addedMethod=added-method-is-live")),
        Map.entry("addedDefaults", Pattern.compile("addedDefaults=0:null:null")),
        Map.entry("parameterMethod", Pattern.compile("parameterMethod=object:9:array")),
        Map.entry("voidMethod", Pattern.compile("voidMethod=0:void-updated-object:null")),
        Map.entry("staticMethod", Pattern.compile("staticMethod=11:static-object")),
        Map.entry("VERDICT", Pattern.compile(Pattern.quote(VERDICT))));

    private ProbeOutputValidator() {
    }

    static boolean isValid(String output, boolean expectEnhanced, Path harness) throws IOException {
        return isValid(output, expectEnhanced, Files.readString(harness, StandardCharsets.UTF_8));
    }

    static boolean isValid(String output, boolean expectEnhanced, String harnessSource) {
        List<String> lines = output.lines().filter(line -> !line.isBlank()).toList();
        Map<String, Pattern> expected = expectEnhanced ? ENHANCED_LINES : STOCK_LINES;
        Set<String> sourceKeys = sourceKeys(harnessSource);
        if (!sourceKeys.equals(ENHANCED_LINES.keySet()) || !sourceKeys.containsAll(expected.keySet()) || lines.isEmpty()
            || !VERDICT.equals(lines.getLast())) {
            return false;
        }
        Map<String, List<String>> observed = new LinkedHashMap<>();
        for (String line : lines) {
            String key = structuredKey(line, sourceKeys);
            if (key != null) {
                observed.computeIfAbsent(key, ignored -> new java.util.ArrayList<>()).add(line);
            } else if (STRUCTURED_OUTPUT.matcher(line).matches()) {
                observed.computeIfAbsent("unexpected", ignored -> new java.util.ArrayList<>()).add(line);
            }
        }
        return observed.keySet().equals(expected.keySet())
            && observed.values().stream().allMatch(values -> values.size() == 1)
            && expected.entrySet().stream().allMatch(entry -> entry.getValue().matcher(observed.get(entry.getKey()).getFirst()).matches());
    }

    private static Set<String> sourceKeys(String source) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        Matcher matcher = SOURCE_KEY.matcher(source);
        while (matcher.find()) {
            keys.add(matcher.group(1));
        }
        return Set.copyOf(keys);
    }

    private static String structuredKey(String line, Set<String> sourceKeys) {
        for (String key : sourceKeys) {
            if (line.startsWith(key + "=") || line.startsWith(key + " ") || line.startsWith(key + ":")) {
                return key;
            }
        }
        return null;
    }
}
