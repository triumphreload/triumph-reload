package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Layer-by-layer reload proofs against the 50-domain Grails scale fixture. */
@Execution(ExecutionMode.SAME_THREAD)
final class ScaleReloadProofTest {
    private static final Duration STARTUP = Duration.ofMinutes(4);
    private static final Duration RELOAD = Duration.ofSeconds(90);
    private static final String REBUILD = "[triumph] tier=CONTEXT_REBUILD applied=true";
    private static final String IN_PLACE = "[triumph] tier=IN_PLACE applied=true";
    private static final String ENHANCED = "[triumph] tier=IN_PLACE_ENHANCED applied=true";
    private static Path classOutput;
    private static Path resourceOutput;
    private static Path classSnapshot;
    private static Path resourceSnapshot;

    @BeforeAll
    static void snapshotPublishedOutput() throws Exception {
        final Path root = Path.of(System.getProperty("triumph.repoRoot"));
        classOutput = root.resolve("samples/grails-scale/build/classes/groovy/main");
        resourceOutput = root.resolve("samples/grails-scale/build/resources/main");
        classSnapshot = Files.createTempDirectory("grails-scale-classes-");
        resourceSnapshot = Files.createTempDirectory("grails-scale-resources-");
        copyTree(classOutput, classSnapshot);
        copyTree(resourceOutput, resourceSnapshot);
    }

    @AfterEach
    void restorePublishedOutput() throws Exception {
        restoreTree(classSnapshot, classOutput);
        restoreTree(resourceSnapshot, resourceOutput);
    }

    @AfterAll
    static void deletePublishedOutputSnapshots() throws Exception {
        deleteTree(classSnapshot);
        deleteTree(resourceSnapshot);
    }

