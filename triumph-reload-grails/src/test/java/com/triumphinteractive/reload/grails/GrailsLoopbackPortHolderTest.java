package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class GrailsLoopbackPortHolderTest {
    @Test
    void rejectsANonLoopbackBackend() {
        assertThrows(IllegalArgumentException.class, () ->
            new GrailsLoopbackPortHolder(0, "8.8.8.8", 80));
    }

    @Test
    void keepsItsPublicPortBoundWhileNewConnectionsFailOver() throws IOException {
        try (EchoBackend backendA = new EchoBackend(0, "backend-A");
             EchoBackend backendB = new EchoBackend(0, "backend-B");
             GrailsLoopbackPortHolder holder = new GrailsLoopbackPortHolder(0, "127.0.0.1", backendA.port())) {
            final int publicPort = holder.publicPort();
            assertEquals("backend-A|GET /before", request(publicPort, "GET /before"));

            holder.failOverTo("127.0.0.1", backendB.port());
            backendA.stop();

            assertEquals(publicPort, holder.publicPort());
            assertTrue(holder.isListening());
            assertEquals(backendB.port(), holder.backendPort());
            assertEquals("backend-B|GET /after", request(publicPort, "GET /after"));
        }
    }

    @Test
    void bindsTheAdvertisedIpv4LoopbackEndpoint() throws IOException {
        try (EchoBackend backend = new EchoBackend(0, "backend");
             GrailsLoopbackPortHolder holder = new GrailsLoopbackPortHolder(0, "127.0.0.1", backend.port())) {
            final InetAddress advertised = InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST);
            assertEquals("127.0.0.1", advertised.getHostAddress());
            try (Socket socket = new Socket(advertised, holder.publicPort());
                 BufferedWriter writer = new BufferedWriter(
                     new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                 BufferedReader reader = new BufferedReader(
                     new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                socket.setSoTimeout(2_000);
                writer.write("GET /ipv4");
                writer.newLine();
                writer.flush();
                assertEquals("backend|GET /ipv4", reader.readLine());
            }
        }
    }

    @Test
    void keepsAcceptingAfterATransientAcceptFailure() throws IOException {
        final AtomicInteger calls = new AtomicInteger();
        try (EchoBackend backend = new EchoBackend(0, "backend");
             GrailsLoopbackPortHolder holder = new GrailsLoopbackPortHolder(0, "127.0.0.1", backend.port(), server -> {
                 final int call = calls.incrementAndGet();
                 if (call == 1 || call == 3) {
                     throw new IOException("injected: too many open files");
                 }
                 return server.accept();
             })) {
            assertEquals("backend|GET /first", request(holder.publicPort(), "GET /first"));
            assertEquals("backend|GET /second", request(holder.publicPort(), "GET /second"));
            assertTrue(calls.get() >= 4, "both injected failures must have happened: " + calls);
            assertTrue(holder.isListening());
        }
    }

    @Test
    @Timeout(20)
    void closeEndsTheBackoffOfAnAcceptLoopThatKeepsFailing() throws Exception {
        final CountDownLatch failures = new CountDownLatch(3);
        final AtomicReference<Thread> loop = new AtomicReference<>();
        final GrailsLoopbackPortHolder holder = new GrailsLoopbackPortHolder(0, "127.0.0.1", 1, server -> {
            loop.set(Thread.currentThread());
            failures.countDown();
            throw new IOException("injected permanent failure");
        });
        try {
            assertTrue(failures.await(10, TimeUnit.SECONDS), "the loop must try again after each failure");
        } finally {
            holder.close();
        }
        assertTrue(loop.get().join(java.time.Duration.ofSeconds(10)), "close must end the accept thread");
        assertFalse(holder.isListening());
    }

    @Test
    @Timeout(20)
    void aFatalErrorEndsTheLoopAndReleasesThePort() throws Exception {
        final AtomicReference<Thread> loop = new AtomicReference<>();
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch started = new CountDownLatch(1);
        try (GrailsLoopbackPortHolder holder = new GrailsLoopbackPortHolder(0, "127.0.0.1", 1, server -> {
            loop.set(Thread.currentThread());
            calls.incrementAndGet();
            started.countDown();
            throw new IOException("wrapper", new OutOfMemoryError("injected"));
        })) {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertTrue(loop.get().join(java.time.Duration.ofSeconds(10)), "a fatal error must not be retried");
            assertEquals(1, calls.get());
            assertFalse(holder.isListening(), "a port nobody answers on must not stay bound");
        }
    }

    private static String request(final int port, final String line) throws IOException {
        try (Socket socket = new Socket(InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST), port);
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

    static final class EchoBackend implements AutoCloseable {
        private final String backendId;
        private final ServerSocket serverSocket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

        EchoBackend(final int port, final String backendId) throws IOException {
            this.backendId = backendId;
            this.serverSocket = new ServerSocket(
                port, 50, InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST));
            Thread.ofVirtual().name("grails-echo-backend-" + backendId).start(this::acceptConnections);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        void stop() throws IOException {
            close();
        }

        private void acceptConnections() {
            while (!closed.get()) {
                try {
                    final Socket client = serverSocket.accept();
                    Thread.ofVirtual().name("grails-echo-backend-client-" + backendId).start(() -> reply(client));
                } catch (final IOException exception) {
                    if (!closed.get()) {
                        throw new IllegalStateException("Echo backend accept loop failed", exception);
                    }
                }
            }
        }

        private void reply(final Socket client) {
            clients.add(client);
            try (client;
                 BufferedReader reader = new BufferedReader(
                     new java.io.InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter writer = new BufferedWriter(
                     new java.io.OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {
                final String line = reader.readLine();
                if (line != null) {
                    writer.write(backendId + "|" + line);
                    writer.newLine();
                    writer.flush();
                }
            } catch (final IOException ignored) {
                // A test client may close before sending a complete line.
            } finally {
                clients.remove(client);
            }
        }

        @Override
        public void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                serverSocket.close();
                for (final Socket client : clients) {
                    client.close();
                }
            }
        }
    }
}
