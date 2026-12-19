package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Measures Triumph Reload, Grails native reload, JDWP HotSwap on enhanced JBR, and Spring Boot
 * DevTools against the same 50-domain Grails fixture and change set.
 */
@Execution(ExecutionMode.SAME_THREAD)
final class ScaleComparisonProofTest {
    private static final Pattern FULL_COMPILE = Pattern.compile("\\bcompiled ([1-9][0-9]*) of \\1 sources\\b");
    private static final Pattern APPLIED = Pattern.compile("\\[triumph] tier=\\w+ applied=true in \\d+ms");
    private static final Pattern COMPLETION = Pattern.compile(
        "(?:\\[triumph] tier=\\w+ applied=true in \\d+ms|Started \\S+ in [0-9.]+ seconds)[^\\r\\n]*\\R");
    private static final Duration STARTUP = Duration.ofMinutes(4);
    private static final String IN_PLACE = "[triumph] tier=IN_PLACE applied=true";
    private static final String REBUILD = "[triumph] tier=CONTEXT_REBUILD applied=true";
    private static Path classOutput;
    private static Path resourceOutput;
    private static ClasspathSnapshot publishedBaseline;
    private static Path nativeOutput;
    private static boolean nativeOutputExisted;
    private static final String RUN_DATE = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString();
    static final String RUN_NAME = RUN_DATE + "-grails-scale-comparison-" + java.util.UUID.randomUUID();
    private static final Pattern COMPILE_SCOPE = Pattern.compile("\\bcompiled (\\d+) of (\\d+) sources\\b");
    private static String head;

    @BeforeAll
    static void snapshotPublishedOutput() throws Exception {
        if (session()) {
            validateSession(changes(), Integer.parseInt(System.getProperty("triumph.comparisonIterations", "5")),
                Integer.parseInt(System.getProperty("triumph.comparisonWarmups", "1")));
        }
        final Path root = repo();
        head = cleanHead(root);
        classOutput = root.resolve("samples/grails-scale/build/classes/groovy/main");
        resourceOutput = root.resolve("samples/grails-scale/build/resources/main");
        nativeOutput = root.resolve("samples/grails-scale/build/classes/main");
        nativeOutputExisted = Files.exists(nativeOutput);
        // One read-only baseline for all attempts, taken before any external compiler runs.
        // Include both possible application classpaths and the generated native output.
        final Set<String> directories = new LinkedHashSet<>();
        for (final Mode mode : modes()) {
            directories.addAll(List.of(serverClasspath(mode).split(Pattern.quote(File.pathSeparator))));
        }
        directories.add(classOutput.toString());
        directories.add(resourceOutput.toString());
        directories.add(nativeOutput.toString());
        publishedBaseline = ClasspathSnapshot.capture(List.of("-cp", String.join(File.pathSeparator, directories)), root);
    }

    static String cleanHead(final Path root) throws IOException, InterruptedException {
        final String revision = gitOutput(root, "rev-parse", "HEAD").trim();
        if (!revision.matches("[a-f0-9]{40,64}")) {
            throw new IOException("Could not resolve comparison git HEAD");
        }
        // Reports accumulate across slices. Source, fixture and build changes must be committed.
        if (!gitOutput(root, "status", "--porcelain=v1", "--untracked-files=normal", "--", ".",
            ":(exclude)verification/results/**").isBlank()) {
            throw new IOException("Comparison requires a clean checkout outside verification/results");
        }
        return revision;
    }

