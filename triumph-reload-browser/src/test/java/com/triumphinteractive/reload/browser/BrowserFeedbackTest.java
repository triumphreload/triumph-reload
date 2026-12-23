package com.triumphinteractive.reload.browser;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.TestAbortedException;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import com.triumphinteractive.reload.core.ChangeKind;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.FileChange;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ReloadEngine;

class BrowserFeedbackTest {
    private static final BrowserConfig CONFIG = new BrowserConfig(true, "/__triumph");
    private static final String HTML = "<html><body>caf\u00e9</body></html>";

    @AfterEach
    void restoreProperties() {
        System.clearProperty(BrowserConfig.ENABLED);
        System.clearProperty(BrowserConfig.PATH);
        System.clearProperty(BrowserReloadListener.SOURCE_ROOTS);
    }

    @Test
    void onlySuccessfulTerminalCallbackRefreshes() {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserReloadListener listener = new BrowserReloadListener(bus);
        listener.onClassified(css(), ReloadTier.RESOURCE);
        listener.onReloadStarted(ReloadTier.RESOURCE);
        assertNull(bus.last());
        listener.onReloadCompleted(ReloadTier.RESOURCE, true, "committed", Duration.ZERO);
        assertEquals("stylesheet", bus.last().type());
        assertTrue(bus.last().data().contains("site.css"));
        listener.onReloadCompleted(ReloadTier.IN_PLACE, false, "vetoed", Duration.ZERO);
        assertEquals("error", bus.last().type());
        assertFalse(bus.last().data().contains("\"applied\":true"));
        listener.onReloadFailed(ReloadTier.IN_PLACE, new IllegalStateException("Example.java:12: error: bad syntax"));
        assertTrue(bus.last().data().contains("\"line\":12"));
        assertTrue(bus.last().data().contains("bad syntax"));
        assertEquals(bus.last(), bus.replayAfter(null));
        listener.onReloadCompleted(ReloadTier.IN_PLACE, true, "committed", Duration.ZERO);
        assertEquals("reload", bus.last().type());
        assertEquals("checkpoint", bus.replayAfter(null).type());
    }

    @Test
    void actualEngineRefreshesOnlyAfterResourceHandlerCommitsAndReportsVetoAsError(@TempDir final Path temp)
        throws Exception {
        final Path source = Files.createDirectories(temp.resolve("src"));
        final Path output = Files.createDirectories(temp.resolve("out"));
        final Path html = source.resolve("page.html");
        Files.writeString(html, HTML);
        final BrowserEventBus bus = new BrowserEventBus();
        final java.util.concurrent.atomic.AtomicBoolean committed = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean veto = new java.util.concurrent.atomic.AtomicBoolean();
        try (ReloadEngine engine = new ReloadEngine(EngineConfig.of(List.of(source), output),
            new BrowserReloadListener(bus), sources -> { throw new AssertionError("unexpected rebuild"); },
            resources -> {
                assertNull(bus.last(), "no refresh during resource publication or eviction");
                if (veto.get()) {
                    return com.triumphinteractive.reload.engine.EvictionOutcome.failure(0, Duration.ZERO, "vetoed");
                }
                committed.set(true);
                return com.triumphinteractive.reload.engine.EvictionOutcome.success(1, Duration.ZERO, "committed");
            })) {
            assertTrue(engine.reloadNow(List.of(html)).applied());
            assertTrue(committed.get());
            assertEquals("reload", bus.last().type());
            bus.clear();
            veto.set(true);
            Files.writeString(html, HTML + "changed");
            assertFalse(engine.reloadNow(List.of(html)).applied());
            assertEquals("error", bus.last().type());
        }
    }

    @Test
    void actualEngineFailedCompileEmitsDiagnosticsNotRefresh(@TempDir final Path temp) throws Exception {
        final Path source = Files.createDirectories(temp.resolve("src"));
        final Path output = Files.createDirectories(temp.resolve("out"));
        final Path broken = source.resolve("Broken.java");
        Files.writeString(broken, "class Broken { this is invalid; }");
        final BrowserEventBus bus = new BrowserEventBus();
        try (ReloadEngine engine = new ReloadEngine(EngineConfig.of(List.of(source), output),
            new BrowserReloadListener(bus))) {
            assertFalse(engine.reloadNow(List.of(broken)).applied());
        }
        assertEquals("error", bus.last().type());
        assertTrue(bus.last().data().contains("Broken.java"), bus.last().data());
        assertTrue(bus.last().data().contains("\"diagnostics\":[{"));
    }

    @Test
    void htmlInjectionPreservesCharsetAndReplacesContentLength() throws Exception {
        final MockHttpServletResponse response = filter((request, raw) -> {
            final HttpServletResponse http = (HttpServletResponse) raw;
            http.setContentType("text/html;charset=UTF-8");
            http.setContentLength(HTML.getBytes(StandardCharsets.UTF_8).length);
            http.getWriter().write(HTML);
        });
        assertTrue(response.getContentAsString().contains("caf\u00e9"));
        assertTrue(response.getContentAsString().contains("src=\"/__triumph/client.js\""));
        assertEquals(response.getContentAsByteArray().length, response.getContentLength());
        assertTrue(response.getContentAsString().endsWith("</script></body></html>"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0130", "\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130\u0130"})
    void bodySearchPreservesUnicodeOffsetsAndMatchesLastMixedCaseTag(final String text) {
        final String prefix = "<body>" + text + "</body><BoDy>" + text;
        final String suffix = "</bOdY>";
        assertEquals(prefix + BrowserClientScript.element(CONFIG) + suffix,
            BrowserClientScript.inject(prefix + suffix, CONFIG));
        assertNull(BrowserClientScript.inject("<body>" + text, CONFIG));
    }

    @Test
    void jsonAndFlushedAndAlreadyCommittedResponsesAreUntouched() throws Exception {
        assertEquals(HTML, filter((request, response) -> {
            response.setContentType("application/json");
            response.getWriter().write(HTML);
        }).getContentAsString());
        assertEquals(HTML, filter((request, response) -> {
            response.setContentType("text/html");
            response.getWriter().write(HTML);
            response.getWriter().flush();
        }).getContentAsString());
        assertEquals(HTML, filter((request, response) -> {
            response.setContentType("text/html");
            response.getWriter().write(HTML);
            response.flushBuffer();
        }).getContentAsString());
        final MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType("text/html");
        response.getWriter().write(HTML);
        response.flushBuffer();
        new BrowserScriptFilter(CONFIG).doFilter(request(), response, (req, res) -> assertSame(response, res));
        assertEquals(HTML, response.getContentAsString());
    }

    @Test
    void compressedAndOversizedAndAsyncResponsesAreUntouched() throws Exception {
        final ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(zipped)) {
            gzip.write(HTML.getBytes(StandardCharsets.UTF_8));
        }
        assertArrayEquals(zipped.toByteArray(), filter((request, response) -> {
            response.setContentType("text/html");
            ((HttpServletResponse) response).setHeader("Content-Encoding", "gzip");
            response.getOutputStream().write(zipped.toByteArray());
        }).getContentAsByteArray());
        final String large = "x".repeat(2_000_001) + HTML;
        assertEquals(large, filter((request, response) -> {
            response.setContentType("text/html");
            response.getWriter().write(large);
        }).getContentAsString());
        assertEquals(HTML, filter((request, response) -> {
            response.setContentType("text/html");
            request.startAsync();
            response.getWriter().write(HTML);
        }).getContentAsString());
    }

    @Test
    void resetBufferDiscardsPendingNonHtmlWriterCharacters() throws Exception {
        assertEquals("fresh", filter((request, response) -> {
            response.setContentType("text/plain");
            final java.io.PrintWriter writer = response.getWriter();
            writer.write("stale");
            response.resetBuffer();
            writer.write("fresh");
        }).getContentAsString());
    }

    @Test
    void obtainingWriterLocksEncodingUntilFullReset() throws Exception {
        final MockHttpServletResponse response = filter((request, raw) -> {
            final HttpServletResponse http = (HttpServletResponse) raw;
            http.setContentType("text/plain;charset=UTF-8");
            final java.io.PrintWriter writer = http.getWriter();
            http.setCharacterEncoding("UTF-16");
            assertEquals("UTF-8", http.getCharacterEncoding());
            http.setCharacterEncoding(StandardCharsets.UTF_16);
            assertEquals("UTF-8", http.getCharacterEncoding());
            http.setContentType("text/plain;charset=ISO-8859-1");
            assertEquals("UTF-8", http.getCharacterEncoding());
            http.setLocale(java.util.Locale.JAPAN);
            assertEquals("UTF-8", http.getCharacterEncoding());
            writer.write("caf\u00e9");
        });
        assertArrayEquals("caf\u00e9".getBytes(StandardCharsets.UTF_8), response.getContentAsByteArray());
        assertEquals("UTF-8", response.getCharacterEncoding());
        final MockHttpServletResponse reset = filter((request, http) -> {
            http.setCharacterEncoding("UTF-8");
            http.getWriter().write("discarded");
            http.reset();
            http.setCharacterEncoding("UTF-16");
            assertEquals("UTF-16", http.getCharacterEncoding());
            http.getWriter().write("fresh");
        });
        assertArrayEquals("fresh".getBytes(StandardCharsets.UTF_16), reset.getContentAsByteArray());
    }

    @ParameterizedTest
    @CsvSource({"false,text/html", "true,text/html", "false,text/plain", "true,text/plain"})
    void contentTypeHeadersHonorWriterCharsetLock(final boolean add, final String type) throws Exception {
        final MockHttpServletResponse response = filter((request, raw) -> {
            final HttpServletResponse http = (HttpServletResponse) raw;
            http.setContentType(type + ";charset=UTF-8");
            final java.io.PrintWriter writer = http.getWriter();
            if (add) {
                http.addHeader("cOnTeNt-TyPe", type + ";charset=UTF-16");
            } else {
                http.setHeader("cOnTeNt-TyPe", type + ";charset=UTF-16");
            }
            assertEquals("UTF-8", http.getCharacterEncoding());
            assertEquals(type + ";charset=UTF-8", http.getHeader("Content-Type"));
            writer.write(HTML);
        });
        final String expected = "text/html".equals(type) ? BrowserClientScript.inject(HTML, CONFIG) : HTML;
        assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), response.getContentAsByteArray());
        assertEquals("UTF-8", response.getCharacterEncoding());
        assertEquals(type + ";charset=UTF-8", response.getContentType());
    }

