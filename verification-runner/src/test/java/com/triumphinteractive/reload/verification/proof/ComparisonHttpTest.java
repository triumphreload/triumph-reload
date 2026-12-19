package com.triumphinteractive.reload.verification.proof;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ComparisonHttpTest {
    @Test
    void workerRunsRequireAnEditByTheOriginalProcess() {
        final String line = "Groovy worker pid=31 mode=enabled purpose=edit sources=3 success=true";
        ScaleComparisonProofTest.requireWorkerEdit(line, "31", "enabled");
        ScaleComparisonProofTest.requireWorkerEdit(line.replace("edit", "speculative"), "31", "enabled");
        for (final String invalid : java.util.List.of("", line.replace("31", "32"), line.replace("edit", "baseline"),
                line.replace("enabled", "verify"), line.replace("true", "false"), line + " Groovy worker rejected")) {
            assertThrows(AssertionError.class, () -> ScaleComparisonProofTest.requireWorkerEdit(invalid, "31", "enabled"));
        }
    }

    @Test
    void onlyCompleteResponsesWithTheExpectedStatusAndBytesCount() throws Exception {
        final HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getPath();
            final byte[] bytes = switch (path) {
                case "/malformed" -> new byte[]{(byte) 0xff};
                case "/extra" -> "v2\n".getBytes(StandardCharsets.UTF_8);
                default -> "v2".getBytes(StandardCharsets.UTF_8);
            };
            try (exchange) {
                if (path.equals("/redirect")) {
                    exchange.getResponseHeaders().set("Location", "/correct");
                }
                exchange.sendResponseHeaders(path.equals("/redirect") ? 302 : path.equals("/error") ? 500 : 200,
                    bytes.length + (path.equals("/short") ? 1 : 0));
                exchange.getResponseBody().write(bytes);
            }
        });
        http.start();
        try {
            final var server = new ReloadProofServer(null, null, null, http.getAddress().getPort());
            final Predicate<ProbeResponse> expected = ScaleComparisonProofTest.exactBody("v2");
            assertTrue(expected.test(server.httpTry("/correct")));
            assertFalse(expected.test(server.httpTry("/redirect")));
            assertFalse(expected.test(server.httpTry("/error")));
            assertFalse(expected.test(server.httpTry("/extra")));
            assertThrows(IOException.class, () -> server.httpTry("/short", 1000, 1000));
            assertThrows(IOException.class, () -> server.httpTry("/malformed"));
        } finally {
            http.stop(0);
        }
    }

    @Test
    void embeddedMarkersCannotPassForTheRenderedPageOrTheEntireJson() {
        final var page = ScaleComparisonProofTest.renderedEdit("<p>old</p>\n", "old", "new");
        assertTrue(page.test(new ProbeResponse(200, "<p>new</p>\n")));
        assertFalse(page.test(new ProbeResponse(200, "<p>old</p>\nnew")));
        assertFalse(page.test(new ProbeResponse(200, "<p>new</p>")));
        final var probe = ScaleComparisonProofTest.probeBody("scale-v2", "interceptor-v1", false, "bootstrap-v1");
        assertFalse(probe.test(new ProbeResponse(200, "{\"message\":\"scale-v2\"}")));
        assertThrows(IllegalArgumentException.class, () -> ScaleComparisonProofTest.renderedEdit("old old", "old", "new"));
    }

    @Test
    void aSuccessfulEditCannotHideAFailedDatabaseProbe() {
        final var expected = ScaleComparisonProofTest.probeBody("scale-v1", "interceptor-v1", false, "bootstrap-v1");
        for (final int status : new int[]{200, 500}) {
            assertThrows(AssertionError.class, () -> ScaleComparisonProofTest.requireDatabaseResponse(
                "/probe", new ProbeResponse(status, "Table CUSTOMER not found"), expected));
        }
    }

    @Test
    void remappedProbeIsOutsideTheInterceptorsUriPattern() {
        final var probe = ScaleComparisonProofTest.probeBody("scale-v1", null, false, "bootstrap-v1");
        final var response = new ProbeResponse(200, """
            {"pid":1,"probeControllerIdentity":2,"customerServiceIdentity":3,"interceptor":null,"message":"scale-v1",\
            "controllerMessage":"controller-v1","customerCount":2,"serviceHasFindByName":false,"finderResult":"absent",\
            "finderTransaction":false,"bootstrap":"bootstrap-v1"}""");
        assertTrue(probe.test(response));
        assertFalse(ScaleComparisonProofTest.normalProbe().test(response));
    }

    @Test
    void frameworkResponsesRequireCompleteValuesAndRejectStaleRenderedTags() {
        final var spring = FrameworkReloadProofTest.messageResponse(';', "spring-v2");
        assertTrue(spring.test("pid=123;identity=5;message=spring-v2"));
        assertFalse(spring.test("error;message=spring-v2"));
        assertFalse(spring.test("pid=123;identity=5;message=spring-v2\n"));
        final String tag = "pid=1|lookupIdentity=2|tagLibIdentity=3|registered=true|invocation=taglib-v2|gsp=";
        final var direct = FrameworkReloadProofTest.tagResponse("taglib-v2", false);
        assertTrue(direct.test(tag + "taglib-v2"));
        assertTrue(direct.test(tag + "unresolved"));
        assertFalse(direct.test(tag + "taglib-v1"));
        assertFalse(direct.test(tag + "taglib-v2|error"));
        assertFalse(FrameworkReloadProofTest.tagResponse("taglib-v2", true).test(tag + "unresolved"));
    }
}