    @Test
    void groovyControllerBodyKeepsPidAndControllerIdentity() throws Exception {
        final Path source = source("controllers", "CustomerController.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            assertEquals("controller-v1", server.httpGet("/customer/evidenceAction"));
            awaitCompiler(server);
            final String marker = "render text: 'controller-v1',";
            server.replaceSource(source, baseline.replaceFirst(marker, "render text: 'controller-v2',"));
            server.awaitHttp("/customer/evidenceAction", "controller-v2"::equals, RELOAD);
            final String after = server.httpGet("/probe");
            assertSamePid(before, after);
            assertEquals(value(before, "probeControllerIdentity"), value(after, "probeControllerIdentity"));
            awaitLog(server, IN_PLACE);
            assertEquals("controller-v2", server.httpGet("/customer/evidenceAction"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
        }
    }

    @Test
    void gormDataServiceBodyKeepsPid() throws Exception {
        final Path source = source("services", "CustomerService.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            awaitCompiler(server);
            server.replaceSource(source, baseline.replace("'scale-v1'", "'scale-v2'"));
            final String after = server.awaitHttp("/probe",
                body -> ScaleComparisonProofTest.probeBody("scale-v2", "interceptor-v1", false, "bootstrap-v1")
                    .test(new ProbeResponse(200, body)), RELOAD);
            assertEquals(before.replace("scale-v1", "scale-v2"), after);
            awaitLog(server, IN_PLACE);
            assertEquals(after, server.httpGet("/probe"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
            assertFalse(server.logs().contains(ENHANCED), server.logs());
        }
    }

    @Test
    void enhancedFinderUsesTheExistingTransactionalServiceAcrossSubsequentBodyEdit() throws Exception {
        final Path source = source("services", "CustomerService.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        final String declaration = "abstract List<Customer> findAllByStatus(String status)";
        final String added = baseline.replace(declaration,
            declaration + "\n    abstract Customer findByName(String name)");
        assertNotEquals(baseline, added);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            awaitCompiler(server);
            server.replaceSource(source, added);
            final String edited = server.awaitHttp("/probe",
                body -> ScaleComparisonProofTest.probeBody("scale-v1", "interceptor-v1", true, "bootstrap-v1")
                    .test(new ProbeResponse(200, body)), RELOAD);
            assertSamePid(before, edited);
            assertEquals(value(before, "customerServiceIdentity"), value(edited, "customerServiceIdentity"), server::logs);
            assertEquals(value(before, "probeControllerIdentity"), value(edited, "probeControllerIdentity"));
            awaitLog(server, ENHANCED);
            awaitLog(server, "(paired-finder)");
            assertEquals(edited, server.httpGet("/probe"));
            final int nextEdit = server.logLength();
            server.replaceSource(source, added.replace("'scale-v1'", "'scale-v2'"));
            final String expected = edited.replace("scale-v1", "scale-v2");
            server.awaitHttp("/probe", expected::equals, RELOAD);
            awaitLog(server, IN_PLACE, nextEdit);
            assertEquals(expected, server.httpGet("/probe"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
        }
    }

    @Test
    void domainPersistentPropertyRequiresContextRebuild() throws Exception {
        final Path source = source("domain", "Customer.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            assertEquals("baseline", server.httpGet("/probe/domainPersistence"));
            awaitCompiler(server);
            server.replaceSource(source, baseline.replaceFirst(
                "(?m)^    String name\\R",
                "    String name\n    String reloadMarker\n"));
            server.awaitHttp("/probe/domainPersistence", "property-verified"::equals, RELOAD);
            assertSamePid(before, server.httpGet("/probe"));
            awaitLog(server, REBUILD);
            assertNotEquals(value(before, "customerServiceIdentity"),
                value(server.httpGet("/probe"), "customerServiceIdentity"));
        }
    }

    @Test
    void gspBodyUpdatesWithoutContextRebuild() throws Exception {
        final Path source = repo().resolve("samples/grails-scale/grails-app/views/probe/status.gsp");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            final String beforeGsp = probeGet(server, "/probe/gsp");
            assertEquals("gsp-v1", beforeGsp.strip());
            awaitCompiler(server);
            server.replaceSource(source, baseline.replace("gsp-v1", "gsp-v2"));
            server.awaitHttp("/probe/gsp", beforeGsp.replace("gsp-v1", "gsp-v2")::equals, RELOAD);
            assertSamePid(before, server.httpGet("/probe"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
        }
    }

    @Test
    void firstPageRequestAfterBrowserReloadEventReturnsTheEditedHtml() throws Exception {
        final Path source = repo().resolve("samples/grails-scale/grails-app/views/probe/page.gsp");
        final String original = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = server.httpGet("/probe/page");
            assertTrue(before.contains("src=\"/__triumph/client.js\""), before);
            assertTrue(server.httpGet("/__triumph/client.js").contains("location.reload()"));
            final var expected = ScaleComparisonProofTest.renderedEdit(before, "page-v1", "page-v2");
            final var events = (java.net.HttpURLConnection) server.endpoint("/__triumph/events").toURL().openConnection();
            events.setInstanceFollowRedirects(false);
            events.setConnectTimeout(2_000);
            events.setReadTimeout(30_000);
            events.setRequestProperty("Accept", "text/event-stream");
            try (var stream = new java.io.BufferedReader(new java.io.InputStreamReader(
                    events.getInputStream(), StandardCharsets.UTF_8))) {
                assertEquals(200, events.getResponseCode());
                assertTrue(events.getContentType().startsWith("text/event-stream"));
                assertTrue(stream.readLine().startsWith("retry:"));
                assertEquals("", stream.readLine());
                assertEquals("checkpoint", browserEvent(stream, System.nanoTime() + Duration.ofSeconds(5).toNanos()));
                final long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                server.replaceSource(source, original.replace("page-v1", "page-v2"));
                assertEquals("reload", browserEvent(stream, deadline));
                final ProbeResponse after = server.httpTry("/probe/page", 2_000, 3_000);
                assertTrue(expected.test(after), after.body());
                assertTrue(after.receivedAt() <= deadline, "Edited page took over 30 seconds");
            } finally {
                events.disconnect();
            }
        }
    }

    private static String browserEvent(final java.io.BufferedReader stream, final long deadline) throws IOException {
        String event = null;
        boolean data = false;
        while (System.nanoTime() <= deadline) {
            final String line = stream.readLine();
            if (line == null) {
                break;
            }
            if (line.startsWith("event: ")) {
                event = line.substring(7);
            } else if (line.startsWith("data:")) {
                data = true;
            } else if (line.isEmpty() && event != null && data) {
                return event;
            }
        }
        throw new IOException("No complete browser event received before deadline");
    }

    @Test
    void tagLibBodyKeepsPid() throws Exception {
        final Path source = source("taglib", "ScaleTagLib.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            final String beforeTag = probeGet(server, "/probe/taglib");
            assertEquals("taglib-v1", beforeTag.strip());
            awaitCompiler(server);
            server.replaceSource(source, baseline.replace("'taglib-v1'", "'taglib-v2'"));
            server.awaitHttp("/probe/taglib", beforeTag.replace("taglib-v1", "taglib-v2")::equals, RELOAD);
            assertSamePid(before, server.httpGet("/probe"));
            awaitLog(server, IN_PLACE);
            assertEquals(beforeTag.replace("taglib-v1", "taglib-v2"), server.httpGet("/probe/taglib"));
            assertEquals(before, server.httpGet("/probe"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
        }
    }

    @Test
    void commandLimitChangesAndRevertsInTheSameApplication() throws Exception {
        final Path source = source("controllers", "NameCommand.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            assertEquals("outcome=rejected", server.httpGet("/probe/command"));
            awaitCompiler(server);
            for (final boolean edit : List.of(true, false)) {
                final int offset = server.logLength();
                final String expected = edit ? "outcome=accepted" : "outcome=rejected";
                server.replaceSource(source, edit ? baseline.replace("maxSize: 5", "maxSize: 40") : baseline);
                server.awaitHttp("/probe/command", expected::equals, RELOAD);
                server.awaitLog(ignored -> server.logsFrom(offset).contains(IN_PLACE), RELOAD, "in-place constraint reload");
                if (Boolean.getBoolean("triumph.verifyGroovyWorker")) {
                    verifyEdit(server, server.logsFrom(offset));
                }
                assertEquals(expected, server.httpGet("/probe/command"));
                assertEquals(before, server.httpGet("/probe"));
                assertFalse(server.logs().contains(REBUILD), server.logs());
            }
        }
    }

    @Test
    void interceptorBodyKeepsPid() throws Exception {
        final Path source = source("controllers", "ScaleInterceptor.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            assertTrue(before.contains("\"interceptor\":\"interceptor-v1\""), before);
            awaitCompiler(server);
            server.replaceSource(source, baseline.replace("'interceptor-v1'", "'interceptor-v2'"));
            final String after = server.awaitHttp("/probe",
                body -> ScaleComparisonProofTest.probeBody("scale-v1", "interceptor-v2", false, "bootstrap-v1")
                    .test(new ProbeResponse(200, body)), RELOAD);
            assertSamePid(before, after);
            awaitLog(server, IN_PLACE);
            assertEquals(after, server.httpGet("/probe"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
        }
    }

    @Test
    void i18nUpdatesWithoutContextRebuild() throws Exception {
        final Path source = repo().resolve("samples/grails-scale/grails-app/i18n/messages.properties");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            assertEquals("scale-v1", server.httpGet("/probe/i18n"));
            awaitCompiler(server);
            server.replaceSource(source, baseline.replace("sample.greeting=scale-v1", "sample.greeting=scale-v2"));
            assertEquals("scale-v2", server.awaitHttp("/probe/i18n", "scale-v2"::equals, RELOAD));
            assertSamePid(before, server.httpGet("/probe"));
            assertFalse(server.logs().contains(REBUILD), server.logs());
        }
    }

    @Test
    void urlMappingsReloadThroughContextRebuild() throws Exception {
        final Path source = source("controllers", "UrlMappings.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start()) {
            final String before = ready(server);
            awaitCompiler(server);
            server.replaceSource(source, baseline.replace(
                "\"/probe\"(controller: \"probe\", action: \"index\")",
                "\"/probe-v2\"(controller: \"probe\", action: \"index\")"));
            final String after = server.awaitHttp("/probe-v2",
                body -> ScaleComparisonProofTest.probeBody("scale-v1", null, false, "bootstrap-v1")
                    .test(new ProbeResponse(200, body)), RELOAD);
            assertSamePid(before, after);
            assertNotEquals(value(before, "probeControllerIdentity"), value(after, "probeControllerIdentity"));
            assertNotEquals(value(before, "customerServiceIdentity"), value(after, "customerServiceIdentity"));
            awaitLog(server, REBUILD);
            assertFalse(server.logs().contains(ENHANCED), server.logs());
            assertTrue(ScaleComparisonProofTest.normalProbe().test(server.httpTry("/probe")),
                "The Grails catch-all still maps /probe to ProbeController.index after the explicit mapping moves.");
        }
    }

    private static String ready(final ReloadProofServer server) {
        return server.awaitHttp("/probe", body -> ScaleComparisonProofTest.probeBody("scale-v1", "interceptor-v1", false, "bootstrap-v1")
                    .test(new ProbeResponse(200, body)), STARTUP);
    }

    private static String probeGet(final ReloadProofServer server, final String path) throws IOException {
        try {
            return server.httpGet(path);
        } catch (IOException exception) {
            throw new IOException(exception.getMessage() + System.lineSeparator() + server.logs(), exception);
        }
    }

    private static ReloadProofServer start() throws Exception {
        final Path jbr = jbr();
        final int port = ReloadProofServer.freePort();
        final ReloadProofServer server = ReloadProofServer.start(
            jbr,
            List.of(
                "-XX:+AllowEnhancedClassRedefinition",
                "-Dgrails.env=development",
                "-Dtriumph.reload.baselineWarmup=sync",
                "-Dtriumph.reload.experimentalGroovyWorker="
                    + (Boolean.getBoolean("triumph.verifyGroovyWorker") ? "verify" : "off"),
                "-Dtriumph.proof.disable-native-reload=true",
                "-Dbase.dir=" + repo().resolve("samples/grails-scale").toAbsolutePath(),
                "-javaagent:" + required("triumph.agentJar"),
                "-cp",
                Files.readString(required("triumph.grailsScaleClasspath"), StandardCharsets.UTF_8)),
            System.getProperty("triumph.grailsScaleMain"),
            List.of("--server.port=" + port),
            repo(),
            candidate -> {
                try {
                    return candidate.httpGet("/probe").contains("\"message\":\"scale-v1\"")
                        && candidate.logs().contains("Grails scale app is running");
                } catch (IOException ignored) {
                    return false;
                }
            }, STARTUP);
        if (!server.logs().contains("Using published compilation provenance")) {
            try (server) {
                throw new AssertionError("Scale startup must reuse the published ownership baseline instead of "
                    + "compiling the entire fixture twice. Logs:\n" + server.logs());
            }
        }
        if (Boolean.getBoolean("triumph.verifyGroovyWorker")
            && (!server.logs().contains("mode=verify purpose=baseline sources=1 success=true")
                || server.logs().contains("Groovy worker rejected"))) {
            try (server) {
                throw new AssertionError("Missing worker baseline verification. " + server.logs());
            }
        }
        return server;
    }

    private static Path jbr() {
        final String configured = System.getProperty("triumph.jbrJava", "");
        assertTrue(!configured.isBlank(), "No JBR toolchain was resolved");
        final Path path = Path.of(configured);
        assertTrue(Files.isRegularFile(path), "JBR executable is invalid: " + path);
        return path;
    }

    private static void awaitCompiler(final ReloadProofServer server) {
        try {
            Thread.sleep(2_000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static void verifyEdit(final ReloadProofServer server, final String logs) {
        final var baseline = java.util.regex.Pattern.compile("Groovy worker pid=([0-9]+) mode=verify purpose=baseline")
            .matcher(server.logs());
        assertTrue(baseline.find(), "Missing worker PID");
        assertFalse(server.logs().contains("Groovy worker rejected"), "Worker failed");
        ScaleComparisonProofTest.requireWorkerEdit(logs, baseline.group(1), "verify");
    }

    private static void awaitLog(final ReloadProofServer server, final String expected) {
        awaitLog(server, expected, 0);
    }

    private static void awaitLog(final ReloadProofServer server, final String expected, final int offset) {
        server.awaitLog(ignored -> server.logsFrom(offset).contains(expected), Duration.ofSeconds(20), expected);
        if (Boolean.getBoolean("triumph.verifyGroovyWorker")
            && (IN_PLACE.equals(expected) || ENHANCED.equals(expected) || REBUILD.equals(expected))) {
            verifyEdit(server, server.logsFrom(offset));
        }
    }

    private static void assertSamePid(final String before, final String after) {
        assertEquals(value(before, "pid"), value(after, "pid"));
    }

    private static String value(final String response, final String key) {
        final Matcher matcher = Pattern.compile(
            "\\\"" + Pattern.quote(key) + "\\\"\\s*:\\s*(?:\\\"([^\\\"]*)\\\"|(-?\\d+))")
            .matcher(response);
        assertTrue(matcher.find(), "Missing " + key + " in " + response);
        return matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
    }

    private static Path source(final String kind, final String name) {
        return repo().resolve("samples/grails-scale/grails-app/" + kind
            + "/com/triumphinteractive/reload/samples/grailsscale/" + name);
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

    private static void copyTree(final Path source, final Path target) throws IOException {
        if (!Files.isDirectory(source)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(source)) {
            for (final Path path : paths.toList()) {
                final Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void restoreTree(final Path snapshot, final Path target) throws IOException {
        if (snapshot == null || !Files.isDirectory(snapshot)) {
            return;
        }
        deleteTree(target);
        copyTree(snapshot, target);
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
}
