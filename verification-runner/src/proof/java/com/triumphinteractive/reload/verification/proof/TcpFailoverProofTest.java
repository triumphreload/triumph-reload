package com.triumphinteractive.reload.verification.proof;

import com.sun.net.httpserver.HttpServer;
import com.triumphinteractive.reload.proxy.TcpFailoverProxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TcpFailoverProofTest {
    @Test
    void publicPortServesNewConnectionsFromReplacementBackend() throws Exception {
        try (Backend first = new Backend("backend-a"); Backend second = new Backend("backend-b");
             TcpFailoverProxy proxy = new TcpFailoverProxy(0, "127.0.0.1", first.port())) {
            final int publicPort = proxy.publicPort();
            assertEquals("backend-a", get(publicPort));
            first.stop();
            proxy.failOverTo("127.0.0.1", second.port());
            assertEquals("backend-b", get(publicPort));
            assertTrue(proxy.isListening());
            assertEquals(publicPort, proxy.publicPort());
        }
    }

    private static String get(final int port) throws Exception {
        final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/tier15"))
            .timeout(Duration.ofSeconds(2)).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private static final class Backend implements AutoCloseable {
        private final HttpServer server;

        private Backend(final String response) throws java.io.IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/tier15", exchange -> {
                final byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (java.io.OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        private int port() {
            return server.getAddress().getPort();
        }

        @Override
        public void close() {
            stop();
        }

        private void stop() {
            server.stop(0);
        }
    }
}