    private static String gitOutput(final Path root, final String... arguments) throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>(List.of("git", "--no-optional-locks"));
        command.addAll(List.of(arguments));
        final Process git = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        final String output = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (git.waitFor() != 0) {
            throw new IOException("Could not verify comparison checkout");
        }
        return output;
    }

    @AfterAll
    static void releasePublishedOutputSnapshot() {
        publishedBaseline = null;
    }

    @Test
    void comparesReloadModes() throws Exception {
        final List<Row> rows = new ArrayList<>();
        for (final Mode mode : modes()) {
            runMode(mode, rows);
            if (mode == Mode.TRIUMPH) {
                for (final Change change : changes()) {
                    if (change.triumphExpect != TriumphExpect.NONE) {
                        assertTriumph(rows, change.id);
                    }
                }
            }
        }
        writeReport(rows);
        if (modes().contains(Mode.DEVTOOLS) && changes().stream().anyMatch(c -> c.id.equals("controller-body"))) {
            final List<Row> devToolsBody = samples(rows, Mode.DEVTOOLS, "controller-body");
            assertTrue(devToolsBody.size() == iterations() * steps().size()
                    && devToolsBody.stream().allMatch(row -> row.applied && row.samePid && !row.sameIdentity),
                "DevTools controller-body did not restart with a new controller identity on every iteration");
        }
    }

    private static void runMode(final Mode mode, final List<Row> rows) throws Exception {
        final int total = warmups() + iterations();
        for (final Change change : changes()) {
            for (int attempt = 1; attempt <= total; attempt++) {
                final int iteration = attempt - warmups();
                final List<Row> measured = new ArrayList<>();
                String step = steps().getFirst();
                try (ProofGroovyCompiler compiler = mode.externalCompiler()
                    ? new ProofGroovyCompiler(repo(), classOutput, resourceOutput) : null) {
                    try {
                        Double baselineCompileMillis = null;
                        Long baselineDaemonPid = null;
                        if (compiler != null) {
                            compiler.prepare();
                            final long baselineStarted = System.nanoTime();
                            final String warmed = compiler.baseline(uniqueSources(change.mutations));
                            baselineCompileMillis = (System.nanoTime() - baselineStarted) / 1_000_000.0;
                            assertTrue(warmed.equals("compiled") || warmed.equals("resource-copied"), "Baseline compiler warmup failed: " + warmed);
                            requireIncrementalScope(change.id, warmed, compiler.compileScope());
                            baselineDaemonPid = compiler.daemonPid();
                            System.out.printf("baseline %s %s #%d compileMillis=%.3f daemonPid=%d%n",
                                mode, change.id, iteration, baselineCompileMillis, baselineDaemonPid);
                        }
                        final String baselineScope = compiler == null ? "" : compiler.compileScope();
                        final int debugPort = ReloadProofServer.freePort();
                        System.out.printf("starting %s %s #%d/%d%n", mode, change.id, iteration, total);
                        final ReloadProofServer server = start(mode, debugPort);
                        try (server;
                             JdiHotSwap hotSwap = mode == Mode.HOTSWAP ? JdiHotSwap.attach("127.0.0.1", debugPort) : null) {
                            final String vm = server.logs().lines().filter(line -> line.startsWith("comparison."))
                                .collect(java.util.stream.Collectors.joining(";"));
                            assertTrue(vm.contains("comparison.enhanced=true"), "Enhanced redefinition flag is not effective");
                            if (optimizedLaunch()) {
                                assertTrue(List.of(vm.split(";")).contains("comparison.tieredStopAtLevel=1"),
                                    "Target VM did not use TieredStopAtLevel=1");
                            }
                            assertTrue(vm.contains("comparison.grailsNativeReload=" + mode.nativeReload()),
                                "Grails native reload must be runtime-verified " + mode.nativeReload() + " before measurement");
                            if (mode == Mode.GRAILS_NATIVE) {
                                assertTrue(vm.contains("comparison.nativeIsolation=verified"),
                                    "Native mode must run without javaagents, JDWP, or DevTools");
                            }
                            if (mode.devtools()) {
                                assertTrue(vm.contains("comparison.devtoolsIsolation=verified")
                                    && vm.contains("comparison.devtoolsRestartLoader=verified"),
                                    "DevTools must load the application without agents or JDWP");
                            }
                            final List<Change> edits = session()
                                ? change.sessionEdits(http(server, change.probe)) : List.of(change);
                            for (final Change edit : edits) {
                                step = steps().get(measured.size());
                                if (session()) {
                                    System.out.printf("session %s %s %s%n", mode, change.id, step);
                                }
                                final Row row = runChange(mode, server, hotSwap, compiler, edit, iteration, step);
                                row.sessionStep = step;
                                if (measured.isEmpty()) {
                                    row.baselineScope = baselineScope;
                                    row.baselineCompileMillis = baselineCompileMillis;
                                }
                                if (compiler != null) {
                                    row.compilerDaemonPid = compiler.daemonPid();
                                    assertTrue(row.compilerDaemonPid == null || row.compilerDaemonPid.equals(baselineDaemonPid),
                                        "Baseline and measured compilation must reuse the owned Gradle daemon");
                                }
                                row.vm = vm;
                                row.nativeReload = mode.nativeReload();
                                measured.add(row);
                                // A failed forward edit cannot establish the reverse step's baseline.
                                if (session() && !row.applied) {
                                    break;
                                }
                                if (session()) {
                                    assertTrue(row.samePid, "Application process changed during " + step);
                                    if (mode == Mode.TRIUMPH) {
                                        assertTrue(row.sameIdentity && row.stability.postFirstMatchFailures() == 0
                                            && (change.triumphExpect != TriumphExpect.IN_PLACE
                                                || row.detail.contains(IN_PLACE) && row.detail.endsWith(";batches=1")),
                                            "Expected uninterrupted in-place session step " + step + " for " + change.id);
                                    }
                                }
                            }
                            // Keep the practice redefinition after the entire measured session.
                            if (hotSwap != null) {
                                final String control = hotSwap.enhancedControl();
                                measured.forEach(row -> row.control = control);
                            }
                        }
                    } finally {
                        restorePublishedOutput();
                    }
                    assertTrue(head.equals(cleanHead(repo())), "Comparison checkout changed during measurement");
                } catch (Exception | AssertionError failure) {
                    if (!measured.isEmpty() && measured.getLast().sessionStep.equals(step)) {
                        measured.removeLast();
                    }
                    rows.addAll(measured);
                    final Row failed = row(mode, change, ComparisonVisibility.empty(), false, false, 0,
                        "run-failed:" + failure.getClass().getSimpleName() + ":"
                            + snippet(ProofGroovyCompiler.sanitizeDiagnostic(String.valueOf(failure.getMessage()))), iteration);
                    failed.sessionStep = step;
                    rows.add(failed);
                    writeReport(rows);
                    throw failure;
                }
                rows.addAll(measured);
                writeReport(rows);
                if (mode == Mode.TRIUMPH && change.triumphExpect != TriumphExpect.NONE) {
                    assertTrue(measured.size() == steps().size() && measured.stream().allMatch(row -> row.applied),
                        "No stable HTTP response for " + change.id + " " + step);
                }
            }
        }
    }

    private static boolean optimizedLaunch() {
        return Boolean.getBoolean("triumph.comparisonOptimizedLaunch");
    }

    private static boolean session() {
        return Boolean.getBoolean("triumph.comparisonSession");
    }

    private static List<String> steps() {
        return session() ? List.of("1-forward", "2-reverse", "3-forward") : List.of("");
    }

    private static int iterations() {
        final String configured = System.getProperty("triumph.comparisonIterations", "5");
        return Math.max(1, Integer.parseInt(configured));
    }

    private static int warmups() {
        return Math.max(0, Integer.getInteger("triumph.comparisonWarmups", 1));
    }

    private static List<Mode> modes() {
        return selections("triumph.comparisonModes", "TRIUMPH,GRAILS_NATIVE,HOTSWAP,DEVTOOLS,DEVTOOLS_BOOTRUN").stream()
            .map(Mode::valueOf).toList();
    }

    private static List<String> selections(final String property, final String fallback) {
        return Stream.of(System.getProperty(property, fallback).split(","))
            .map(String::trim).filter(value -> !value.isEmpty()).distinct().toList();
    }

    private static Row runChange(
        final Mode mode,
        final ReloadProofServer server,
        final JdiHotSwap hotSwap,
        final ProofGroovyCompiler compiler,
        final Change change,
        final int iteration,
        final String step
    ) throws Exception {
        final String beforeProbe = ready(server, change);
        final String beforePid = json(beforeProbe, "pid");
        final String beforeIdentity = json(beforeProbe, "probeControllerIdentity");
        final ProbeResponse baseline = http(server, change.probe);
        assertTrue(change.before.test(baseline),
            change.id + " baseline was not visible: " + snippet(baseline.body()));
        String detail = "";
        boolean applied = false;
        String afterPid = beforePid;
        String afterIdentity = beforeIdentity;
        final int logOffset = server.logLength();
        long started = System.nanoTime();
        Double compileMillis = null;
        Double applyMillis = null;
        Double rejectionMillis = null;
        Double engineMillis = null;
        String applyBasis = "unavailable";
        java.util.concurrent.FutureTask<Outcome> visibility = null;
        Thread observer = null;
        ComparisonVisibility stability = ComparisonVisibility.empty();
        final ComparisonCpu.Summary load;
        try (var cpu = new ComparisonCpu(compiler == null ? null : compiler.daemonPid())) {
            cpu.requireOwned(Long.parseLong(beforePid));
            final var sourceStarted = new java.util.concurrent.CompletableFuture<Long>();
            final var publicationCompleted = new java.util.concurrent.CompletableFuture<Long>();
            visibility = new java.util.concurrent.FutureTask<>(() ->
                waitFor(server, change, mode, logOffset, sourceStarted.get(), publicationCompleted, baseline));
            observer = Thread.ofPlatform().daemon(true).name("comparison-http-observer").start(visibility);
            started = applyMutations(server, change.mutations, sourceStarted);
            if (mode.externalCompiler()) {
                final long compileStarted = System.nanoTime();
                final String compiled = compiler.publish(uniqueSources(change.mutations));
                compileMillis = (System.nanoTime() - compileStarted) / 1_000_000.0;
                requireIncrementalScope(change.id, compiled, compiler.compileScope());
                detail = compiled;
            }
            if (mode == Mode.HOTSWAP && change.hotSwapClass && !change.binaryNames.isEmpty()) {
                if (hotSwap == null) {
                    throw new IllegalStateException("JDWP session missing");
                } else if ("compiled".equals(detail)) {
                    detail = hotSwap.redefineChangedFrom(classOutput, compiler.changedClasses());
                    final Double redefineMillis = hotSwap.lastRedefineMillis();
                    if (detail.contains("rejected") || detail.contains("no-loaded-class")
                        || detail.startsWith("compile") || detail.contains("jvm-hotswap")) {
                        rejectionMillis = detail.contains("rejected:") ? redefineMillis : null;
                        applyBasis = "jdwp-rejected";
                    } else {
                        applyMillis = redefineMillis;
                        applyBasis = "jdwp-redefineClasses";
                    }
                }
            }
            if (mode.externalCompiler()) {
                publicationCompleted.complete(System.nanoTime() - started);
            }
            final Outcome outcome = visibility.get(ComparisonVisibility.MAX_OBSERVATION.plusSeconds(10).toMillis(),
                java.util.concurrent.TimeUnit.MILLISECONDS);
            applied = outcome.matched;
            stability = outcome.stability;
            final String afterProbe = applied
                ? verifyDatabaseProbe(server, change, baseline)
                : identityBody(server, outcome);
            afterPid = json(afterProbe, "pid");
            afterIdentity = json(afterProbe, "probeControllerIdentity");
            if (mode == Mode.TRIUMPH) {
                detail = classifyTriumph(server, logOffset, change, cpu);
                if (applied && change.id.equals("gorm-service-add-finder")) {
                    assertTrue(detail.contains("tier=IN_PLACE_ENHANCED applied=true"), detail);
                    assertEquals(json(beforeProbe, "customerServiceIdentity"), json(afterProbe, "customerServiceIdentity"),
                        "Enhanced finder must still execute on the original service bean");
                }
                compileMillis = ComparisonMeasurements.compileMillis(detail);
                engineMillis = ComparisonMeasurements.engineMillis(detail);
                applyMillis = ComparisonMeasurements.applyMillis(detail);
                applyBasis = ComparisonMeasurements.applyBasis(detail);
            } else if (mode == Mode.GRAILS_NATIVE) {
                detail = ComparisonMeasurements.nativeDetail(server.logsFrom(logOffset));
                applyBasis = "grails-native-no-phase-duration-log";
            } else if (mode.devtools()) {
                final String suffix = server.logsFrom(logOffset);
                detail = ComparisonMeasurements.devtoolsDetail(applied, suffix);
                if (mode == Mode.DEVTOOLS_BOOTRUN) {
                    detail += ";" + ComparisonMeasurements.nativeDetail(suffix);
                }
                applyMillis = ComparisonMeasurements.duration(suffix,
                    "Started \\S+ in ([0-9.]+) seconds", 1000);
                applyBasis = "spring-startup-log-excludes-detection";
            }
            final long through = applied ? Math.max(stability.candidateAt(), stability.completionAt())
                : stability.observedThrough();
            load = cpu.through(started, started + through);
            if (!applied && outcome.body != null && !outcome.body.isBlank()
                && (detail.isBlank() || "no-triumph-log".equals(detail) || mode == Mode.GRAILS_NATIVE)) {
                detail = (detail.isBlank() ? "" : detail + ";") + "stale:" + snippet(outcome.body);
            }
            if (!applied) {
                detail = "not-supported:" + (stability.firstAt() < 0 ? "90s" : "stability-unconfirmed") + ";" + detail;
            }
        } finally {
            if (visibility != null) {
                visibility.cancel(true);
            }
            if (observer != null) {
                observer.interrupt();
                observer.join(6_000);
            }
            final Path logs = repo().resolve("samples/grails-scale/build/reports/comparison-logs").resolve(RUN_NAME);
            Files.createDirectories(logs);
            final String suffix = step.isEmpty() ? "" : "-" + step;
            Files.writeString(logs.resolve(mode + "-" + change.id + "-" + iteration + suffix + ".log"),
                step.isEmpty() || step.equals("1-forward") ? server.logs() : server.logsFrom(logOffset));
        }
        final Row result = finish(mode, change, stability, beforePid, afterPid, beforeIdentity, afterIdentity,
            detail, iteration);
        if (compiler != null) {
            result.compileScope = compiler.compileScope();
        }
        result.cpu = load;
        result.timings = ComparisonMeasurements.timings(applied, compileMillis, applyMillis,
            applied ? stability.stableVisibleMillis() : 0.0, stability.observedThrough() / 1_000_000.0,
            rejectionMillis, engineMillis, applyBasis);
        return result;
    }

    private static Row finish(
        final Mode mode,
        final Change change,
        final ComparisonVisibility stability,
        final String beforePid,
        final String afterPid,
        final String beforeIdentity,
        final String afterIdentity,
        final String detail,
        final int iteration
    ) {
        final boolean samePid = beforePid != null && beforePid.equals(afterPid);
        final boolean sameIdentity = beforeIdentity != null && beforeIdentity.equals(afterIdentity);
        final Row result = row(mode, change, stability, samePid, sameIdentity,
            stability.observedThrough() / 1_000_000.0, detail, iteration);
        System.out.printf("compared %s %s #%d outcome=%s visibleMillis=%s observationMillis=%.0f %s%n",
            mode, change.id, iteration, ComparisonMeasurements.outcome(result.applied, change.id, detail),
            result.applied ? ComparisonMeasurements.number(result.milliseconds) : "", stability.observedThrough() / 1_000_000.0, snippet(detail));
        return result;
    }

    private static long applyMutations(final ReloadProofServer server, final List<Mutation> mutations,
                                      final java.util.concurrent.CompletableFuture<Long> sourceStarted)
        throws IOException {
        final Map<String, String> contents = new LinkedHashMap<>();
        for (final Mutation mutation : mutations) {
            final String current = contents.containsKey(mutation.relative)
                ? contents.get(mutation.relative)
                : Files.readString(repo().resolve(mutation.relative), StandardCharsets.UTF_8);
            final String changed = mutation.apply(current);
            if (session() && !Mutation.replace(mutation.relative, mutation.to, mutation.from).apply(changed).equals(current)) {
                throw new IllegalStateException("Ambiguous reverse edit for " + mutation.relative);
            }
            contents.put(mutation.relative, changed);
        }
        final long started = System.nanoTime();
        for (final Map.Entry<String, String> entry : contents.entrySet()) {
            server.replaceSource(repo().resolve(entry.getKey()), entry.getValue());
        }
        sourceStarted.complete(started);
        return started;
    }

    private static List<Path> uniqueSources(final List<Mutation> mutations) {
        final LinkedHashSet<Path> sources = new LinkedHashSet<>();
        for (final Mutation mutation : mutations) {
            sources.add(repo().resolve(mutation.relative));
        }
        return List.copyOf(sources);
    }

    static void requireWorkerEdit(final String logs, final String pid, final String mode) {
        assertFalse(logs.contains("Groovy worker rejected"), "Worker failed");
        final String prefix = "Groovy worker pid=" + pid + " mode=" + mode + " purpose=";
        assertTrue(Pattern.compile(Pattern.quote(prefix) + "(?:edit|speculative) sources=[1-9][0-9]* success=true")
            .matcher(logs).find(),
            "Missing successful edit compilation by the original Groovy worker");
    }

    private static String classifyTriumph(
        final ReloadProofServer server,
        final int logOffset,
        final Change change,
        final ComparisonCpu cpu
    ) {
        final String suffix = server.logsFrom(logOffset);
        String workerPid = null;
        if (Boolean.getBoolean("triumph.comparisonGroovyWorker")) {
            assertFalse(server.logs().contains("Groovy worker rejected"), "Worker failed");
            if (change.mutations.stream().anyMatch(mutation -> mutation.relative.endsWith(".groovy"))) {
                final var baseline = Pattern.compile("Groovy worker pid=([0-9]+) mode=enabled purpose=baseline sources=1 success=true")
                    .matcher(server.logs());
                assertTrue(baseline.find(), "Missing worker baseline");
                workerPid = baseline.group(1);
                cpu.requireOwned(Long.parseLong(workerPid));
                requireWorkerEdit(suffix, workerPid, "enabled");
            }
        }
        final Matcher timing = Pattern.compile("\\[triumph] tier=(\\w+) applied=(true|false) in (\\d+)ms[^\\r\\n]*")
            .matcher(suffix);
        if (timing.find()) {
            // Report the first applied batch; a watcher-split change may log an unapplied batch first.
            String reported = timing.group();
            boolean appliedFound = "true".equals(timing.group(2));
            int batches = 1;
            while (timing.find()) {
                batches++;
                if (!appliedFound && "true".equals(timing.group(2))) {
                    reported = timing.group();
                    appliedFound = true;
                }
            }
            if (workerPid != null) {
                reported += ";workerPid=" + workerPid;
            }
            System.out.println("engine " + change.id + " " + reported + " batches=" + batches);
            return reported + ";batches=" + batches;
        }
        if (suffix.contains(REBUILD)) {
            return "CONTEXT_REBUILD";
        }
        if (suffix.contains(IN_PLACE)) {
            return "IN_PLACE";
        }
        return "no-triumph-log";
    }

    // A correct response from an unrelated endpoint can hide a broken replacement database.
    // Check it after the observation window without changing the measured response timestamp.
    private static String verifyDatabaseProbe(final ReloadProofServer server, final Change change,
                                              final ProbeResponse baseline) throws IOException {
        final boolean editsProbe = change.probe.equals("/probe") || change.probe.equals("/probe-v2");
        final String path = editsProbe ? change.probe : "/probe";
        final Predicate<ProbeResponse> expected = editsProbe ? change.after.apply(baseline) : normalProbe();
        return requireDatabaseResponse(path, server.httpTry(path), expected);
    }

    static String requireDatabaseResponse(final String path, final ProbeResponse response,
                                          final Predicate<ProbeResponse> expected) {
        assertTrue(expected.test(response), () -> "Database check after reload failed at " + path
            + " HTTP " + response.status() + " " + snippet(response.body()));
        return response.body();
    }

    private static String identityBody(final ReloadProofServer server, final Outcome outcome) {
        if (outcome.body.contains("probeControllerIdentity") && outcome.body.contains("\"pid\"")) {
            return outcome.body;
        }
        try {
            return server.httpGet("/probe");
        } catch (IOException exception) {
            return outcome.body;
        }
    }

    private static List<Change> changes() {
        final List<Change> all = allChanges();
        final List<String> selected = selections("triumph.comparisonChanges", "");
        for (final String id : selected) {
            if (all.stream().noneMatch(change -> change.id.equals(id))) {
                throw new IllegalArgumentException("Unknown comparison change: " + id);
            }
        }
        return selected.isEmpty() ? all : all.stream().filter(change -> selected.contains(change.id)).toList();
    }

    static void validateSession(final List<Change> selected, final int iterations, final int warmups) {
        if (iterations != 1 || warmups != 0 || selected.isEmpty()) {
            throw new IllegalArgumentException("Session requires one measured iteration, zero warmups and explicit edits");
        }
        for (final Change change : selected) {
            if ((change.triumphExpect != TriumphExpect.IN_PLACE && change.triumphExpect != TriumphExpect.CACHE)
                || change.restoreGonePath != null || change.mutations.size() != 1 || change.mutations.getFirst().regex) {
                throw new IllegalArgumentException("No reversible session for " + change.id);
            }
        }
    }

    static List<Change> allChanges() {
        return List.of(
            Change.of("controller-body", "Groovy controller",
                "CustomerController.evidenceAction(): change rendered text controller-v1 to controller-v2 (body only)",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.CustomerController"),
                "/customer/evidenceAction", exactBody("controller-v1"), exactBody("controller-v2"),
                TriumphExpect.IN_PLACE, null,
                Mutation.replace("samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/CustomerController.groovy",
                    "def evidenceAction() {\n        render text: 'controller-v1', contentType: 'text/plain'\n    }",
                    "def evidenceAction() {\n        render text: 'controller-v2', contentType: 'text/plain'\n    }")),
            Change.of("controller-add-action", "Groovy controller",
                "Add CustomerController.reloadMarker() and GET /customer/reloadMarker",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.CustomerController"),
                "/customer/reloadMarker",
                response -> response.status() == 404,
                exactBody("action-v2"),
                TriumphExpect.CONTEXT_REBUILD, "/customer/reloadMarker",
                Mutation.regex(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/CustomerController.groovy",
                    "static String evidence\\(\\) \\{\\R        'controller-v1'\\R    \\}",
                    "static String evidence() {\n        'controller-v1'\n    }\n\n    def reloadMarker() {\n        render text: 'action-v2', contentType: 'text/plain'\n    }")),
            Change.of("controller-signature", "Groovy controller",
                "Change private signatureEvidence() to signatureEvidence(String) and its action caller",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.CustomerController"),
                "/customer/signatureAction", exactBody("controller-v1"), exactBody("controller-v2"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/CustomerController.groovy",
                    "private String signatureEvidence() {\n        'controller-v1'\n    }",
                    "private String signatureEvidence(String suffix) {\n        'controller-' + suffix\n    }"),
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/CustomerController.groovy",
                    "render text: signatureEvidence(),", "render text: signatureEvidence('v2'),")),
            Change.of("controller-add-field", "Groovy controller",
                "Add instance field reloadField and render it from the dispatched fieldAction()",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.CustomerController"),
                "/customer/fieldAction", exactBody("controller-v1"), exactBody("field-v2"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/CustomerController.groovy",
                    "CustomerService customerService",
                    "CustomerService customerService\n    String reloadField = 'field-v2'"),
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/CustomerController.groovy",
                    "def fieldAction() {\n        render text: 'controller-v1', contentType: 'text/plain'\n    }",
                    "def fieldAction() {\n        render text: reloadField, contentType: 'text/plain'\n    }")),
            Change.of("gorm-service-body", "GORM Data Service",
                "CustomerService.evidence(): change return text scale-v1 to scale-v2 (body only)",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.CustomerService"),
                "/probe", normalProbe(), probeBody("scale-v2", "interceptor-v1", false, "bootstrap-v1"),
                TriumphExpect.IN_PLACE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/services/com/triumphinteractive/reload/samples/grailsscale/CustomerService.groovy",
                    "'scale-v1'", "'scale-v2'")),
            Change.of("gorm-service-add-finder", "GORM Data Service",
                "Add abstract Customer findByName(String) on the GORM Data Service",
                true, List.of(
                    "com.triumphinteractive.reload.samples.grailsscale.CustomerService",
                    "com.triumphinteractive.reload.samples.grailsscale.$CustomerServiceImplementation"),
                "/probe", normalProbe(), probeBody("scale-v1", "interceptor-v1", true, "bootstrap-v1"),
                TriumphExpect.ENHANCED, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/services/com/triumphinteractive/reload/samples/grailsscale/CustomerService.groovy",
                    "abstract List<Customer> findAllByStatus(String status)",
                    "abstract List<Customer> findAllByStatus(String status)\n    abstract Customer findByName(String name)")),
            Change.of("domain-add-property", "GORM domain",
                "Add persistent String reloadMarker on the Customer domain",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.Customer"),
                "/probe/domainPersistence", exactBody("baseline"), exactBody("property-verified"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.regex(
                    "samples/grails-scale/grails-app/domain/com/triumphinteractive/reload/samples/grailsscale/Customer.groovy",
                    "(?m)^    String name\\R",
                    "    String name\n    String reloadMarker\n")),
            Change.rendered("gsp-body", "GSP",
                "Edit grails-app/views/probe/status.gsp text gsp-v1 to gsp-v2",
                false, List.of(),
                "/probe/gsp", "gsp-v1", "gsp-v2",
                TriumphExpect.CACHE, null,
                Mutation.replace("samples/grails-scale/grails-app/views/probe/status.gsp", "gsp-v1", "gsp-v2")),
            Change.rendered("taglib-body", "TagLib",
                "ScaleTagLib.evidence tag: change return text taglib-v1 to taglib-v2",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.ScaleTagLib"),
                "/probe/taglib", "taglib-v1", "taglib-v2",
                TriumphExpect.IN_PLACE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/taglib/com/triumphinteractive/reload/samples/grailsscale/ScaleTagLib.groovy",
                    "'taglib-v1'", "'taglib-v2'")),
            Change.rendered("taglib-add-field", "TagLib",
                "Add ScaleTagLib.reloadField and return it from the evidence tag",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.ScaleTagLib"),
                "/probe/taglib", "taglib-v1", "taglib-field-v2",
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/taglib/com/triumphinteractive/reload/samples/grailsscale/ScaleTagLib.groovy",
                    "static namespace = 'scale'\n",
                    "static namespace = 'scale'\n    String reloadField = 'taglib-field-v2'\n"),
                Mutation.replace(
                    "samples/grails-scale/grails-app/taglib/com/triumphinteractive/reload/samples/grailsscale/ScaleTagLib.groovy",
                    "'taglib-v1'", "reloadField")),
            Change.of("interceptor-body", "Interceptor",
                "ScaleInterceptor: change request attribute interceptor-v1 to interceptor-v2",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.ScaleInterceptor"),
                "/probe", probeBody("scale-v1", "interceptor-v1", false, "bootstrap-v1"),
                probeBody("scale-v1", "interceptor-v2", false, "bootstrap-v1"),
                TriumphExpect.IN_PLACE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/ScaleInterceptor.groovy",
                    "'interceptor-v1'", "'interceptor-v2'")),
            Change.of("interceptor-structural", "Interceptor",
                "Add ScaleInterceptor.reloadField and use it as the interceptor attribute",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.ScaleInterceptor"),
                "/probe", probeBody("scale-v1", "interceptor-v1", false, "bootstrap-v1"),
                probeBody("scale-v1", "interceptor-field-v2", false, "bootstrap-v1"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/ScaleInterceptor.groovy",
                    "class ScaleInterceptor {\n",
                    "class ScaleInterceptor {\n    String reloadField = 'interceptor-field-v2'\n"),
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/ScaleInterceptor.groovy",
                    "'interceptor-v1'", "reloadField")),
            Change.of("url-mappings", "UrlMappings",
                "Move explicit /probe mapping to /probe-v2 in UrlMappings.groovy",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.UrlMappings"),
                "/probe-v2",
                response -> response.status() == 404,
                probeBody("scale-v1", null, false, "bootstrap-v1"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/UrlMappings.groovy",
                    "\"/probe\"(controller: \"probe\", action: \"index\")",
                    "\"/probe-v2\"(controller: \"probe\", action: \"index\")")),
            Change.of("i18n", "i18n",
                "Change messages.properties sample.greeting from scale-v1 to scale-v2",
                false, List.of(),
                "/probe/i18n", exactBody("scale-v1"), exactBody("scale-v2"),
                TriumphExpect.CACHE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/i18n/messages.properties",
                    "sample.greeting=scale-v1", "sample.greeting=scale-v2")),
            Change.rendered("gsp-layout", "GSP layout",
                "Edit grails-app/views/layouts/main.gsp text layout-v1 to layout-v2",
                false, List.of(),
                "/probe/page", "layout-v1", "layout-v2",
                TriumphExpect.CACHE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/views/layouts/main.gsp",
                    "layout-v1", "layout-v2")),
            Change.rendered("gsp-template", "GSP template",
                "Edit grails-app/views/probe/_fragment.gsp text fragment-v1 to fragment-v2",
                false, List.of(),
                "/probe/template", "fragment-v1", "fragment-v2",
                TriumphExpect.CACHE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/views/probe/_fragment.gsp",
                    "fragment-v1", "fragment-v2")),
            Change.of("domain-constraint", "GORM domain",
                "Add ARCHIVED to Customer.status inList constraint",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.Customer"),
                "/probe/domainPersistence", exactBody("baseline"), exactBody("constraint-verified"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/domain/com/triumphinteractive/reload/samples/grailsscale/Customer.groovy",
                    "status inList: ['ACTIVE', 'INACTIVE']",
                    "status inList: ['ACTIVE', 'INACTIVE', 'ARCHIVED']")),
            Change.of("domain-association", "GORM domain",
                "Add Customer hasMany labels: String",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.Customer"),
                "/probe/domainPersistence", exactBody("baseline"), exactBody("collection-verified"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/domain/com/triumphinteractive/reload/samples/grailsscale/Customer.groovy",
                    "static constraints = {",
                    "static hasMany = [labels: String]\n\n    static constraints = {")),
            Change.of("command-constraint", "Command object",
                "Change NameCommand.name maxSize from 5 to 40",
                true, List.of(
                    "com.triumphinteractive.reload.samples.grailsscale.NameCommand",
                    "com.triumphinteractive.reload.samples.grailsscale.ProbeController"),
                "/probe/command", exactBody("outcome=rejected"), exactBody("outcome=accepted"),
                TriumphExpect.IN_PLACE, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/NameCommand.groovy",
                    "name maxSize: 5",
                    "name maxSize: 40")),
            Change.of("config-yml", "Config",
                "Change application.yml triumph.probe from original to config-v2",
                true, List.of(),
                "/probe/config", exactBody("original"), exactBody("config-v2"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/conf/application.yml",
                    "probe: original", "probe: config-v2")),
            Change.of("bootstrap-init", "BootStrap",
                "Change BootStrap.init scale.bootstrap property from bootstrap-v1 to bootstrap-v2",
                true, List.of("com.triumphinteractive.reload.samples.grailsscale.BootStrap"),
                "/probe", normalProbe(), probeBody("scale-v1", "interceptor-v1", false, "bootstrap-v2"),
                TriumphExpect.CONTEXT_REBUILD, null,
                Mutation.replace(
                    "samples/grails-scale/grails-app/init/com/triumphinteractive/reload/samples/grailsscale/BootStrap.groovy",
                    "'bootstrap-v1'", "'bootstrap-v2'"))
        );
    }

    private static ReloadProofServer start(final Mode mode, final int debugPort) throws Exception {
        final Path java = jbr();
        final List<String> jvmArgs = launchArguments(mode, debugPort);
        jvmArgs.add("-cp");
        jvmArgs.add(serverClasspath(mode));
        return ReloadProofServer.startWithSuiteSnapshot(publishedBaseline,
            java,
            jvmArgs,
            ComparisonApplication.class.getName(),
            List.of("--server.port=" + ReloadProofServer.freePort()),
            workingDirectory(mode, repo()),
            server -> {
                try {
                    return server.httpGet("/probe").contains("\"message\":\"scale-v1\"")
                        && server.logs().contains("comparison.grailsNativeReload=" + mode.nativeReload());
                } catch (IOException ignored) {
                    return false;
                }
            },
            STARTUP);
    }

    static Path workingDirectory(final Mode mode, final Path root) {
        return mode.nativeReload().equals("enabled") ? root.resolve("samples/grails-scale") : root;
    }

    static List<String> launchArguments(final Mode mode, final int debugPort) {
        final List<String> jvmArgs = new ArrayList<>();
        jvmArgs.add("-Dtriumph.comparison.application=" + System.getProperty("triumph.grailsScaleMain"));
        jvmArgs.add("-Dtriumph.proof.disable-native-reload=" + mode.nativeReload().equals("disabled"));
        if (mode == Mode.GRAILS_NATIVE) {
            jvmArgs.add("-Dtriumph.comparison.native=true");
        }
        if (mode == Mode.DEVTOOLS_BOOTRUN) {
            jvmArgs.add("-Dtriumph.comparison.bootrun=true");
        }
        jvmArgs.add("-XX:+AllowEnhancedClassRedefinition");
        if (optimizedLaunch()) {
            jvmArgs.add("-XX:TieredStopAtLevel=1");
        }
        // run-app is development. The packaged grails.build.info says production, which disables
        // GSP recompile-on-refresh. The system property wins over that metadata.
        jvmArgs.add("-Dgrails.env=development");
        // GSP recompile-on-refresh requires a visible grails-app directory, not only the env name.
        jvmArgs.add("-Dbase.dir=" + repo().resolve("samples/grails-scale").toAbsolutePath());
        jvmArgs.add("-Dgrails.gsp.reload.interval=0");
        if (mode == Mode.TRIUMPH) {
            jvmArgs.add("-javaagent:" + required("triumph.agentJar"));
            jvmArgs.add("-Dtriumph.reload.baselineWarmup=sync");
            if (Boolean.getBoolean("triumph.comparisonGroovyWorker")) {
                jvmArgs.add("-Dtriumph.reload.experimentalGroovyWorker=enabled");
            } else {
                jvmArgs.add("-Dtriumph.reload.groovyWorker=off");
            }
        } else {
            jvmArgs.add("-Dtriumph.reload.attach=off");
        }
        if (mode == Mode.HOTSWAP) {
            jvmArgs.add("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + debugPort);
        }
        if (mode.devtools()) {
            jvmArgs.add("-Dtriumph.comparison.devtools=true");
            jvmArgs.add("-Dspring.devtools.restart.enabled=true");
            jvmArgs.add("-Dspring.devtools.restart.poll-interval=1s");
            jvmArgs.add("-Dspring.devtools.restart.quiet-period=400ms");
            jvmArgs.add("-Dspring.devtools.restart.exclude=static/**,public/**,templates/**,META-INF/maven/**,META-INF/resources/**,**/grails-app/views/**,**/messages.properties");
        }
        return jvmArgs;
    }

    private static String serverClasspath(final Mode mode) throws Exception {
        return classpath(mode) + File.pathSeparator
            + Path.of(ComparisonApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static String classpath(final Mode mode) throws IOException {
        final String grails = Files.readString(required("triumph.grailsScaleClasspath"), StandardCharsets.UTF_8);
        if (!mode.devtools()) {
            return grails;
        }
        return Files.readString(required("triumph.grailsScaleDevtoolsClasspath"), StandardCharsets.UTF_8);
    }

    static void requireIncrementalScope(final String change, final String publication, final String scope) {
        if ("compiled".equals(publication) && !scope.isEmpty()) {
            final String[] counts = scope.split("/");
            if (Integer.parseInt(counts[0]) <= 0 || Integer.parseInt(counts[0]) >= Integer.parseInt(counts[1])) {
                throw new IllegalStateException("Unexpected incremental compilation for " + change + " (" + scope + ")");
            }
        }
    }

    private static String ready(final ReloadProofServer server, final Change change) {
        final Predicate<ProbeResponse> ready = session() && change.probe.equals("/probe") ? change.before : normalProbe();
        return server.awaitHttp("/probe", body -> ready.test(new ProbeResponse(200, body)), STARTUP);
    }

    private static Outcome waitFor(final ReloadProofServer server, final Change change, final Mode mode,
                                   final int logOffset, final long started,
                                   final java.util.concurrent.CompletableFuture<Long> publicationCompleted, final ProbeResponse baseline) {
        final Predicate<ProbeResponse> matchesExpected = change.after.apply(baseline);
        // Completions can extend observation, never establish or veto HTTP visibility.
        ComparisonVisibility stability = ComparisonVisibility.awaitingCompletion(mode.externalCompiler());
        long completions = 0;
        boolean publicationObserved = false;
        boolean appliedBeforeRequest = false;
        int logSize = logOffset;
        String last = "";
        while (stability.observedThrough() < stability.observationDeadlineNanos()) {
            boolean matches = false;
            long at;
            try {
                final ProbeResponse response = server.httpTry(change.probe, 2_000, 3_000);
                last = response.body();
                at = response.receivedAt() - started;
                matches = matchesExpected.test(response);
                if (appliedBeforeRequest && !matches && change.before.test(response)) {
                    throw new AssertionError("Triumph reported applied before a fresh request returned the old "
                        + change.id + " response: " + snippet(last));
                }
            } catch (IOException exception) {
                at = System.nanoTime() - started;
                last = exception.getMessage() == null ? "" : exception.getMessage();
            }
            // stdout is append-only. Skip the log read and scan on unchanged polls.
            final int size = server.logLength();
            final String logs = size == logSize ? "" : server.logsFrom(logOffset);
            logSize = size;
            if (mode == Mode.TRIUMPH && !logs.isEmpty()) {
                final Matcher full = FULL_COMPILE.matcher(logs);
                if (full.find()) {
                    throw new AssertionError("Unexpected full application compilation for " + change.id + ": " + full.group());
                }
                appliedBeforeRequest |= APPLIED.matcher(logs).find();
            }
            if (mode == Mode.TRIUMPH && stability.firstAt() < 0 && at > Duration.ofSeconds(30).toNanos()
                && (change.triumphExpect == TriumphExpect.IN_PLACE || change.triumphExpect == TriumphExpect.CACHE
                    || change.triumphExpect == TriumphExpect.ENHANCED
                    || change.id.equals("config-yml") || change.id.equals("bootstrap-init"))) {
                throw new AssertionError("No matching HTTP response within 30 seconds for " + change.id);
            }
            if (stability.firstAt() < 0 && at > visibilityWindow(mode).toNanos()) {
                break;
            }
            if (matches && stability.firstAt() < 0) {
                System.out.printf("First matching HTTP 200 %s %s %.3f ms%n", mode, change.probe, at / 1_000_000.0);
            }
            final var next = stability.poll(at, matches);
            if (next == stability) {
                break;
            }
            stability = next;
            // Timestamp receipt of each complete completion line conservatively. A later rebuild
            // extends observation even when an earlier in-place batch already exposed the new body.
            final long observedCompletions = COMPLETION.matcher(logs).results().count();
            if (observedCompletions > completions) {
                stability = stability.logCompletion(System.nanoTime() - started);
                completions = observedCompletions;
            }
            if (!publicationObserved && publicationCompleted.isDone()) {
                stability = stability.completion(publicationCompleted.join());
                publicationObserved = true;
            }
            if (stability.confirmed()) {
                return new Outcome(last, stability);
            }
            try {
                final long remaining = stability.observationDeadlineNanos() - (System.nanoTime() - started);
                if (remaining > 0) {
                    java.util.concurrent.TimeUnit.NANOSECONDS.sleep(Math.min(40_000_000L, remaining));
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }
        return new Outcome(last, stability);
    }

    private static ProbeResponse http(final ReloadProofServer server, final String path) throws IOException {
        return server.httpTry(path);
    }

    static Predicate<ProbeResponse> probeBody(final String message, final String interceptor,
                                               final boolean finder, final String bootstrap) {
        // Only the three VM/bean identifiers vary across restarts. Match every other byte.
        final Pattern pattern = Pattern.compile("\\{\"pid\":[1-9][0-9]*,\"probeControllerIdentity\":[0-9]+,"
            + "\"customerServiceIdentity\":[0-9]+," + Pattern.quote(
                "\"interceptor\":" + (interceptor == null ? "null" : "\"" + interceptor + "\"")
                + ",\"message\":\"" + message
                + "\",\"controllerMessage\":\"controller-v1\",\"customerCount\":2,\"serviceHasFindByName\":"
                + finder + ",\"finderResult\":\"" + (finder ? "Customer 1" : "absent")
                + "\",\"finderTransaction\":" + finder + ",\"bootstrap\":\"" + bootstrap + "\"}"));
        return response -> response.status() == 200 && pattern.matcher(response.body()).matches();
    }

    static Predicate<ProbeResponse> normalProbe() {
        return probeBody("scale-v1", "interceptor-v1", false, "bootstrap-v1");
    }

    static Predicate<ProbeResponse> exactBody(final String expected) {
        return response -> response.status() == 200 && response.body().equals(expected);
    }

    private static Predicate<ProbeResponse> renderedBody(final String expected) {
        return response -> response.status() == 200 && response.body().strip().equals(expected);
    }

    private static Predicate<ProbeResponse> body(final String expected) {
        return response -> response.status() == 200 && response.body().contains(expected);
    }

    static Predicate<ProbeResponse> renderedEdit(final String original, final String oldText, final String newText) {
        if (original.indexOf(oldText) < 0 || original.indexOf(oldText) != original.lastIndexOf(oldText)
            || original.contains(newText)) {
            throw new IllegalArgumentException("Ambiguous rendered baseline for " + oldText);
        }
        return exactBody(original.replace(oldText, newText));
    }

    static Duration visibilityWindow(final Mode mode) {
        return switch (mode) {
            case TRIUMPH, GRAILS_NATIVE, HOTSWAP, DEVTOOLS, DEVTOOLS_BOOTRUN -> ComparisonVisibility.WINDOW;
        };
    }

    private static void assertTriumph(final List<Row> rows, final String changeId) {
        if (changes().stream().noneMatch(change -> change.id.equals(changeId))) {
            return;
        }
        final List<Row> samples = samples(rows, Mode.TRIUMPH, changeId);
        assertTrue(samples.size() == iterations() * steps().size() && samples.stream().allMatch(row -> row.applied),
            "Triumph did not apply " + changeId + " on every iteration");
        if (List.of("gorm-service-body", "taglib-body", "command-constraint").contains(changeId)) {
            assertTrue(samples.stream().allMatch(row -> row.samePid && row.sameIdentity
                    && row.detail.contains("tier=IN_PLACE applied=true") && row.detail.endsWith(";batches=1")
                    && row.stability.postFirstMatchFailures() == 0),
                "Expected one in-place reload with uninterrupted edited HTTP responses for " + changeId);
        }
        if (changeId.equals("gorm-service-add-finder")) {
            assertTrue(samples.stream().allMatch(row -> row.samePid && row.detail.endsWith(";batches=1")
                && row.detail.contains("tier=IN_PLACE_ENHANCED applied=true") && row.sameIdentity
                && row.stability.postFirstMatchFailures() == 0),
                "Expected an uninterrupted enhanced finder on the original service and controller");
        }
    }

    private static void writeReport(final List<Row> rows) throws IOException {
        writeReport(repo(), head, rows);
    }

    static void writeReport(final Path root, final String gitHead, final List<Row> rows) throws IOException {
        final Path directory = root.resolve("verification/results");
        Files.createDirectories(directory);
        final List<String> csv = new ArrayList<>();
        csv.add("runDate,gitHead,os,iterations,warmups,iteration,warmup,mode,change,layer,description,outcome,applied,samePid,sameControllerIdentity,compileMillis,applyMillis,visibleMillis,totalMillis,observationMillis,rejectionMillis,engineMillis,applyBasis,vm,enhancedJdwpControl,detail,baselineCompileMillis,compilerDaemonPid,cpuIdlePeakPct,cpuWaitMillis,cpuTotalPeakPct,cpuBackgroundPeakPct,cpuWindowCount,compileMode,grailsNativeReload,firstVisibleMillis,stableVisibleMillis,postFirstMatchFailures,stableConfirmedMillis,observedThroughMillis,stabilityOutcome,longestUnavailableMillis,matchingPolls,stabilityHorizonMillis,stabilityHoldMillis,visibilityDeadlineMillis,compileScope,baselineCompileScope"
            + (Boolean.getBoolean("triumph.comparisonGroovyWorker") ? ",groovyWorker" : "")
            + (session() ? ",sessionStep" : ""));
        final StringBuilder markdown = new StringBuilder();
        markdown.append("# 50-domain Grails comparison\n\n");
        markdown.append("Date (UTC): ").append(RUN_DATE).append("; git HEAD: `").append(gitHead)
            .append("`; OS: ").append(System.getProperty("os.name")).append(' ')
            .append(System.getProperty("os.version")).append(' ').append(System.getProperty("os.arch"))
            .append("; measured iterations: ").append(iterations()).append("; excluded warmups per cell: ")
            .append(warmups()).append("; HotSwap/DevTools compile mode: `")
            .append(ProofGroovyCompiler.compileMode()).append("`.\n\n");
        if (rows.stream().anyMatch(row -> row.cpu != null)) {
            markdown.append("CPU sampling requires five consecutive seconds at or below 15% total load before each edit. ")
                .append("CPU peaks are the highest consecutive sample averages (about 200 ms on Windows and 1 s elsewhere) ")
                .append("through the stable response and observed publication, or the observation window on timeout. ")
                .append("Startup and baseline compilation are outside the gate. Total CPU at or above 85% or estimated background CPU above 15% rejects the timing.\n\n");
        }
        for (final Mode mode : modes()) {
            final List<Row> attempts = rows.stream().filter(row -> row.mode == mode).toList();
            if (!attempts.isEmpty()) {
                markdown.append("Grails native dev reload: ").append(
                    attempts.stream().allMatch(row -> mode.nativeReload().equals(row.nativeReload))
                        ? mode.nativeReload() + " (runtime verified)" : "not verified for every attempt")
                    .append("; mode: ").append(mode).append(".\n\n");
            }
        }
        markdown.append("triumph.comparisonOptimizedLaunch=").append(optimizedLaunch())
            .append(optimizedLaunch() ? " applies -XX:TieredStopAtLevel=1 to every application JVM." : ".")
            .append("\n\n");
        if (Boolean.getBoolean("triumph.comparisonGroovyWorker")) {
            markdown.append("Triumph uses a separate Groovy compiler JVM with default tiering and a 768 MiB heap limit.\n\n");
        }
        markdown.append(session()
            ? "One server per mode and edit. The initial edit, reversal and repeat are reported separately. "
                + "An unsupported step ends that session. Later steps are unmeasured. "
            : "Fresh server per attempt (including warmups), not a warm application distribution. ")
            .append("HotSwap/DevTools (external compiler) use the selected compile mode: incremental compiles changed sources and shape-affected ")
            .append("dependents with the resolved fixture compiler settings; gradle uses full tasks through an owned warm daemon. ")
            .append("Classpath/settings resolution and baseline compiler warmup before server launch are excluded. ")
            .append("CSV compileScope and baselineCompileScope give distinct sources compiled over total sources where known. ")
            .append("Baseline wall time is recorded separately; daemon PID is populated only for gradle.\n\n")
            .append("GRAILS_NATIVE edits source only: no harness baseline/measured compilation, agent, JDWP, or DevTools. ")
            .append("Grails owns source compilation and plugin notification. Its recompilation-start lines are retained in detail; ")
            .append("they do not bound compile or apply duration, so those phases stay blank.\n\n")
            .append("DEVTOOLS_BOOTRUN edits source only with Grails' native watcher enabled and DevTools on the classpath, ")
            .append("without an agent, JDWP, or harness compiler. The app-directory launch matches bootRun's native compiler output. ")
            .append("Detail records devtoolsRestarts from restart-trigger log lines within the observation window.\n\n")
            .append("All durations are milliseconds. Cells show min/p50/max (nearest-rank), excluding warmups. ")
            .append("Visibility and total measure source-write-start to the first complete correct HTTP response that stays correct, polled concurrently ")
            .append("with compilation. Total is the end-to-end visibility latency, not a sum of overlapping phases. ")
            .append("Non-applied edits have blank visibility/total latency; observation is the actual attempt window. ")
            .append("First visible also records transient successes. Stable visible is the start of the final all-matching HTTP suffix, ")
            .append("confirmed through 60 seconds after first visibility and at least 5 seconds after both the final suffix start ")
            .append("and each observed engine/restart completion. Every non-match or HTTP error resets the candidate and increments ")
            .append("post-first-match failures. The first match must arrive within 90 seconds of the source write. ")
            .append("Triumph runs stop early on a full application compile, a stale request after an applied report, ")
            .append("or a body or resource edit without a match within 30 seconds. ")
            .append("The stability requirements must fit within 150 seconds. A final confirming response may finish up to ")
            .append("6 seconds later to allow for scheduling, connection and read time. ")
            .append("Only the edited user URL returning its new value can establish visibility; compile, engine, JDWP and restart signals cannot. ")
            .append("No first match within 90 seconds or no confirmed suffix by the end of extended observation reads Not supported ")
            .append("(CSV not-supported), with blank stable latency. ")
            .append("Harness/startup errors read Run failed (CSV run-failed), with no timing values. ")
            .append("Not run (CSV not-run) is reserved for modes skipped after a Triumph stop rule; no skipped-mode state currently exists. ")
            .append("Unavailable intervals are sampled bounds, not exact downtime. ")
            .append("CSV records matchingPolls and the configured stabilityHorizonMillis=60000, stabilityHoldMillis=5000, visibilityDeadlineMillis=90000. ")
            .append("Rejection is JDWP call latency only. Compile is selected compiler wall time including dependency expansion and publication. ")
            .append("Triumph compile is reported only when logged; engineMillis preserves the logged duration. ")
            .append("CONTEXT_REBUILD apply is the handler duration, already excluding compilation; in-place apply subtracts ")
            .append("compile only when available from the enclosing engine duration. DevTools apply is the restart's Spring startup log duration, excluding ")
            .append("detection/quiet period; absent timings stay blank. These phase bases are not interchangeable.\n\n");
        markdown.append("| Change | Mode | Outcome | Compile | Apply | First visible | Total | Observation | Rejection | Engine | Stable visible | Post-first-match failures | Stable confirmed | Observed through | Stability outcome | Longest unavailable |\n");
        markdown.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (final Change change : changes()) {
            for (final Mode mode : modes()) {
                for (final String step : steps()) {
                    final List<Row> measured = samples(rows, mode, change.id).stream()
                        .filter(row -> row.sessionStep.equals(step)).toList();
                    final List<Row> observed = measured.stream().filter(row -> row.timings.observationMillis() != null).toList();
                    final Map<String, Long> outcomes = measured.stream().collect(java.util.stream.Collectors.groupingBy(
                        row -> ComparisonMeasurements.outcomeLabel(ComparisonMeasurements.outcome(row.applied, row.changeId, row.detail)),
                        LinkedHashMap::new, java.util.stream.Collectors.counting()));
                    markdown.append("| ").append(change.id).append(step.isEmpty() ? "" : " " + step)
                        .append(" | ").append(mode.label())
                        .append(" | ").append(outcomes)
                        .append(" | ").append(stats(measured, ComparisonMeasurements.Timings::compileMillis))
                        .append(" | ").append(stats(measured, ComparisonMeasurements.Timings::applyMillis))
                        .append(" | ").append(ComparisonMeasurements.distribution(observed.stream().map(row -> row.stability.firstVisibleMillis()).toList()))
                        .append(" | ").append(stats(measured, ComparisonMeasurements.Timings::totalMillis))
                        .append(" | ").append(stats(measured, timing -> timing.observationMillis()))
                        .append(" | ").append(stats(measured, ComparisonMeasurements.Timings::rejectionMillis))
                        .append(" | ").append(stats(measured, ComparisonMeasurements.Timings::engineMillis))
                        .append(" | ").append(ComparisonMeasurements.distribution(observed.stream()
                            .map(row -> row.stability.stableVisibleMillis()).toList()))
                        .append(" | ").append(ComparisonMeasurements.distribution(observed.stream()
                            .map(row -> (double) row.stability.postFirstMatchFailures()).toList()))
                        .append(" | ").append(ComparisonMeasurements.distribution(observed.stream()
                            .map(row -> row.stability.confirmed() ? row.stability.observedThrough() / 1_000_000.0 : null).toList()))
                        .append(" | ").append(ComparisonMeasurements.distribution(observed.stream()
                            .map(row -> row.stability.observedThrough() / 1_000_000.0).toList()))
                        .append(" | ").append(observed.stream().collect(java.util.stream.Collectors.groupingBy(
                            row -> row.stability.outcome(), LinkedHashMap::new, java.util.stream.Collectors.counting())).toString())
                        .append(" | ").append(ComparisonMeasurements.distribution(observed.stream()
                            .map(row -> row.stability.longestUnavailable() / 1_000_000.0).toList())).append(" |\n");
                }
            }
        }
        markdown.append("\n## Target VM And JDWP Controls\n\n");
        rows.stream().map(row -> row.mode + ": " + row.vm + ";" + row.control).distinct()
            .forEach(value -> markdown.append("- ").append(ComparisonMeasurements.sanitize(value)).append('\n'));
        markdown.append("\n## Non-applied Attempts\n\n");
        rows.stream().filter(row -> !row.applied).forEach(row -> markdown.append("- ")
            .append(row.mode).append(' ').append(row.changeId)
            .append(row.sessionStep.isEmpty() ? "" : " " + row.sessionStep).append(" #").append(row.iteration)
            .append(": ").append(ComparisonMeasurements.sanitize(row.detail)).append('\n'));
        for (final Row row : rows) {
            final boolean observed = row.timings.observationMillis() != null;
            csv.add(String.join(",",
                RUN_DATE,
                gitHead,
                csvEscape(System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch")),
                Integer.toString(iterations()),
                Integer.toString(warmups()),
                Integer.toString(row.iteration),
                Boolean.toString(row.iteration <= 0),
                row.mode.name(),
                row.changeId,
                csvEscape(row.layer),
                csvEscape(row.description),
                ComparisonMeasurements.outcome(row.applied, row.changeId, row.detail),
                Boolean.toString(row.applied),
                Boolean.toString(row.samePid),
                Boolean.toString(row.sameIdentity),
                ComparisonMeasurements.timingCsv(row.timings),
                csvEscape(row.vm),
                csvEscape(row.control),
                csvEscape(row.detail),
                ComparisonMeasurements.number(row.baselineCompileMillis),
                row.compilerDaemonPid == null ? "" : row.compilerDaemonPid.toString(),
                row.cpu == null ? ",,,," : row.cpu.csv(),
                row.mode.externalCompiler() ? ProofGroovyCompiler.compileMode() : "mode-owned", row.nativeReload,
                ComparisonMeasurements.number(row.stability.firstVisibleMillis()),
                ComparisonMeasurements.number(row.stability.stableVisibleMillis()),
                observed ? Integer.toString(row.stability.postFirstMatchFailures()) : "",
                ComparisonMeasurements.number(row.stability.confirmed() ? row.stability.observedThrough() / 1_000_000.0 : null),
                ComparisonMeasurements.number(observed ? row.stability.observedThrough() / 1_000_000.0 : null),
                observed ? row.stability.outcome() : "",
                ComparisonMeasurements.number(observed ? row.stability.longestUnavailable() / 1_000_000.0 : null),
                observed ? Integer.toString(row.stability.matchingPolls()) : "",
                Long.toString(Duration.ofNanos(ComparisonVisibility.HORIZON).toMillis()),
                Long.toString(Duration.ofNanos(ComparisonVisibility.HOLD).toMillis()),
                Long.toString(visibilityWindow(row.mode).toMillis()), row.compileScope, row.baselineScope)
                + (Boolean.getBoolean("triumph.comparisonGroovyWorker")
                    ? "," + (row.mode == Mode.TRIUMPH ? "enabled" : "off") : "")
                + (session() ? "," + row.sessionStep : ""));
        }
        final String name = RUN_NAME;
        Files.write(directory.resolve(name + ".csv"), csv, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve(name + ".md"), markdown, StandardCharsets.UTF_8);
    }

    private static String stats(final List<Row> rows,
                                final java.util.function.Function<ComparisonMeasurements.Timings, Double> phase) {
        return ComparisonMeasurements.distribution(rows.stream().map(row -> phase.apply(row.timings)).toList());
    }

    private static List<Row> samples(final List<Row> rows, final Mode mode, final String changeId) {
        return rows.stream()
            .filter(row -> row.mode == mode && changeId.equals(row.changeId))
            .filter(row -> row.iteration > 0)
            .toList();
    }

    private static String csvEscape(final String value) {
        if (value == null) {
            return "";
        }
        return ComparisonMeasurements.csv(value);
    }

    private static String snippet(final String text) {
        if (text == null) {
            return "";
        }
        final String compact = text.replace('\n', ' ').replace('\r', ' ');
        return compact.length() <= 80 ? compact : compact.substring(0, 80);
    }

    private static String json(final String response, final String key) {
        if (response == null || response.isBlank()) {
            return null;
        }
        final Matcher matcher = Pattern.compile(
            "\\\"" + Pattern.quote(key) + "\\\"\\s*:\\s*(?:\\\"([^\\\"]*)\\\"|(-?\\d+)|true|false)")
            .matcher(response);
        if (!matcher.find()) {
            return null;
        }
        if (matcher.group(1) != null) {
            return matcher.group(1);
        }
        if (matcher.group(2) != null) {
            return matcher.group(2);
        }
        return matcher.group();
    }

    private static Row row(
        final Mode mode,
        final Change change,
        final ComparisonVisibility stability,
        final boolean samePid,
        final boolean sameIdentity,
        final double milliseconds,
        final String detail,
        final int iteration
    ) {
        return new Row(mode, change.id, change.layer, change.description, stability, samePid, sameIdentity,
            milliseconds, detail, iteration);
    }

    private static Path jbr() {
        final String configured = System.getProperty("triumph.jbrJava", "");
        assertTrue(!configured.isBlank(), "No JBR toolchain was resolved");
        final Path path = Path.of(configured);
        assertTrue(Files.isRegularFile(path), "JBR executable is invalid: " + path);
        return path;
    }

    private static Path javaExecutable() {
        final Path configured = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java");
        if (Files.isRegularFile(configured)) {
            return configured;
        }
        return jbr();
    }

    private static Path required(final String property) {
        final String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing system property " + property);
        }
        return Path.of(value);
    }

    private static Path repo() {
        return required("triumph.repoRoot");
    }

    private static void restorePublishedOutput() throws IOException {
        publishedBaseline.restore();
        if (!nativeOutputExisted) {
            deleteTree(nativeOutput);
        }
    }

    private static void deleteTree(final Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    enum Mode {
        TRIUMPH,
        GRAILS_NATIVE,
        HOTSWAP,
        DEVTOOLS,
        DEVTOOLS_BOOTRUN;

        String label() {
            return switch (this) {
                case HOTSWAP -> "HotSwap (JDWP)";
                case DEVTOOLS -> "DevTools (external compiler)";
                case DEVTOOLS_BOOTRUN -> "DevTools (bootRun, Grails compiles)";
                default -> name();
            };
        }

        boolean devtools() {
            return this == DEVTOOLS || this == DEVTOOLS_BOOTRUN;
        }

        boolean externalCompiler() {
            return this == HOTSWAP || this == DEVTOOLS;
        }

        String nativeReload() {
            return this == GRAILS_NATIVE || this == DEVTOOLS_BOOTRUN ? "enabled" : "disabled";
        }
    }

    static final class Mutation {
        private final String relative;
        private final String from;
        private final String to;
        private final boolean regex;

        private Mutation(final String relative, final String from, final String to, final boolean regex) {
            this.relative = relative;
            this.from = from;
            this.to = to;
            this.regex = regex;
        }

        static Mutation replace(final String relative, final String from, final String to) {
            return new Mutation(relative, from, to, false);
        }

        static Mutation regex(final String relative, final String from, final String to) {
            return new Mutation(relative, from, to, true);
        }

        String apply(final String baseline) {
            if (regex) {
                final String changed = baseline.replaceFirst(from, to);
                if (changed.equals(baseline)) {
                    throw new IllegalStateException("Mutation did not change " + relative);
                }
                return changed;
            }
            if (baseline.contains(from)) {
                return baseline.replace(from, to);
            }
            final String crlfFrom = from.replace("\n", "\r\n");
            if (!crlfFrom.equals(from) && baseline.contains(crlfFrom)) {
                return baseline.replace(crlfFrom, to.replace("\n", "\r\n"));
            }
            throw new IllegalStateException("Mutation did not change " + relative);
        }
    }

    private enum TriumphExpect {
        IN_PLACE,
        ENHANCED,
        CONTEXT_REBUILD,
        CACHE,
        NONE
    }

    static final class Change {
        final String id;
        private final String layer;
        private final String description;
        private final boolean hotSwapClass;
        private final List<String> binaryNames;
        private final String probe;
        final Predicate<ProbeResponse> before;
        final Function<ProbeResponse, Predicate<ProbeResponse>> after;
        private final TriumphExpect triumphExpect;
        private final String restoreGonePath;
        final List<Mutation> mutations;

        private Change(
            final String id,
            final String layer,
            final String description,
            final boolean hotSwapClass,
            final List<String> binaryNames,
            final String probe,
            final Predicate<ProbeResponse> before,
            final Function<ProbeResponse, Predicate<ProbeResponse>> after,
            final TriumphExpect triumphExpect,
            final String restoreGonePath,
            final List<Mutation> mutations
        ) {
            this.id = id;
            this.layer = layer;
            this.description = description;
            this.hotSwapClass = hotSwapClass;
            this.binaryNames = binaryNames;
            this.probe = probe;
            this.before = before;
            this.after = after;
            this.triumphExpect = triumphExpect;
            this.restoreGonePath = restoreGonePath;
            this.mutations = mutations;
        }

        List<Change> sessionEdits(final ProbeResponse original) {
            if (!before.test(original)) {
                throw new IllegalStateException("Unexpected session baseline for " + id);
            }
            // Pin the entire rendered page, including whitespace and any browser script. Only
            // /probe has dynamic VM and bean identifiers, already checked by its JSON matcher.
            final Predicate<ProbeResponse> initial = probe.equals("/probe") ? before : exactBody(original.body());
            final Predicate<ProbeResponse> edited = after.apply(original);
            if (edited.test(original)) {
                throw new IllegalStateException("Session target already visible for " + id);
            }
            final Mutation edit = mutations.getFirst();
            final Change forward = of(id, layer, description, hotSwapClass, binaryNames, probe, initial, edited,
                triumphExpect, null, edit);
            final Change reverse = of(id, layer, "Revert " + description, hotSwapClass, binaryNames, probe,
                edited, initial, triumphExpect, null, Mutation.replace(edit.relative, edit.to, edit.from));
            return List.of(forward, reverse, forward);
        }

        static Change rendered(final String id, final String layer, final String description,
                               final boolean hotSwapClass, final List<String> binaryNames, final String probe,
                               final String oldText, final String newText, final TriumphExpect triumphExpect,
                               final String restoreGonePath, final Mutation... mutations) {
            final Predicate<ProbeResponse> before = switch (id) {
                case "gsp-layout" -> body(oldText).and(body("page-v1"));
                case "gsp-template" -> body(oldText);
                default -> renderedBody(oldText);
            };
            return new Change(id, layer, description, hotSwapClass, binaryNames, probe, before,
                baseline -> renderedEdit(baseline.body(), oldText, newText), triumphExpect,
                restoreGonePath, List.of(mutations));
        }

        static Change of(
            final String id,
            final String layer,
            final String description,
            final boolean hotSwapClass,
            final List<String> binaryNames,
            final String probe,
            final Predicate<ProbeResponse> before,
            final Predicate<ProbeResponse> after,
            final Mutation... mutations
        ) {
            return of(id, layer, description, hotSwapClass, binaryNames, probe, before, after,
                TriumphExpect.NONE, null, mutations);
        }

        static Change of(
            final String id,
            final String layer,
            final String description,
            final boolean hotSwapClass,
            final List<String> binaryNames,
            final String probe,
            final Predicate<ProbeResponse> before,
            final Predicate<ProbeResponse> after,
            final TriumphExpect triumphExpect,
            final String restoreGonePath,
            final Mutation... mutations
        ) {
            return new Change(id, layer, description, hotSwapClass, binaryNames, probe, before, ignored -> after,
                triumphExpect, restoreGonePath, List.of(mutations));
        }
    }

    private static final class Outcome {
        private final boolean matched;
        private final String body;
        private final ComparisonVisibility stability;

        private Outcome(final String body, final ComparisonVisibility stability) {
            this.matched = stability.confirmed();
            this.body = body == null ? "" : body;
            this.stability = stability;
        }
    }

    static final class Row {
        private final Mode mode;
        private final String changeId;
        private final String layer;
        private final String description;
        private final boolean applied;
        private final boolean samePid;
        private final boolean sameIdentity;
        private final double milliseconds;
        private final String detail;
        private final int iteration;
        private ComparisonMeasurements.Timings timings;
        String sessionStep = "";
        private String vm = "";
        private String control = "";
        private Double baselineCompileMillis;
        private Long compilerDaemonPid;
        ComparisonCpu.Summary cpu;
        String compileScope = "";
        String baselineScope = "";
        String nativeReload = "not-verified";
        final ComparisonVisibility stability;

        Row(
            final Mode mode,
            final String changeId,
            final String layer,
            final String description,
            final ComparisonVisibility stability,
            final boolean samePid,
            final boolean sameIdentity,
            final double milliseconds,
            final String detail,
            final int iteration
        ) {
            this.mode = mode;
            this.changeId = changeId;
            this.layer = layer;
            this.description = description;
            this.stability = stability;
            this.applied = stability.confirmed();
            this.samePid = samePid;
            this.sameIdentity = sameIdentity;
            this.milliseconds = applied ? stability.stableVisibleMillis() : milliseconds;
            this.detail = detail == null ? "" : detail;
            final Matcher scope = COMPILE_SCOPE.matcher(this.detail);
            if (mode == Mode.TRIUMPH && scope.find()) {
                compileScope = scope.group(1) + "/" + scope.group(2);
            }
            this.iteration = iteration;
            this.timings = ComparisonMeasurements.outcome(this.applied, changeId, this.detail).equals("run-failed")
                ? new ComparisonMeasurements.Timings(null, null, null, null, null, null, null, "unavailable")
                : ComparisonMeasurements.timings(this.applied, null, null, this.milliseconds,
                    milliseconds, null, null, "unavailable");
        }
    }
}
