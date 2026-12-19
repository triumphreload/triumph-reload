package com.triumphinteractive.reload.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TcpFailoverProxyTest {
    @Test
    void keepsItsPublicPortBoundWhileNewConnectionsFailOver() throws IOException {
        try (EchoBackend backendA = new EchoBackend("backend-A");
             EchoBackend backendB = new EchoBackend("backend-B");
             TcpFailoverProxy proxy = new TcpFailoverProxy(0, "127.0.0.1", backendA.port())) {
            int publicPort = proxy.publicPort();

            assertEquals("backend-A|GET /before", request(publicPort, "GET /before"));

            backendA.stop();
            proxy.failOverTo("127.0.0.1", backendB.port());

            assertEquals(publicPort, proxy.publicPort());
            assertTrue(proxy.isListening());
            assertEquals("backend-B|GET /after", request(publicPort, "GET /after"));
            assertEquals("backend-B|GET /half-close", requestWithClientHalfClose(publicPort, "GET /half-close"));
            assertFalse(proxy.publicPort() == 0);
        }
    }

    private static String request(int port, String line) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
             BufferedWriter writer = new BufferedWriter(new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            socket.setSoTimeout(2_000);
            writer.write(line);
            writer.newLine();
            writer.flush();
            return reader.readLine();
        }
    }

    private static String requestWithClientHalfClose(int port, String line) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
             BufferedWriter writer = new BufferedWriter(new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            socket.setSoTimeout(2_000);
            writer.write(line);
            writer.newLine();
            writer.flush();
            socket.shutdownOutput();
            return reader.readLine();
        }
    }
}
