package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Execution(ExecutionMode.SAME_THREAD)
final class FrameworkReloadProofTest {
    private static final Duration RELOAD_TIMEOUT = Duration.ofSeconds(60);
    private static final String ENHANCED_TIER = "[triumph] tier=IN_PLACE_ENHANCED applied=true";
    private static final String REBUILD_TIER = "[triumph] tier=CONTEXT_REBUILD applied=true";
    private static final String IN_PLACE_TIER = "[triumph] tier=IN_PLACE applied=true";

    @ParameterizedTest(name = "Spring service {0}")
    @MethodSource("springServiceDeltas")
    void springServiceReloadsInPlace(final String delta, final String expected, final String source) throws Exception {
        proveEnhanced("spring", "/tier15", springSource("MessageService.java"), source, expected, ';');
    }

    @ParameterizedTest(name = "Spring controller {0}")
    @MethodSource("springControllerDeltas")
    void springControllerReloadsInPlace(final String delta, final String expected, final String source) throws Exception {
        proveEnhanced("spring", "/tier15-controller", springSource("MessageController.java"), source, expected, ';');
    }

    @ParameterizedTest(name = "Grails service {0}")
    @MethodSource("grailsServiceDeltas")
    void grailsServiceReloadsInPlace(final String delta, final String expected, final String source) throws Exception {
        proveEnhanced("grails", "/tier15", grailsSource("services", "MessageService.java"), source, expected, '|');
    }

    @Test
    void springMvcAddsHandlerInPlaceButChangesAndRemovalRebuild() throws Exception {
        final Path source = springSource("MessageController.java");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        final String added = baseline.replaceFirst("\\n}\\s*$", """

                @GetMapping("/added/{item}")
                public java.util.Map<String, Object> added(
                    @org.springframework.web.bind.annotation.PathVariable("item") String item,
                    @org.springframework.web.bind.annotation.RequestParam("count") int count) {
                    final var result = new java.util.LinkedHashMap<String, Object>();
                    result.put("item", item);
                    result.put("count", count);
                    return result;
                }
            }
            """);
        try (ReloadProofServer server = start("spring")) {
            final String before = server.httpGet("/tier15-controller");
            awaitCompiler(server, "spring");
            final long started = System.nanoTime();
            server.replaceSource(source, added);
            final ProbeResponse json = server.awaitResponse("/added/book?count=7",
                "{\"item\":\"book\",\"count\":7}"::equals, RELOAD_TIMEOUT);
            System.out.println("MVC_MAPPING_VISIBLE_MILLIS=" + Duration.ofNanos(json.receivedAt() - started).toMillis());
            awaitLog(server, ENHANCED_TIER);
            final String afterAddition = server.httpGet("/tier15-controller");
            assertEquals(value(before, "identity", ';'), value(afterAddition, "identity", ';'));
            final String changed = added.replace("/added/{item}", "/changed/{item}")
                .replace("Object> added(", "Object> changed(")
                .replace("annotation.RequestParam(\"count\")", "annotation.RequestParam(\"quantity\")");
            server.replaceSource(source, changed);
            server.awaitHttp("/changed/pen?quantity=9", "{\"item\":\"pen\",\"count\":9}"::equals, RELOAD_TIMEOUT);
            assertHttpUnavailable(server, "/added/book?count=7");
            awaitLog(server, REBUILD_TIER);
            final String afterChange = server.httpGet("/tier15-controller");
            assertSamePid(afterAddition, afterChange, ';');
            assertNotEquals(value(afterAddition, "identity", ';'), value(afterChange, "identity", ';'));
            server.restoreSources();
            server.awaitHttp("/tier15-controller",
                body -> !value(afterChange, "identity", ';').equals(value(body, "identity", ';')), RELOAD_TIMEOUT);
            server.awaitLog(logs -> logs.split("tier=CONTEXT_REBUILD applied=true", -1).length >= 3,
                RELOAD_TIMEOUT, "mapping removal rebuild");
            assertHttpUnavailable(server, "/changed/pen?quantity=9");
            assertSamePid(before, server.httpGet("/tier15-controller"), ';');
            System.out.println(server.logs());
        }
    }