    @Test
    void freshConnectionReceivesCheckpointAndReconnectReplaysMissedSuccessWithoutReloadLoop() {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventBus.BrowserEvent initial = bus.replayAfter(null);
        assertNotNull(initial, "a fresh SSE connection must establish Last-Event-ID before any reload");
        assertEquals("checkpoint", initial.type());
        final BrowserEventBus.BrowserEvent missed = bus.publish("reload", "{}");
        assertEquals(missed, bus.replayAfter(initial.id()));
        assertEquals("checkpoint", bus.replayAfter(null).type(), "a fresh document must not replay reload");
        assertEquals(missed.id(), bus.replayAfter(null).id());
        assertNull(bus.replayAfter(missed.id()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stylesheet", "error", "reload"})
    void reconnectGapCannotHideMissedReload(final String latestType) {
        final BrowserEventBus bus = new BrowserEventBus();
        final String checkpoint = bus.replayAfter(null).id();
        bus.publish("reload", "{}");
        final BrowserEventBus.BrowserEvent latest = bus.publish(latestType, "{\"files\":[\"site.css\"]}");
        final BrowserEventBus.BrowserEvent replay = bus.replayAfter(checkpoint);
        assertNotNull(replay);
        assertEquals("reload", replay.type(), "missing event history must force a full document reload");
        assertEquals(latest.id(), replay.id());
        assertNull(bus.replayAfter(replay.id()));
    }

    @Test
    void reconnectReplaysSingleMissedStylesheetWithoutFullReload() {
        final BrowserEventBus bus = new BrowserEventBus();
        final String checkpoint = bus.replayAfter(null).id();
        final BrowserEventBus.BrowserEvent stylesheet = bus.publish("stylesheet", "{\"files\":[\"site.css\"]}");
        assertEquals(stylesheet, bus.replayAfter(checkpoint));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "C:\\work\\shop\\src\\main\\resources\\static\\css\\site.css, /css/site.css",
        "/home/me/shop/src/main/resources/static/css/site.css, /css/site.css",
        "/home/me/shop/src/main/resources/static/site.css, /site.css",
        "/home/me/shop/src/main/resources/public/css/site.css, /css/site.css",
        "/home/me/shop/src/main/resources/resources/css/site.css, /css/site.css",
        "/home/me/shop/src/main/resources/META-INF/resources/css/site.css, /css/site.css",
        "/home/me/shop/src/main/resources/static/vendor/static/site.css, /vendor/static/site.css",
        "/home/static/shop/src/main/resources/static/css/site.css, /css/site.css",
        "/home/me/shop/src/main/webapp/css/site.css, /css/site.css",
        "C:\\work\\shop\\grails-app\\assets\\stylesheets\\theme\\site.css, /assets/theme/site.css",
        "/work/src/main/webapp/inner/src/main/resources/static/css/site.css, /css/site.css",
        "/work/src/main/webapp/inner/grails-app/assets/stylesheets/site.css, /assets/site.css",
        "/work/src/main/resources/static/inner/src/main/webapp/css/site.css, /css/site.css",
        "/work/grails-app/assets/inner/src/main/resources/public/site.css, /site.css",
        "/work/src/main/webapp/src/main/webapp/css/site.css, /css/site.css",
        "/work/src/main/webapp/static/css/site.css, /static/css/site.css"
    })
    void mapsStylesheetFilesToServedUrls(final String file, final String expected) {
        assertEquals(java.util.Optional.of(expected), BrowserReloadListener.webPath(file, List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/home/me/shop/src/main/resources/templates/mail.css",
        "/work/src/main/webapp/inner/src/main/resources/templates/mail.css",
        "/home/me/shop/other/site.css",
        "/home/public/shop/other/site.css",
        "/srv/static/checkout/shop/css/site.css",
        "/home/me/shop/web/static/css/site.css",
        "C:\\public\\shop\\css\\site.css",
        "site.css"
    })
    void unmappedStylesheetReloadsThePageWithoutLeakingItsPath(final String file) {
        assertEquals(java.util.Optional.empty(), BrowserReloadListener.webPath(file, List.of()));
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserReloadListener listener = new BrowserReloadListener(bus);
        // One mapped file must not hide the unmapped one.
        listener.onClassified(new ChangeSet(List.of(css().changes().getFirst(),
            new FileChange(Path.of(file), ChangeKind.MODIFIED, null, null))), ReloadTier.RESOURCE);
        listener.onReloadCompleted(ReloadTier.RESOURCE, true, "committed", Duration.ZERO);

        assertEquals("reload", bus.last().type());
        assertFalse(bus.last().data().contains(".css"), bus.last().data());
    }

    @Test
    void configuredResourceRootMapsItsStaticFolder(@TempDir final Path temp) {
        final Path root = temp.resolve("src/main/webapp/inner/web").toAbsolutePath();
        final List<Path> roots = List.of(temp.toAbsolutePath(), root);
        assertEquals(java.util.Optional.of("/css/site.css"),
            BrowserReloadListener.webPath(root.resolve("static/css/site.css").toString(), roots));
        assertEquals(java.util.Optional.empty(),
            BrowserReloadListener.webPath(root.resolve("templates/static/site.css").toString(), roots));
        assertEquals(java.util.Optional.empty(), BrowserReloadListener.webPath(
            temp.resolve("website/static/site.css").toString(), List.of(temp.resolve("web").toAbsolutePath())));

        // The conventional meaning of a folder stays when that folder is also a configured root.
        final Path assets = temp.resolve("grails-app/assets/stylesheets").toAbsolutePath();
        assertEquals(java.util.Optional.of("/assets/site.css"),
            BrowserReloadListener.webPath(assets.resolve("site.css").toString(), List.of(assets, temp.toAbsolutePath())));
        final Path webapp = temp.resolve("src/main/webapp").toAbsolutePath();
        assertEquals(java.util.Optional.of("/static/site.css"),
            BrowserReloadListener.webPath(webapp.resolve("static/site.css").toString(), List.of(webapp)));

        System.setProperty(BrowserReloadListener.SOURCE_ROOTS, temp.resolve("src/main/java") + ";" + root);
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserReloadListener listener = new BrowserReloadListener(bus);
        listener.onClassified(new ChangeSet(List.of(new FileChange(
            root.resolve("static/css/site.css"), ChangeKind.MODIFIED, null, null))), ReloadTier.RESOURCE);
        listener.onReloadCompleted(ReloadTier.RESOURCE, true, "committed", Duration.ZERO);
        assertEquals("stylesheet", bus.last().type());
        assertEquals(BrowserJson.stylesheets(List.of("/css/site.css")), bus.last().data());
    }

    /**
     * The overlay shows the detail of a failed reload as the engine wrote it, and the engine repeats there why
     * the agent distrusts the startup. So that reason must already be free of agent options when it is made.
     */
    @Test
    void errorEventForAnUntrustedStartupHoldsNoAgentOptions(@TempDir final Path temp) throws Exception {
        final java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", "example.Tracer");
        final Path tracer = Files.createDirectories(temp.resolve("private-directory")).resolve("tracer.jar");
        try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(tracer), manifest)) {
            jar.finish();
        }
        final String reason = com.triumphinteractive.reload.agent.TriumphAgent.startupArgumentsBlocker(List.of(
            "-javaagent:" + tracer + "=token=super-secret", "-javaagent:triumph-reload-agent.jar")).orElseThrow();
        final String detail = "Context rebuild failed. In-place reloading is off for this JVM, so Target could not"
            + " be reloaded in place: " + reason + ".";

        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserReloadListener listener = new BrowserReloadListener(bus);
        for (final Runnable failure : List.<Runnable>of(
            () -> listener.onReloadFailed(ReloadTier.CONTEXT_REBUILD, new IllegalStateException(detail)),
            () -> listener.onReloadCompleted(ReloadTier.CONTEXT_REBUILD, false, detail, Duration.ZERO))) {
            failure.run();
            assertEquals("error", bus.last().type());
            final String event = bus.last().data();
            assertTrue(event.contains("another Java agent starts before the Triumph agent"
                + " (-javaagent:tracer.jar=\\u003chidden>)"), event);
            assertFalse(event.contains("super-secret"), event);
            assertFalse(event.contains("token"), event);
            assertFalse(event.contains("private-directory"), event);
        }
    }

    @Test
    void blankPlainSourceRootsAreSkippedLikeTheAttachersSkipThem(@TempDir final Path temp) {
        final Path java = temp.resolve("src/main/java").toAbsolutePath().normalize();
        final Path web = temp.resolve("web").toAbsolutePath().normalize();

        System.setProperty(BrowserReloadListener.SOURCE_ROOTS, ";" + java + ";; ;" + web + ";");
        assertEquals(List.of(java, web), BrowserReloadListener.sourceRoots());
        // The working directory is no root, so a stylesheet below it is not taken for a served one.
        assertFalse(BrowserReloadListener.sourceRoots().contains(Path.of("").toAbsolutePath().normalize()));

        System.setProperty(BrowserReloadListener.SOURCE_ROOTS, ";; ;");
        assertEquals(List.of(), BrowserReloadListener.sourceRoots());
    }

    @Test
    void relativeStylesheetLinksResolveAgainstTheDocumentBase(@TempDir final Path temp) throws Exception {
        final String files = BrowserJson.quote(BrowserJson.stylesheets(List.of("/css/site.css")));
        final String assertions = """
            const swap = (page, base, contextLink) => {
              location.href = page;
              document.baseURI = new URL(base, page).href;
              let href = contextLink;
              document.querySelectorAll = () => [
                {getAttribute: () => href, setAttribute: (name, value) => { href = value; }}];
              const before = reloads;
              handlers.stylesheet({data: %1$s});
              return {href, reloaded: reloads > before};
            };
            const expectSwap = (page, base, link) => {
              const result = swap(page, base, link);
              assert.equal(result.reloaded, false, page + ' ' + base + ' ' + link);
              assert.equal(new URL(result.href).pathname, '%2$s/css/site.css');
              assert.ok(new URL(result.href).searchParams.get('triumph'));
            };
            expectSwap('http://localhost%2$s/orders/42/edit', '%2$s/', 'css/site.css');
            expectSwap('http://localhost%2$s/orders/42/edit', '', '../../css/site.css');
            expectSwap('http://localhost%2$s/orders/42/edit', '%2$s/orders/', '../css/site.css?v=1');
            // The page address alone would resolve this link to the changed file, but the base does not.
            assert.equal(swap('http://localhost%2$s/page', '%2$s/themes/', 'css/site.css').reloaded, true);
            const foreign = swap('http://localhost%2$s/page', 'http://cdn.invalid%2$s/', 'css/site.css');
            assert.equal(foreign.reloaded, true, 'another origin is not this application');
            assert.equal(foreign.href, 'css/site.css');
            """;
        for (final String contextPath : List.of("", "/shop")) {
            runClient(temp, contextPath, assertions.formatted(files, contextPath));
        }
    }

    @Test
    void placeholderTextInAConfiguredPathIsNotReplaced() {
        final BrowserConfig config = BrowserConfig.from(null, "/__CONTEXT_PATH__");
        assertEquals("/__CONTEXT_PATH__", config.path());
        final String source = BrowserClientScript.source(config, "/__EVENTS_URL__$1");

        assertTrue(source.contains("var eventsUrl = \"/__CONTEXT_PATH__/events\";"), source);
        assertTrue(source.contains("var contextPath = \"/__EVENTS_URL__$1\";"), source);
    }

    @Test
    void watchedAbsoluteStylesheetHotSwapsWithoutAReload(@TempDir final Path temp) throws Exception {
        final Path stylesheet = temp.resolve("src/main/resources/static/css/my site.css").toAbsolutePath();
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserReloadListener listener = new BrowserReloadListener(bus);
        listener.onClassified(new ChangeSet(List.of(new FileChange(stylesheet, ChangeKind.MODIFIED, null, null))),
            ReloadTier.RESOURCE);
        listener.onReloadCompleted(ReloadTier.RESOURCE, true, "committed", Duration.ZERO);
        assertEquals("stylesheet", bus.last().type());
        for (final String contextPath : List.of("", "/shop")) {
            runClient(temp, contextPath, """
                let own = '%1$s/css/my%%20site.css?v=1';
                let other = '/vendor/css/my%%20site.css';
                document.querySelectorAll = () => [
                  {getAttribute: () => own, setAttribute: (name, value) => { own = value; }},
                  {getAttribute: () => other, setAttribute: (name, value) => { other = value; }}
                ];
                handlers.stylesheet({data: %2$s});
                assert.equal(reloads, 0, 'a served stylesheet must swap without a page reload');
                assert.ok(new URL(own, location.href).searchParams.get('triumph'));
                assert.equal(other, '/vendor/css/my%%20site.css', 'another stylesheet must stay untouched');
                """.formatted(contextPath, BrowserJson.quote(bus.last().data())));
        }
    }

    private static void runClient(final Path temp, final String contextPath, final String assertions) throws Exception {
        final String harness = """
            const assert = require('node:assert/strict');
            const handlers = {};
            let reloads = 0;
            global.window = {};
            global.document = { getElementById: () => null, querySelectorAll: () => [] };
            global.location = {href: 'http://localhost/page', reload: () => { reloads++; }};
            global.EventSource = class { addEventListener(name, callback) { handlers[name] = callback; }};
            """;
        runNode(Files.writeString(temp.resolve("client.cjs"),
            harness + BrowserClientScript.source(CONFIG, contextPath) + assertions));
    }

    private static void runNode(final Path script) throws Exception {
        requireNode(System.getenv("CI"), nodeAvailable());
        final ProcessResult result = run(Duration.ofSeconds(15), "node", script.toString());
        assertTrue(result.exited(), () -> "client test timed out: " + result.output());
        assertEquals(0, result.exitCode(), result::output);
    }

    private record ProcessResult(boolean exited, int exitCode, String output) {
    }

    /** Reads the merged output on another thread, so neither a hang nor a full pipe defeats the timeout. */
    private static ProcessResult run(final Duration timeout, final String... command)
        throws java.io.IOException, InterruptedException {
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final Thread drain = Thread.ofVirtual().start(() -> {
            try {
                process.getInputStream().transferTo(output);
            } catch (final java.io.IOException closed) {
                // The process was destroyed; what it wrote so far is still reported.
            }
        });
        try {
            final boolean exited = process.waitFor(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            if (exited) {
                drain.join(Duration.ofSeconds(10));
            }
            return new ProcessResult(exited, exited ? process.exitValue() : -1, output.toString(StandardCharsets.UTF_8));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void childProcessTimeoutHoldsForHangingAndTalkativeProcesses(@TempDir final Path temp) throws Exception {
        requireNode(System.getenv("CI"), nodeAvailable());
        final Path hanging = Files.writeString(temp.resolve("hang.cjs"),
            "console.log('started'); setInterval(() => {}, 1000);");
        final long started = System.nanoTime();
        final ProcessResult hung = run(Duration.ofSeconds(2), "node", hanging.toString());
        assertFalse(hung.exited());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 30, "the timeout had no effect");

        // More output than a pipe holds blocks the child unless someone reads while it runs.
        final Path talkative = Files.writeString(temp.resolve("talk.cjs"),
            "process.stdout.write('x'.repeat(1 << 20)); process.stderr.write('y'.repeat(1 << 20));");
        final ProcessResult talked = run(Duration.ofSeconds(15), "node", talkative.toString());
        assertTrue(talked.exited());
        assertEquals(0, talked.exitCode());
        assertEquals(2 << 20, talked.output().length());
    }

    @Test
    void stylesheetSwapPreservesQueryParametersAndFragment(@TempDir final Path temp) throws Exception {
        final String harness = """
            const assert = require('node:assert/strict');
            const handlers = {};
            let href = '/assets/site.css?theme=dark&v=3&triumph=old#layer';
            global.window = {};
            global.document = {
              getElementById: () => null,
              querySelectorAll: () => [{getAttribute: () => href, setAttribute: (name, value) => { href = value; }}]
            };
            global.location = {href: 'http://localhost/page', reload: () => { throw Error('unexpected reload'); }};
            global.EventSource = class { addEventListener(name, callback) { handlers[name] = callback; }};
            """;
        final String assertions = """
            handlers.stylesheet({data: JSON.stringify({files: ['assets/site.css']})});
            const url = new URL(href, location.href);
            assert.equal(url.searchParams.get('theme'), 'dark');
            assert.equal(url.searchParams.get('v'), '3');
            assert.equal(url.hash, '#layer');
            assert.notEqual(url.searchParams.get('triumph'), 'old');
            assert.equal(url.searchParams.getAll('triumph').length, 1);
            """;
        runNode(Files.writeString(temp.resolve("client-test.cjs"),
            harness + BrowserClientScript.source(CONFIG) + assertions));
    }

    @Test
    void resetAndErrorDoNotLeakBufferedHtml() throws Exception {
        assertEquals("clean", filter((request, response) -> {
            response.setContentType("text/html");
            response.getWriter().write(HTML);
            response.resetBuffer();
            response.getWriter().write("clean");
        }).getContentAsString());
        final MockHttpServletResponse error = filter((request, response) -> {
            response.setContentType("text/html");
            response.getWriter().write(HTML);
            ((HttpServletResponse) response).sendError(500);
        });
        assertEquals(500, error.getStatus());
        assertEquals("", error.getContentAsString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"stylesheet", "error"})
    void subscriberOverflowCannotHideReload(final String latestType) {
        final BrowserEventBus bus = new BrowserEventBus();
        final var queue = bus.subscribe();
        bus.publish("reload", "{}");
        for (int index = 0; index < 32; index++) {
            bus.publish(latestType, "{\"files\":[\"site.css\"]}");
        }
        final var recovery = queue.poll();
        assertNotNull(recovery);
        assertEquals("reload", recovery.type());
        assertEquals(bus.last().id(), recovery.id());
        bus.unsubscribe(queue);
    }

    @ParameterizedTest
    @CsvSource({"0,true", "1,true", "2,true", "2,false", "3,true", "3,false"})
    void redirectOverloadsHonorCapturedBodyAndClearBuffer(final int overload, final boolean clear) throws Exception {
        final MockHttpServletResponse response = new MockHttpServletResponse() {
            @Override
            public void sendRedirect(final String location, final int status, final boolean clearBuffer) {
                if (!clearBuffer) {
                    assertEquals(HTML, contentAsStringUnchecked(this), "captured bytes must arrive before commit");
                }
                if (clearBuffer) {
                    resetBuffer();
                    try {
                        getOutputStream().write("redirect body".getBytes(StandardCharsets.UTF_8));
                    } catch (final java.io.IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                }
                setStatus(status);
                setHeader("Location", location);
                setCommitted(true);
            }
        };
        new BrowserScriptFilter(CONFIG).doFilter(request(), response, (request, raw) -> {
            final HttpServletResponse http = (HttpServletResponse) raw;
            http.setContentType("text/html;charset=UTF-8");
            http.getWriter().write(HTML);
            switch (overload) {
                case 0 -> http.sendRedirect("/next");
                case 1 -> http.sendRedirect("/next", 307);
                case 2 -> http.sendRedirect("/next", clear);
                case 3 -> http.sendRedirect("/next", 308, clear);
                default -> throw new AssertionError(overload);
            }
        });
        assertEquals(clear ? "redirect body" : HTML, response.getContentAsString());
        assertEquals(overload == 1 ? 307 : overload == 3 ? 308 : 302, response.getStatus());
        assertEquals("/next", response.getHeader("Location"));
    }

    @Test
    void stylesheetBatchReloadsWhenAnImportedFileHasNoLink(@TempDir final Path temp) throws Exception {
        final String harness = """
            const assert = require('node:assert/strict');
            const handlers = {};
            let href = '/assets/site.css';
            let reloads = 0;
            global.window = {};
            global.document = {
              getElementById: () => null,
              querySelectorAll: () => [{getAttribute: () => href, setAttribute: (name, value) => { href = value; }}]
            };
            global.location = {href: 'http://localhost/page', reload: () => { reloads++; }};
            global.EventSource = class { addEventListener(name, callback) { handlers[name] = callback; }};
            """;
        final String assertions = """
            handlers.stylesheet({data: JSON.stringify({files: ['assets/site.css', 'assets/imported.css']})});
            assert.equal(reloads, 1, 'every changed file must match a stylesheet link');
            handlers.stylesheet({data: JSON.stringify({files: ['assets/imported.css', 'assets/site.css']})});
            assert.equal(reloads, 2, 'match state must not leak between changed files');
            """;
        runNode(Files.writeString(temp.resolve("partial-css.cjs"),
            harness + BrowserClientScript.source(CONFIG) + assertions));
    }

    @Test
    void loopbackOnlyIgnoresForwardedHeadersAndRejectsCrossOrigin() throws Exception {
        final BrowserEventsServlet servlet = new BrowserEventsServlet(new BrowserEventBus(), CONFIG);
        final MockHttpServletRequest request = request();
        request.setRequestURI("/__triumph/client.js");
        request.setRemoteAddr("192.0.2.4");
        request.addHeader("X-Forwarded-For", "127.0.0.1");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        assertEquals(403, response.getStatus());
        final MockHttpServletResponse remoteHtml = new MockHttpServletResponse();
        new BrowserScriptFilter(CONFIG).doFilter(request, remoteHtml, (req, res) -> assertSame(remoteHtml, res));
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Origin", "https://evil.invalid");
        final MockHttpServletResponse crossOrigin = new MockHttpServletResponse();
        servlet.service(request, crossOrigin);
        assertEquals(403, crossOrigin.getStatus());
        assertFalse(BrowserAccess.allows("127.attacker.invalid"));
        assertTrue(BrowserAccess.allows("::1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void forgedAuthorityIsRejectedIndependentlyOfOrigin(final boolean origin) throws Exception {
        final MockHttpServletRequest request = request();
        request.setMethod("HEAD");
        request.setRequestURI("/__triumph/events");
        request.setServerName("localhost");
        request.removeHeader("Host");
        request.addHeader("Host", "attacker.invalid");
        if (origin) {
            request.addHeader("Origin", "http://localhost");
        }
        final MockHttpServletResponse response = new MockHttpServletResponse();
        new BrowserEventsServlet(new BrowserEventBus(), CONFIG).service(
            new jakarta.servlet.http.HttpServletRequestWrapper(request) {
                @Override
                public String getServerName() {
                    return "localhost";
                }
            }, response);
        assertEquals(403, response.getStatus(), "Host must be checked, not only getServerName or Origin");
    }

    @ParameterizedTest
    @CsvSource({"devbox,192.0.2.5,200", "192.0.2.5,192.0.2.5,200", "attacker.invalid,192.0.2.5,403",
        "localhost.attacker.invalid,192.0.2.5,403", "attacker.invalid@localhost,192.0.2.5,403",
        "localhost/ignored,192.0.2.5,403", "[2001:db8::5],2001:db8::5,200",
        "[0:0:0:0:0:0:0:1],0:0:0:0:0:0:0:1,200"})
    void authorityUsesActualBoundHostNotClientServerName(final String host, final String boundAddress, final int status)
        throws Exception {
        final MockHttpServletRequest request = request();
        request.setLocalName("devbox");
        request.setLocalAddr(boundAddress);
        request.setMethod("HEAD");
        request.setRequestURI("/__triumph/events");
        request.removeHeader("Host");
        request.addHeader("Host", host);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        new BrowserEventsServlet(new BrowserEventBus(), CONFIG).service(request, response);
        assertEquals(status, response.getStatus());
    }

    @Test
    void loopbackHttpRejectsRebindingHostWithAndWithoutOrigin(@TempDir final Path temp) throws Exception {
        final org.apache.catalina.startup.Tomcat tomcat = new org.apache.catalina.startup.Tomcat();
        tomcat.setBaseDir(temp.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        final var context = tomcat.addContext("", temp.toString());
        org.apache.catalina.startup.Tomcat.addServlet(context, "events",
            new BrowserEventsServlet(new BrowserEventBus(), CONFIG));
        context.addServletMapping("/__triumph/*", "events");
        try {
            tomcat.start();
            final int port = tomcat.getConnector().getLocalPort();
            for (final String host : List.of("attacker.invalid", "localhost", "127.0.0.1", "[::1]")) {
                for (final boolean origin : List.of(true, false)) {
                    for (final String endpoint : List.of("events", "client.js")) {
                        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
                            socket.setSoTimeout(5000);
                            final String authority = host + ":" + port;
                            socket.getOutputStream().write(("HEAD /__triumph/" + endpoint + " HTTP/1.1\r\nHost: "
                                + authority + "\r\n" + (origin ? "Origin: http://" + authority + "\r\n" : "")
                                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            final String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                            assertTrue(response.startsWith("HTTP/1.1 " + (host.equals("attacker.invalid") ? 403 : 200)),
                                authority + " origin=" + origin + " endpoint=" + endpoint + ": " + response);
                        }
                    }
                }
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"theme/site.css", "/theme/site.css", "src/main/resources/static/theme/site.css", "site.css",
        "other/static/theme/site.css"})
    void stylesheetIdentityNeverSwapsUnrelatedBasename(final String changed, @TempDir final Path temp) throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserReloadListener listener = new BrowserReloadListener(bus);
        listener.onClassified(new ChangeSet(List.of(new FileChange(Path.of(changed), ChangeKind.MODIFIED, null, null))),
            ReloadTier.RESOURCE);
        listener.onReloadCompleted(ReloadTier.RESOURCE, true, "committed", Duration.ZERO);
        final String harness = """
            const assert = require('node:assert/strict');
            const handlers = {};
            let href = '/vendor/site.css';
            let reloads = 0;
            global.window = {};
            global.document = {
              getElementById: () => null,
              querySelectorAll: () => [{getAttribute: () => href, setAttribute: (name, value) => { href = value; }}]
            };
            global.location = {href: 'http://localhost/page', reload: () => { reloads++; }};
            global.EventSource = class { addEventListener(name, callback) { handlers[name] = callback; }};
            """;
        final String assertions = "handlers[" + BrowserJson.quote(bus.last().type()) + "]({data: "
            + BrowserJson.quote(bus.last().data()) + "});\n"
            + "assert.equal(href, '/vendor/site.css', 'unrelated stylesheet must not be swapped');\n"
            + "assert.equal(reloads, 1, 'unknown or imported CSS mapping must reload the page');\n"
            + (changed.startsWith("src/main/resources/static/") ? """
                let theme = '/theme/site.css?mode=dark#layer';
                let external = 'http://cdn.invalid/theme/site.css';
                document.querySelectorAll = () => [
                  {getAttribute: () => href, setAttribute: (name, value) => { href = value; }},
                  {getAttribute: () => theme, setAttribute: (name, value) => { theme = value; }},
                  {getAttribute: () => external, setAttribute: (name, value) => { external = value; }}
                ];
                """ + "handlers.stylesheet({data: " + BrowserJson.quote(bus.last().data()) + "});\n" + """
                assert.equal(href, '/vendor/site.css');
                assert.equal(external, 'http://cdn.invalid/theme/site.css');
                assert.equal(reloads, 1, 'exact same-origin path can hot-swap without reload');
                assert.equal(new URL(theme).pathname, '/theme/site.css');
                assert.equal(new URL(theme).searchParams.get('mode'), 'dark');
                assert.ok(new URL(theme).searchParams.get('triumph'));
                assert.equal(new URL(theme).hash, '#layer');
                """ : "");
        runNode(Files.writeString(temp.resolve("css-identity.cjs"),
            harness + BrowserClientScript.source(CONFIG) + assertions));
    }

    @SuppressWarnings("removal")
    @ParameterizedTest
    @ValueSource(strings = {"/__triumph/events", "/__triumph/client.js", "/page"})
    void forwardedHeaderFilterCannotAuthorizeRemoteTransportPeer(final String path) throws Exception {
        final MockHttpServletRequest request = request();
        request.setMethod(path.startsWith("/__triumph/") ? "HEAD" : "GET");
        request.setRequestURI(path);
        request.setRemoteAddr("192.0.2.4");
        request.addHeader("X-Forwarded-For", "127.0.0.1");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(new BrowserEventBus(), CONFIG);
        new org.springframework.web.filter.ForwardedHeaderFilter().doFilter(request, response, (forwarded, raw) -> {
            assertEquals("127.0.0.1", forwarded.getRemoteAddr(), "exercise the framework's rewritten peer");
            if (path.startsWith("/__triumph/")) {
                servlet.service(forwarded, raw);
            } else {
                new BrowserScriptFilter(CONFIG).doFilter(forwarded, raw, (req, res) -> assertSame(raw, res));
            }
        });
        assertEquals(path.startsWith("/__triumph/") ? 403 : 200, response.getStatus());
    }

    @ParameterizedTest
    @CsvSource({"/__triumph/events,true", "/__triumph/client.js,true", "/page,true",
        "/__triumph/events,false", "/__triumph/client.js,false", "/page,false"})
    void nativeForwardingCannotAuthorizeLanPeer(final String path, final boolean accessLogAttributes,
                                               @TempDir final Path temp) throws Exception {
        final org.apache.catalina.startup.Tomcat tomcat = new org.apache.catalina.startup.Tomcat();
        tomcat.setBaseDir(temp.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        final org.apache.catalina.Context context = tomcat.addContext("", temp.toString());
        // Simulate a private LAN socket peer without depending on the machine's network interfaces.
        context.getPipeline().addValve(new org.apache.catalina.valves.ValveBase(true) {
            @Override
            public void invoke(final org.apache.catalina.connector.Request request,
                               final org.apache.catalina.connector.Response response)
                throws java.io.IOException, jakarta.servlet.ServletException {
                request.setRemoteAddr("192.168.1.23");
                getNext().invoke(request, response);
            }
        });
        final var nativeForwarding = new org.apache.catalina.valves.RemoteIpValve();
        nativeForwarding.setRequestAttributesEnabled(accessLogAttributes);
        context.getPipeline().addValve(nativeForwarding);
        final BrowserEventsServlet events = new BrowserEventsServlet(new BrowserEventBus(), CONFIG);
        org.apache.catalina.startup.Tomcat.addServlet(context, "events", events);
        context.addServletMapping("/__triumph/*", "events");
        org.apache.catalina.startup.Tomcat.addServlet(context, "page", new jakarta.servlet.http.HttpServlet() {
            private static final long serialVersionUID = 1L;

            @Override
            protected void doGet(final jakarta.servlet.http.HttpServletRequest request,
                                 final HttpServletResponse response) throws java.io.IOException {
                response.setContentType("text/html;charset=UTF-8");
                response.getWriter().write(HTML);
            }
        });
        context.addServletMapping("/page", "page");
        final var definition = new org.apache.tomcat.util.descriptor.web.FilterDef();
        definition.setFilterName("browser");
        definition.setFilter((request, response, chain) -> {
            assertEquals("127.0.0.1", request.getRemoteAddr(), "native forwarding rewrites the container request");
            assertEquals(Boolean.TRUE, request.getAttribute(org.apache.catalina.Globals.REQUEST_FORWARDED_ATTRIBUTE));
            assertNull(((jakarta.servlet.http.HttpServletRequest) request).getHeader("X-Forwarded-For"),
                "the valve consumes the spoofed header, so header checks cannot detect it");
            new BrowserScriptFilter(CONFIG).doFilter(request, response, chain);
        });
        context.addFilterDef(definition);
        final var mapping = new org.apache.tomcat.util.descriptor.web.FilterMap();
        mapping.setFilterName("browser");
        mapping.addURLPattern("/*");
        context.addFilterMap(mapping);
        try {
            tomcat.start();
            try (java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient()) {
                final var builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"
                    + tomcat.getConnector().getLocalPort() + path)).timeout(Duration.ofSeconds(10))
                    .header("X-Forwarded-For", "127.0.0.1");
                if (path.startsWith("/__triumph/")) {
                    builder.method("HEAD", java.net.http.HttpRequest.BodyPublishers.noBody());
                }
                final var response = client.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(path.startsWith("/__triumph/") ? 403 : 200, response.statusCode());
                if (path.equals("/page")) {
                    assertEquals(HTML, response.body(), "a native-forwarded LAN request must not receive injection");
                }
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Forwarded-For", "Forwarded", "X-Client-Peer"})
    void jettyNativeForwardingCannotAuthorizeRemotePeer(final String header) throws Exception {
        final var server = new org.eclipse.jetty.server.Server();
        final var configuration = new org.eclipse.jetty.server.HttpConfiguration();
        configuration.addCustomizer((request, headers) -> new org.eclipse.jetty.server.Request.Wrapper(request) {
            @Override
            public org.eclipse.jetty.server.ConnectionMetaData getConnectionMetaData() {
                return new org.eclipse.jetty.server.ConnectionMetaData.Wrapper(super.getConnectionMetaData()) {
                    @Override
                    public java.net.SocketAddress getRemoteSocketAddress() {
                        return java.net.InetSocketAddress.createUnresolved("192.168.1.23", 12345);
                    }
                };
            }
        });
        final var forwarded = new org.eclipse.jetty.server.ForwardedRequestCustomizer();
        if (header.equals("X-Client-Peer")) {
            forwarded.setForwardedForHeader(header);
        }
        configuration.addCustomizer(forwarded);
        final var connector = new org.eclipse.jetty.server.LocalConnector(server,
            new org.eclipse.jetty.server.HttpConnectionFactory(configuration));
        server.addConnector(connector);
        final var context = new org.eclipse.jetty.ee11.servlet.ServletContextHandler();
        context.setContextPath("/");
        context.addServlet(new org.eclipse.jetty.ee11.servlet.ServletHolder(
            new BrowserEventsServlet(new BrowserEventBus(), CONFIG)), "/__triumph/*");
        context.addServlet(new org.eclipse.jetty.ee11.servlet.ServletHolder(new jakarta.servlet.http.HttpServlet() {
            private static final long serialVersionUID = 1L;

            @Override
            protected void doGet(final jakarta.servlet.http.HttpServletRequest request,
                                 final HttpServletResponse response) throws java.io.IOException {
                response.setContentType("text/html;charset=UTF-8");
                response.getWriter().write(HTML);
            }
        }), "/page");
        context.addFilter(new org.eclipse.jetty.ee11.servlet.FilterHolder((request, response, chain) -> {
            assertEquals("127.0.0.1", request.getRemoteAddr());
            assertNull(request.getAttribute("org.apache.tomcat.request.forwarded"));
            new BrowserScriptFilter(CONFIG).doFilter(request, response, chain);
        }), "/*", java.util.EnumSet.of(jakarta.servlet.DispatcherType.REQUEST));
        server.setHandler(context);
        try {
            server.start();
            for (final String path : List.of("/__triumph/events", "/__triumph/client.js", "/page")) {
                final String response = connector.getResponse((path.equals("/page") ? "GET " : "HEAD ") + path
                    + " HTTP/1.1\r\nHost: localhost\r\n" + header + ": "
                    + (header.equals("Forwarded") ? "for=127.0.0.1" : "127.0.0.1")
                    + "\r\nConnection: close\r\n\r\n");
                assertTrue(response.startsWith("HTTP/1.1 " + (path.equals("/page") ? 200 : 403)), response);
                if (path.equals("/page")) {
                    assertFalse(response.contains("/__triumph/client.js"), response);
                    assertTrue(response.contains(new String(HTML.getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.ISO_8859_1)), response);
                }
            }
        } finally {
            server.stop();
            server.destroy();
        }
    }

    @Test
    void jettyUnforwardedLoopbackPeerIsAllowed() throws Exception {
        final var server = new org.eclipse.jetty.server.Server();
        final var configuration = new org.eclipse.jetty.server.HttpConfiguration();
        configuration.addCustomizer(new org.eclipse.jetty.server.ForwardedRequestCustomizer());
        final var connector = new org.eclipse.jetty.server.ServerConnector(server,
            new org.eclipse.jetty.server.HttpConnectionFactory(configuration));
        connector.setHost("127.0.0.1");
        connector.setPort(0);
        server.addConnector(connector);
        final var context = new org.eclipse.jetty.ee11.servlet.ServletContextHandler();
        context.setContextPath("/");
        context.addServlet(new org.eclipse.jetty.ee11.servlet.ServletHolder(
            new BrowserEventsServlet(new BrowserEventBus(), CONFIG)), "/__triumph/*");
        server.setHandler(context);
        try {
            server.start();
            try (var client = java.net.http.HttpClient.newHttpClient()) {
                final var response = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                    "http://127.0.0.1:" + connector.getLocalPort() + "/__triumph/events"))
                    .method("HEAD", java.net.http.HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(5))
                    .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
            }
        } finally {
            server.stop();
            server.destroy();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,write,true", "true,write,true", "false,println,true", "false,characters,true",
        "false,single,true", "false,append,true", "true,context,true", "false,context,true", "true,context,false",
        "true,prefix,true", "false,prefix,true", "true,prefix,false"})
    void asyncWriterAfterFilterReturnReachesTomcatResponse(final boolean original, final String operation,
                                                          final boolean filtered, @TempDir final Path temp) throws Exception {
        final org.apache.catalina.startup.Tomcat tomcat = new org.apache.catalina.startup.Tomcat();
        tomcat.setBaseDir(temp.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        final org.apache.catalina.Context context = tomcat.addContext("", temp.toString());
        final java.util.concurrent.CountDownLatch returned = new java.util.concurrent.CountDownLatch(1);
        final var wrapper = org.apache.catalina.startup.Tomcat.addServlet(context, "async", new jakarta.servlet.http.HttpServlet() {
            private static final long serialVersionUID = 1L;

            @Override
            protected void doGet(final jakarta.servlet.http.HttpServletRequest request,
                                 final HttpServletResponse response) throws java.io.IOException {
                response.setContentType("text/html;charset=UTF-8");
                if (request.getRequestURI().equals("/sync")) {
                    response.getWriter().write(HTML);
                    return;
                }
                final boolean contextWriter = operation.equals("context") || operation.equals("prefix");
                final java.io.PrintWriter writer = contextWriter ? null : response.getWriter();
                if (operation.equals("prefix")) {
                    response.getWriter().write("prefix");
                }
                final jakarta.servlet.AsyncContext async = original ? request.startAsync() : request.startAsync(request, response);
                async.setTimeout(5000);
                if (contextWriter) {
                    async.getResponse().getWriter().write(HTML);
                }
                async.start(() -> {
                    try {
                        if (!returned.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new AssertionError("filter did not return");
                        }
                        switch (operation) {
                            case "write" -> writer.write(HTML);
                            case "println" -> writer.println(HTML);
                            case "characters" -> writer.write(HTML.toCharArray());
                            case "single" -> HTML.chars().forEach(writer::write);
                            case "append" -> writer.append(HTML);
                            case "context", "prefix" -> async.getResponse().getWriter().write("tail");
                            default -> throw new AssertionError(operation);
                        }
                    } catch (final java.io.IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        async.complete();
                    }
                });
            }
        });
        wrapper.setAsyncSupported(true);
        context.addServletMapping("/*", "async");
        final var definition = new org.apache.tomcat.util.descriptor.web.FilterDef();
        definition.setFilterName("browser");
        definition.setAsyncSupported("true");
        definition.setFilter((request, response, chain) -> {
            try {
                new BrowserScriptFilter(new BrowserConfig(filtered, CONFIG.path())).doFilter(request, response, chain);
            } finally {
                returned.countDown();
            }
        });
        context.addFilterDef(definition);
        final var mapping = new org.apache.tomcat.util.descriptor.web.FilterMap();
        mapping.setFilterName("browser");
        mapping.addURLPattern("/*");
        context.addFilterMap(mapping);
        try {
            tomcat.start();
            try (java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient()) {
                final String root = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort();
                final var asyncResponse = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(root + "/async"))
                    .timeout(Duration.ofSeconds(10)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(200, asyncResponse.statusCode());
                assertEquals((operation.equals("prefix") ? "prefix" : "") + HTML
                    + (operation.equals("println") ? System.lineSeparator()
                        : operation.equals("context") || operation.equals("prefix") ? "tail" : ""), asyncResponse.body(),
                    "AsyncContext.complete() must flush the late writer payload");
                final var syncResponse = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(root + "/sync"))
                    .timeout(Duration.ofSeconds(10)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(filtered ? BrowserClientScript.inject(HTML, CONFIG) : HTML, syncResponse.body());
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @Test
    void disabledOrMissingAgentRegistersNothingAndKeepsListenerIdentity() throws Exception {
        final ReloadListener original = new ReloadListener() { };
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            BrowserEndpoint.registerInitializer(context);
            assertEquals(0, context.getBeanDefinitionCount());
        }
        assertSame(original, BrowserEndpoint.listener(original));
        new BrowserServletContextInitializer().onStartup(new MockServletContext());
        System.setProperty(BrowserConfig.ENABLED, "false");
        assertSame(original, BrowserEndpoint.listener(original));
        final BrowserEventBus bus = new BrowserEventBus();
        new BrowserReloadListener(bus).onReloadCompleted(ReloadTier.RESOURCE, true, "ok", Duration.ZERO);
        assertNull(bus.last());
    }

    @Test
    void nonWebRuntimeLoadsEndpointWithoutAnyServletOrBootApi() throws Exception {
        final java.net.URL[] classpath = {
            BrowserEndpoint.class.getProtectionDomain().getCodeSource().getLocation(),
            ReloadListener.class.getProtectionDomain().getCodeSource().getLocation(),
            com.triumphinteractive.reload.agent.InstrumentationHolder.class
                .getProtectionDomain().getCodeSource().getLocation()
        };
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(classpath,
            ClassLoader.getPlatformClassLoader())) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass("jakarta.servlet.Servlet"));
            final Class<?> endpoint = loader.loadClass(BrowserEndpoint.class.getName());
            endpoint.getMethod("registerInitializer", Object.class).invoke(null, new Object());
            assertEquals(ReloadListener.class.getName(), endpoint.getMethod("listener",
                loader.loadClass(ReloadListener.class.getName())).getReturnType().getName());
        }
    }

    @Test
    void customPathIsSafeAndClientClearsOverlayOnSuccess() {
        assertEquals("/custom", BrowserConfig.from(null, "/custom/").path());
        assertEquals(BrowserConfig.DEFAULT_PATH, BrowserConfig.from(null, "/</script>").path());
        assertTrue(BrowserClientScript.source(CONFIG).contains("clearOverlay();"));
        assertTrue(BrowserClientScript.source(CONFIG).contains("textContent"));
        assertFalse(BrowserJson.quote("</script>").contains("<"));
    }

    @Test
    void attachmentHtmlDownloadIsNotInjected() throws Exception {
        final MockHttpServletResponse response = filter((request, raw) -> {
            final HttpServletResponse http = (HttpServletResponse) raw;
            http.setContentType("text/html;charset=UTF-8");
            http.setHeader("Content-Disposition", "Attachment; filename=\"page.html\"");
            http.getWriter().write(HTML);
        });
        assertEquals(HTML, response.getContentAsString());
    }

    @Test
    void disconnectedBrowserStopsTheEventStreamWithoutAServletFailure() {
        final BrowserEventsServlet servlet = new BrowserEventsServlet(new BrowserEventBus(), CONFIG);
        final MockHttpServletRequest request = request();
        request.setRequestURI("/__triumph/events");
        final MockHttpServletResponse response = new MockHttpServletResponse() {
            private final java.io.PrintWriter disconnected = new java.io.PrintWriter(java.io.Writer.nullWriter()) {
                @Override public boolean checkError() { return true; }
            };

            @Override public java.io.PrintWriter getWriter() { return disconnected; }

            @Override public jakarta.servlet.ServletOutputStream getOutputStream() {
                throw new IllegalStateException("A filter already uses the writer");
            }
        };
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> serveUntilTheStreamEnds(servlet, request, response));
            assertEquals(200, response.getStatus());
        } finally {
            servlet.destroy();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void freshConnectionPreservesReloadPublishedDuringInitialFlush(final boolean history,
        final boolean blankHeader) throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        if (history) {
            bus.publish("reload", "{}");
        }
        final String checkpoint = bus.replayAfter(null).id();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG);
        final MockHttpServletRequest request = request();
        request.setRequestURI("/__triumph/events");
        if (blankHeader) {
            request.addHeader("Last-Event-ID", " ");
        }
        final java.util.concurrent.atomic.AtomicInteger flushes = new java.util.concurrent.atomic.AtomicInteger();
        final MockHttpServletResponse response = new MockHttpServletResponse() {
            @Override
            public void flushBuffer() {
                super.flushBuffer();
                final int count = flushes.incrementAndGet();
                if (count == 1) {
                    bus.publish("reload", "{\"duringInitialFlush\":true}");
                } else if (count == 2) {
                    bus.publish("error", "{\"sentinel\":true}");
                }
                if (contentAsStringUnchecked(this).contains("event: error\n")) {
                    servlet.closeStreams();
                }
            }
        };
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> serveUntilTheStreamEnds(servlet, request, response));
        } finally {
            servlet.closeStreams();
        }
        final String body = response.getContentAsString();
        final List<String> ids = body.lines().filter(line -> line.startsWith("id: "))
            .map(line -> line.substring(4)).toList();
        final List<String> types = body.lines().filter(line -> line.startsWith("event: "))
            .map(line -> line.substring(7)).toList();
        assertEquals(List.of(checkpoint, history ? "2" : "1", history ? "3" : "2"), ids, body);
        assertEquals(List.of("checkpoint", "reload", "error"), types, body);
        assertTrue(body.contains("\"duringInitialFlush\":true"), body);
    }

    @Test
    void eventsQueuedBeforeReplayAreNotResentOutOfOrder() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG);
        final MockHttpServletRequest request = request();
        request.setRequestURI("/__triumph/events");
        request.addHeader("Last-Event-ID", bus.replayAfter(null).id());
        final java.util.concurrent.atomic.AtomicInteger flushes = new java.util.concurrent.atomic.AtomicInteger();
        final MockHttpServletResponse response = new MockHttpServletResponse() {
            @Override
            public void flushBuffer() {
                super.flushBuffer();
                final int count = flushes.incrementAndGet();
                if (count == 1) {
                    bus.publish("reload", "{}");
                    bus.publish("stylesheet", "{\"files\":[\"site.css\"]}");
                } else if (count == 2) {
                    bus.publish("stylesheet", "{\"files\":[\"late.css\"]}");
                } else if (count > 6 || contentAsStringUnchecked(this).contains("id: 3\n")) {
                    servlet.closeStreams();
                }
            }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> serveUntilTheStreamEnds(servlet, request, response));
        final List<String> ids = response.getContentAsString().lines()
            .filter(line -> line.startsWith("id: ")).map(line -> line.substring(4)).toList();
        assertEquals(List.of("2", "3"), ids, response.getContentAsString());
    }

    @Test
    void headRequestForEventStreamDoesNotSubscribeOrBlock() {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG);
        final MockHttpServletRequest request = request();
        request.setMethod("HEAD");
        request.setRequestURI("/__triumph/events");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> servlet.service(request, response));
        assertEquals(200, response.getStatus());
        assertEquals("text/event-stream", response.getContentType().split(";", 2)[0]);
    }

