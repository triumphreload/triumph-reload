package com.triumphinteractive.reload.proxy;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

final class EchoBackend implements AutoCloseable {
    private final String backendId;
    private final ServerSocket serverSocket;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final Thread acceptThread;

    EchoBackend(String backendId) throws IOException {
        this.backendId = backendId;
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.acceptThread = Thread.ofVirtual().name("echo-backend-" + backendId).start(this::acceptConnections);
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
                Socket client = serverSocket.accept();
                Thread.ofVirtual().name("echo-backend-client-" + backendId).start(() -> reply(client));
            } catch (IOException exception) {
                if (!closed.get()) {
                    throw new IllegalStateException("Echo backend accept loop failed", exception);
                }
            }
        }
    }

    private void reply(Socket client) {
        clients.add(client);
        try (client;
             BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new java.io.OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line != null) {
                writer.write(backendId + "|" + line);
                writer.newLine();
                writer.flush();
            }
        } catch (IOException ignored) {
            // A test client may close before sending a complete line.
        } finally {
            clients.remove(client);
        }
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            serverSocket.close();
            for (Socket client : clients) {
                client.close();
            }
        }
    }
}