    @ParameterizedTest(name = "Grails controller {0}")
    @MethodSource("grailsControllerDeltas")
    void grailsControllerReloadsInPlace(final String delta, final String expected, final String source) throws Exception {
        proveEnhanced("grails", "/tier15-controller", grailsSource("controllers", "MessageController.java"), source,
            expected, '|');
    }

    @ParameterizedTest(name = "Grails rebuild {0}")
    @MethodSource("grailsRebuildCases")
    void grailsStructuralChangesRebuildContext(final RebuildCase proof) throws Exception {
        final Path source = repo().resolve(proof.relativeSource());
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        final String changed = proof.mutator().replace(baseline);
        assertNotEquals(baseline, changed, "Mutation must alter the source");
        try (ReloadProofServer server = start("grails")) {
            final String before = server.awaitHttp(proof.path(), artefactResponse(proof, proof.before()), Duration.ofMinutes(2));
            awaitCompiler(server, "grails");
            server.replaceSource(source, changed);
            final String after = server.awaitHttp(proof.path(), artefactResponse(proof, proof.after()), RELOAD_TIMEOUT);
            assertSamePid(before, after, '|');
            awaitLog(server, REBUILD_TIER);
            assertFalse(server.logs().contains(ENHANCED_TIER), server.logs());
            if (proof.identityKey() != null) {
                assertNotEquals(value(before, proof.identityKey(), '|'), value(after, proof.identityKey(), '|'),
                    "Context rebuild must refresh " + proof.identityKey());
            }
            server.restoreSources();
            server.awaitHttp(proof.path(), artefactResponse(proof, proof.before()), RELOAD_TIMEOUT);
        }
    }

    @Test
    void grailsTagLibBodyReloadsInPlaceWithIdentity() throws Exception {
        proveTagLibBody(false);
    }

    @Test
    void grailsTagLibBodyUpdatesRenderedGsp() throws Exception {
        proveTagLibBody(true);
    }

    @Test
    void grailsUrlMappingsReloadThroughContextRebuild() throws Exception {
        final Path source = grailsSource("controllers", "UrlMappings.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start("grails")) {
            assertEquals("grails-v1", server.awaitHttp("/mapped-probe", "grails-v1"::equals, Duration.ofMinutes(2)));
            final String before = server.httpGet("/tier15");
            awaitCompiler(server, "grails");
            server.replaceSource(source, baseline.replace("\"/mapped-probe\"(uri: \"/\")",
                "\"/mapped-probe-v2\"(uri: \"/\")"));
            assertEquals("grails-v1", server.awaitHttp("/mapped-probe-v2", "grails-v1"::equals, RELOAD_TIMEOUT));
            assertSamePid(before, server.httpGet("/tier15"), '|');
            awaitLog(server, REBUILD_TIER);
            assertHttpUnavailable(server, "/mapped-probe");
            server.restoreSources();
            server.awaitHttp("/mapped-probe", "grails-v1"::equals, RELOAD_TIMEOUT);
        }
    }

    @Test
    void grailsConfigurationReloadKeepsPidAndPort() throws Exception {
        proveConfiguration(false, false);
    }

    @Test
    void grailsSamePortHandoffKeepsPid() throws Exception {
        proveConfiguration(true, false);
    }

    @Test
    void grailsLoopbackFailoverKeepsPublicPortBound() throws Exception {
        proveConfiguration(false, true);
    }

    @Test
    void grailsDomainBehaviorAndMappingReloadThroughContextRebuild() throws Exception {
        final Path source = grailsSource("domain", "ReloadProbe.groovy");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        proveDomain(source, baseline.replace("'gorm-v1'", "'gorm-v2'"),
            "gorm-v2|artefact=true|mapped=true|properties=name,version");
        proveDomain(source, baseline.replaceFirst("(?m)^    String name(\\R)", "    String name$1    String reloadMarker$1"),
            "gorm-v1|artefact=true|mapped=true|properties=name,reloadMarker,version");
    }