    /** The request thread returns before the first write, so this also waits for the completion of the request. */
    private static void serveUntilTheStreamEnds(final BrowserEventsServlet servlet, final MockHttpServletRequest request,
        final MockHttpServletResponse response) throws Exception {
        servlet.service(request, response);
        while (request.isAsyncStarted()) {
            Thread.sleep(5);
        }
        assertEquals(0, servlet.openStreams());
    }

    private static String contentAsStringUnchecked(final MockHttpServletResponse response) {
        try {
            return response.getContentAsString();
        } catch (final java.io.UnsupportedEncodingException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Skips the calling test without Node.js on a developer machine, but fails it in CI so coverage can't vanish. */
    private static void requireNode(final String ci, final boolean available) {
        final boolean runningInCi = ci != null && !ci.isBlank() && !"false".equalsIgnoreCase(ci.trim());
        if (runningInCi) {
            assertTrue(available, "node is not available on PATH, but CI must run the browser client tests");
        }
        Assumptions.assumeTrue(available, "node is not available on PATH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", "1", "github"})
    void missingNodeFailsInCi(final String ci) {
        assertThrows(AssertionFailedError.class, () -> requireNode(ci, false));
        assertDoesNotThrow(() -> requireNode(ci, true));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "false"})
    void missingNodeSkipsOutsideCi(final String ci) {
        assertThrows(TestAbortedException.class, () -> requireNode(ci, false));
        assertDoesNotThrow(() -> requireNode(ci, true));
    }

    private static boolean nodeAvailable() {
        try {
            final ProcessResult probe = run(Duration.ofSeconds(10), "node", "--version");
            return probe.exited() && probe.exitCode() == 0;
        } catch (final java.io.IOException missing) {
            return false;
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static MockHttpServletResponse filter(final FilterChain chain) throws Exception {
        final MockHttpServletResponse response = new MockHttpServletResponse();
        new BrowserScriptFilter(CONFIG).doFilter(request(), response, chain);
        return response;
    }

    private static MockHttpServletRequest request() {
        final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/page");
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Host", "localhost");
        request.setAsyncSupported(true);
        return request;
    }

    private static ChangeSet css() {
        return new ChangeSet(List.of(new FileChange(Path.of("src/main/resources/static/site.css"), ChangeKind.MODIFIED, null, null)));
    }
}
