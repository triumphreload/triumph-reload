package com.triumphinteractive.reload.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class TcpFailoverProxyMainTest {
    @Test
    void prepareControlFileAcceptsParentlessRelativeName() throws IOException {
        final Path relative = Path.of("tcp-failover-proxy-control-" + System.nanoTime() + ".txt");
        assertNull(relative.getParent());
        final Path prepared = TcpFailoverProxyMain.prepareControlFile(relative);
        try {
            assertTrue(Files.exists(prepared));
            assertNotNull(prepared.getParent());
        } finally {
            Files.deleteIfExists(prepared);
        }
    }

    @Test
    void applyControlFailOverThenClose() throws IOException {
        try (EchoBackend backendA = new EchoBackend("backend-A");
             EchoBackend backendB = new EchoBackend("backend-B");
             TcpFailoverProxy proxy = new TcpFailoverProxy(0, "127.0.0.1", backendA.port())) {
            assertEquals("backend-A|GET /before", request(proxy.publicPort(), "GET /before"));
            final AtomicBoolean running = new AtomicBoolean(true);

            assertTrue(TcpFailoverProxyMain.applyControl(
                List.of("# comment", "FAILOVER 127.0.0.1 " + backendB.port()), proxy, running));
            assertTrue(running.get());
            backendA.stop();
            assertEquals("backend-B|GET /after", request(proxy.publicPort(), "GET /after"));

            assertFalse(TcpFailoverProxyMain.applyControl(List.of("CLOSE"), proxy, running));
            assertFalse(running.get());
        }
    }

    private static String request(final int port, final String line) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
             BufferedWriter writer = new BufferedWriter(
                 new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader reader = new BufferedReader(
                 new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            socket.setSoTimeout(2_000);
            writer.write(line);
            writer.newLine();
            writer.flush();
            return reader.readLine();
        }
    }
}