    private static void proveEnhanced(
        final String framework,
        final String path,
        final Path sourcePath,
        final String source,
        final String expected,
        final char separator
    ) throws Exception {
        try (ReloadProofServer server = start(framework)) {
            final String baselineName = framework + "-v1";
            final String before = server.awaitHttp(path, messageResponse(separator, baselineName), Duration.ofMinutes(2));
            awaitCompiler(server, framework);
            server.replaceSource(sourcePath, source);
            final String after = server.awaitHttp(path, messageResponse(separator, expected), RELOAD_TIMEOUT);
            assertSamePid(before, after, separator);
            awaitLog(server, ENHANCED_TIER);
            assertEquals(value(before, "identity", separator), value(after, "identity", separator), server.logs());
            assertFalse(server.logs().contains(REBUILD_TIER), server.logs());
            server.restoreSources();
            server.awaitHttp(path, messageResponse(separator, baselineName), RELOAD_TIMEOUT);
        }
    }

    private static void proveTagLibBody(final boolean assertGsp) throws Exception {
        final Path source = grailsSource("taglib", "ProbeTagLib.java");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start("grails")) {
            final String before = server.awaitHttp("/taglib", tagResponse("taglib-v1", assertGsp), Duration.ofMinutes(2));
            if (assertGsp) {
                assertTrue(before.endsWith("gsp=taglib-v1"), before);
            }
            awaitCompiler(server, "grails");
            server.replaceSource(source, baseline.replace("return \"taglib-v1\";", "return \"taglib-v2-body\";"));
            final String after = server.awaitHttp("/taglib", tagResponse("taglib-v2-body", assertGsp || before.endsWith("gsp=taglib-v1")), RELOAD_TIMEOUT);
            for (String key : List.of("pid", "lookupIdentity", "tagLibIdentity")) {
                assertEquals(value(before, key, '|'), value(after, key, '|'), key);
            }
            awaitLog(server, IN_PLACE_TIER);
            // A request can see new code during redefinition, before framework refresh finishes.
            assertEquals(after, server.httpGet("/taglib"));
            assertFalse(server.logs().contains(REBUILD_TIER), server.logs());
            assertFalse(server.logs().contains(ENHANCED_TIER), server.logs());
            server.restoreSources();
            server.awaitHttp("/taglib", before::equals, RELOAD_TIMEOUT);
        }
    }

    private static void proveConfiguration(final boolean disableHolder, final boolean requireFailoverLog) throws Exception {
        final Path source = repo().resolve("samples/grails-sample/grails-app/conf/application.yml");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        try (ReloadProofServer server = start("grails", disableHolder ? List.of("-Dtriumph.reload.loopback-holder=false") : List.of())) {
            assertEquals("original", server.awaitHttp("/config", "original"::equals, Duration.ofMinutes(2)));
            final String before = server.httpGet("/tier15");
            awaitCompiler(server, "grails");
            server.replaceSource(source, baseline.replace("probe: original", "probe: changed-live"));
            assertEquals("changed-live", server.awaitHttp("/config", "changed-live"::equals, RELOAD_TIMEOUT));
            assertSamePid(before, server.httpGet("/tier15"), '|');
            awaitLog(server, REBUILD_TIER);
            if (requireFailoverLog) {
                assertTrue(server.logs().matches("(?s).*(not connector transfer|public loopback port stayed bound).*"), server.logs());
            }
            server.restoreSources();
            server.awaitHttp("/config", "original"::equals, RELOAD_TIMEOUT);
        }
    }

    private static void proveDomain(final Path source, final String changed, final String expected) throws Exception {
        try (ReloadProofServer server = start("grails")) {
            server.awaitHttp("/domain", "gorm-v1|artefact=true|mapped=true|properties=name,version"::equals, Duration.ofMinutes(2));
            final String before = server.httpGet("/tier15");
            awaitCompiler(server, "grails");
            server.replaceSource(source, changed);
            assertEquals(expected, server.awaitHttp("/domain", expected::equals, Duration.ofSeconds(75)));
            assertSamePid(before, server.httpGet("/tier15"), '|');
            awaitLog(server, REBUILD_TIER);
            assertTrue(server.logs().contains("GormEnhancer is a JVM-static registry keyed by entity class name"), server.logs());
            server.restoreSources();
            server.awaitHttp("/domain", "gorm-v1|artefact=true|mapped=true|properties=name,version"::equals, Duration.ofSeconds(75));
        }
    }

    private static ReloadProofServer start(final String framework) throws Exception {
        return start(framework, List.of());
    }

    private static ReloadProofServer start(final String framework, final List<String> extraJvmArgs) throws Exception {
        final Path jbr = jbr();
        final int port = ReloadProofServer.freePort();
        final List<String> jvmArgs = new java.util.ArrayList<>(extraJvmArgs);
        jvmArgs.add("-XX:+AllowEnhancedClassRedefinition");
        if ("grails".equals(framework)) {
            jvmArgs.add("-Dgrails.env=development");
            jvmArgs.add("-Dbase.dir=" + repo().resolve("samples/grails-sample").toAbsolutePath());
        }
        jvmArgs.add("-javaagent:" + requiredPath("triumph.agentJar"));
        jvmArgs.add("-cp");
        jvmArgs.add(Files.readString(requiredPath("triumph." + framework + "Classpath"), StandardCharsets.UTF_8));
        return ReloadProofServer.start(jbr, jvmArgs, System.getProperty("triumph." + framework + "Main"),
            List.of("--server.port=" + port), repo(), server -> {
                try {
                    server.httpGet("/tier15");
                    return server.logs().contains("Triumph Reload " + (framework.equals("grails") ? "Grails" : "Spring")
                        + " sample is running");
                } catch (IOException ignored) {
                    return false;
                }
            });
    }

    private static Path jbr() {
        final String configured = System.getProperty("triumph.jbrJava", "");
        assertTrue(!configured.isBlank(), "No JBR toolchain was resolved");
        final Path path = Path.of(configured);
        assertTrue(Files.isRegularFile(path), "JBR executable is invalid: " + path);
        return path;
    }

    /**
     * Waits until the engine has seeded its baseline and started watching. Launcher-mode samples
     * print "sample is running" after {@code engine.start()}; plugin auto-attach prints the
     * attacher line instead.
     */
    private static void awaitCompiler(final ReloadProofServer server, final String framework) {
        final String attached = "[triumph] attached " + (framework.equals("grails") ? "Grails" : "Spring")
            + " reload engine";
        server.awaitLog(logs -> logs.contains("sample is running") || logs.contains(attached),
            Duration.ofMinutes(2), "engine readiness");
    }

    private static void awaitLog(final ReloadProofServer server, final String expected) {
        final long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!server.logs().contains(expected) && System.nanoTime() < deadline) {
            sleep();
        }
        assertTrue(server.logs().contains(expected), server.logs());
    }

    private static void assertHttpUnavailable(final ReloadProofServer server, final String path) throws IOException {
        assertEquals(404, server.httpTry(path).status(), path);
    }

    static Predicate<String> messageResponse(final char separator, final String message) {
        final String delimiter = Pattern.quote(String.valueOf(separator));
        return Pattern.compile("pid=[1-9][0-9]*" + delimiter + "identity=[0-9]+" + delimiter
            + "message=" + Pattern.quote(message)).asMatchPredicate();
    }

    static Predicate<String> tagResponse(final String value, final boolean rendered) {
        // Some plain Gradle launches have no GSP renderer. Only the direct invocation test
        // allows that declared state. A stale or malformed rendered value always fails.
        final String result = Pattern.quote(value);
        return Pattern.compile("pid=[1-9][0-9]*\\|lookupIdentity=[0-9]+\\|tagLibIdentity=[0-9]+"
            + "\\|registered=true\\|invocation=" + result + "\\|gsp=(?:" + result
            + (rendered ? "" : "|unresolved|absent") + ")").asMatchPredicate();
    }

    private static Predicate<String> artefactResponse(final RebuildCase proof, final String value) {
        if (proof.path().equals("/taglib")) {
            return tagResponse(value.substring("invocation=".length()), false);
        }
        final String flag = proof.path().equals("/interceptor") ? "ran" : "registered";
        return Pattern.compile("pid=[1-9][0-9]*\\|identity=[0-9]+\\|" + Pattern.quote(proof.identityKey())
            + "=[0-9]+\\|" + flag + "=true\\|" + Pattern.quote(value)).asMatchPredicate();
    }

    private static void assertSamePid(final String before, final String after, final char separator) {
        assertEquals(value(before, "pid", separator), value(after, "pid", separator));
    }

    private static String value(final String response, final String key, final char separator) {
        final Map<String, String> values = Stream.of(response.split(java.util.regex.Pattern.quote(String.valueOf(separator))))
            .map(part -> part.split("=", 2))
            .filter(parts -> parts.length == 2)
            .collect(java.util.stream.Collectors.toMap(parts -> parts[0], parts -> parts[1]));
        final String value = values.get(key);
        assertTrue(value != null, "Missing " + key + " in " + response);
        return value;
    }

    private static Path requiredPath(final String property) {
        final String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing system property " + property);
        }
        return Path.of(value);
    }

    private static Path repo() {
        return requiredPath("triumph.repoRoot");
    }

    private static Path springSource(final String name) {
        return repo().resolve("samples/spring-sample/src/main/java/com/triumphinteractive/reload/samples/spring/" + name);
    }

    private static Path grailsSource(final String kind, final String name) {
        return repo().resolve("samples/grails-sample/grails-app/" + kind
            + "/com/triumphinteractive/reload/samples/grails/" + name);
    }

    private static void sleep() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static Stream<Arguments> springServiceDeltas() {
        return Stream.of(
            Arguments.of("pair", "spring-v2-enhanced|added-field-default-null", springService("spring-v2-enhanced|", true, true)),
            Arguments.of("field", "spring-v2-field|added-field-default-null", springService("spring-v2-field|", true, false)),
            Arguments.of("method", "spring-v2-method|added-method", springService("spring-v2-method|", false, true)));
    }

    private static String springService(final String prefix, final boolean field, final boolean method) {
        return "package com.triumphinteractive.reload.samples.spring;\n\nimport org.springframework.stereotype.Service;\n\n"
            + "/** Supplies the editable message returned by the sample HTTP endpoint. */\n@Service\npublic class MessageService {\n"
            + (field ? "    private String enhancedMarker;\n\n" : "")
            + "    public String message() {\n        return \"" + prefix + "\" + "
            + (method ? "addedObservation()" : "(enhancedMarker == null ? \"added-field-default-null\" : enhancedMarker)")
            + ";\n    }\n" + (method ? "\n    public String addedObservation() {\n        return "
            + (field ? "\"added-field-default-\" + (enhancedMarker == null ? \"null\" : enhancedMarker)" : "\"added-method\"")
            + ";\n    }\n" : "") + "}\n";
    }

    private static Stream<Arguments> grailsServiceDeltas() {
        return selected(Stream.of(
            Arguments.of("pair", "grails-v2-enhanced plus added-field-default-null", grailsService("grails-v2-enhanced plus ", true, true)),
            Arguments.of("field", "grails-v2-field plus added-field-default-null", grailsService("grails-v2-field plus ", true, false)),
            Arguments.of("method", "grails-v2-method plus added-method", grailsService("grails-v2-method plus ", false, true))));
    }

    private static String grailsService(final String prefix, final boolean field, final boolean method) {
        return springService(prefix, field, method).replace("samples.spring", "samples.grails")
            .replace(method ? "addedObservation" : "missing", "addedMethod");
    }

    private static Stream<Arguments> springControllerDeltas() throws IOException {
        return controllerDeltas("spring", ';');
    }

    private static Stream<Arguments> grailsControllerDeltas() throws IOException {
        return controllerDeltas("grails", '|');
    }

    private static Stream<Arguments> controllerDeltas(final String framework, final char ignored) throws IOException {
        final Path source = framework.equals("spring") ? springSource("MessageController.java")
            : grailsSource("controllers", "MessageController.java");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        final String separator = framework.equals("spring") ? "|" : " plus ";
        return Stream.of(
            Arguments.of("pair", framework + "-v2-enhanced" + separator + "added-field-default-null",
                controllerMutation(baseline, framework + "-v2-enhanced" + separator, true, true)),
            Arguments.of("field", framework + "-v2-field" + separator + "added-field-default-null",
                controllerMutation(baseline, framework + "-v2-field" + separator, true, false)),
            Arguments.of("method", framework + "-v2-method" + separator + "added-method",
                controllerMutation(baseline, framework + "-v2-method" + separator, false, true)));
    }

    private static String controllerMutation(final String baseline, final String prefix, final boolean field, final boolean method) {
        String changed = baseline;
        if (field) {
            changed = changed.replace("public class MessageController {", "public class MessageController {\n    private String enhancedMarker;");
        }
        final String expression = method ? "added()" : "(enhancedMarker == null ? \"added-field-default-null\" : enhancedMarker)";
        changed = changed.replace("message=\" + controllerMessage()", "message=\" + \"" + prefix + "\" + " + expression);
        if (method) {
            final String result = field ? "\"added-field-default-\" + (enhancedMarker == null ? \"null\" : enhancedMarker)" : "\"added-method\"";
            changed = changed.replaceFirst("\\n}\\s*$", "\n    public String added() {\n        return " + result + ";\n    }\n}\n");
        }
        return changed;
    }

    private static Stream<Arguments> grailsRebuildCases() {
        return Stream.of(
            Arguments.of(new RebuildCase("groovy-service", "samples/grails-sample/grails-app/services/com/triumphinteractive/reload/samples/grails/GroovyProbeService.groovy", "/groovy", "message=groovy-v1", "message=groovy-v2-enhanced plus added-field-default-null", "groovyServiceIdentity", source -> source.replace("class GroovyProbeService {", "class GroovyProbeService {\n    private String enhancedMarker").replace("return 'groovy-v1'", "return \"groovy-v2-enhanced plus added-field-default-\" + (enhancedMarker == null ? \"null\" : enhancedMarker)"))),
            Arguments.of(new RebuildCase("taglib", "samples/grails-sample/grails-app/taglib/com/triumphinteractive/reload/samples/grails/ProbeTagLib.java", "/taglib", "invocation=taglib-v1", "invocation=taglib-v2-enhanced plus added-field-default-null", "tagLibIdentity", source -> source.replace("public final class ProbeTagLib extends GroovyObjectSupport {", "public final class ProbeTagLib extends GroovyObjectSupport {\n    private String enhancedMarker;").replace("return \"taglib-v1\";", "return \"taglib-v2-enhanced plus added-field-default-\" + (enhancedMarker == null ? \"null\" : enhancedMarker);"))),
            Arguments.of(new RebuildCase("interceptor", "samples/grails-sample/grails-app/controllers/com/triumphinteractive/reload/samples/grails/EvidenceInterceptor.java", "/interceptor", "evidence=interceptor-v1", "evidence=interceptor-v2-enhanced plus added-field-default-null", "interceptorIdentity", source -> structuralJava(source, "public final class EvidenceInterceptor implements Interceptor {", "interceptor-v1", "interceptor-v2-enhanced plus "))),
            Arguments.of(new RebuildCase("command", "samples/grails-sample/grails-app/commands/com/triumphinteractive/reload/samples/grails/EvidenceCommand.java", "/command", "evidence=command-v1", "evidence=command-v2-enhanced plus added-field-default-null", "commandIdentity", source -> structuralJava(source, "public final class EvidenceCommand implements ApplicationCommand {", "command-v1", "command-v2-enhanced plus "))));
    }

    private static String structuralJava(final String source, final String declaration, final String oldValue, final String prefix) {
        return source.replace(declaration, declaration + "\n    private String enhancedMarker;")
            .replace("return \"" + oldValue + "\";", "return \"" + prefix
                + "added-field-default-\" + (enhancedMarker == null ? \"null\" : enhancedMarker);");
    }

    private static Stream<Arguments> selected(final Stream<Arguments> arguments) {
        final String selected = System.getProperty("triumph.proofDelta", "all");
        return "all".equals(selected) ? arguments : arguments.filter(argument -> selected.equals(argument.get()[0]));
    }

    @FunctionalInterface
    private interface Mutator {
        String replace(String source);
    }

    private record RebuildCase(String name, String relativeSource, String path, String before, String after,
                               String identityKey, Mutator mutator) {
        @Override
        public String toString() {
            return name;
        }
    }
}
