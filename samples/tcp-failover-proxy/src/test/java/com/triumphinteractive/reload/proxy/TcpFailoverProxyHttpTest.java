package com.triumphinteractive.reload.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TcpFailoverProxyHttpTest {
    @Test
    void keepsItsPublicPortBoundWhileNewHttpConnectionsFailOver() throws Exception {
        try (HttpBackend backendA = new HttpBackend("pid=1001|identity=a|message=grails-a");
             HttpBackend backendB = new HttpBackend("pid=2002|identity=b|message=grails-b");
             TcpFailoverProxy proxy = new TcpFailoverProxy(0, "127.0.0.1", backendA.port())) {
            final int publicPort = proxy.publicPort();
            assertEquals("pid=1001|identity=a|message=grails-a", getTier15(publicPort));

            backendA.stop();
            proxy.failOverTo("127.0.0.1", backendB.port());

            assertEquals(publicPort, proxy.publicPort());
            assertTrue(proxy.isListening());
            assertEquals("pid=2002|identity=b|message=grails-b", getTier15(publicPort));
        }
    }

    private static String getTier15(final int port) throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) URI.create(
            "http://127.0.0.1:" + port + "/tier15").toURL().openConnection();
        connection.setConnectTimeout(2_000);
        connection.setReadTimeout(2_000);
        connection.setRequestProperty("Connection", "close");
        try {
            assertEquals(200, connection.getResponseCode());
            return new String(connection.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        } finally {
            connection.disconnect();
        }
    }

    private static final class HttpBackend implements AutoCloseable {
        private final HttpServer server;

        private HttpBackend(final String body) throws IOException {
            this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            this.server.createContext("/tier15", exchange -> {
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(bytes);
                }
            });
            this.server.start();
        }

        private int port() {
            return server.getAddress().getPort();
        }

        private void stop() {
            close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
