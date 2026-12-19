package com.triumphinteractive.reload.proxy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A loopback-only TCP reverse proxy whose next accepted connection uses the current backend.
 * Existing connections retain the backend selected when they were accepted.
 */
public final class TcpFailoverProxy implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final AtomicReference<Backend> activeBackend;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final Thread acceptThread;

    public TcpFailoverProxy(int publicPort, String backendHost, int backendPort) throws IOException {
        this.activeBackend = new AtomicReference<>(backend(backendHost, backendPort));
        this.serverSocket = new ServerSocket(publicPort, 50, InetAddress.getLoopbackAddress());
        this.acceptThread = Thread.ofVirtual().name("tcp-failover-proxy-accept").start(this::acceptConnections);
    }

    public int publicPort() {
        return serverSocket.getLocalPort();
    }

    public boolean isListening() {
        return !serverSocket.isClosed() && serverSocket.isBound();
    }

    /** Atomically selects the backend used by subsequently accepted connections. */
    public void failOverTo(String host, int port) {
        activeBackend.set(backend(host, port));
    }

    private void acceptConnections() {
        while (!closed.get()) {
            try {
                Socket client = serverSocket.accept();
                openSockets.add(client);
                if (closed.get()) {
                    openSockets.remove(client);
                    closeQuietly(client);
                    return;
                }
                Backend backend = activeBackend.get();
                Thread.ofVirtual().name("tcp-failover-proxy-connection").start(() -> forward(client, backend));
            } catch (IOException exception) {
                if (!closed.get()) {
                    throw new IllegalStateException("Proxy accept loop failed", exception);
                }
            }
        }
    }

    private void forward(Socket client, Backend backend) {
        Socket target = new Socket();
        openSockets.add(target);
        try {
            if (closed.get()) {
                return;
            }
            target.connect(new InetSocketAddress(backend.host(), backend.port()));
            Thread clientToBackend = Thread.ofVirtual().name("tcp-failover-proxy-client-to-backend")
                .start(() -> copy(client, target));
            copy(target, client);
            clientToBackend.join();
        } catch (IOException exception) {
            // A backend can disappear while a connection is being established or forwarded.
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } finally {
            openSockets.remove(client);
            openSockets.remove(target);
            closeQuietly(client);
            closeQuietly(target);
        }
    }

    private static void copy(Socket source, Socket destination) {
        try {
            source.getInputStream().transferTo(destination.getOutputStream());
        } catch (IOException ignored) {
            // Closing either half of a proxied connection stops the other copy direction.
        } finally {
            try {
                if (!destination.isClosed() && !destination.isOutputShutdown()) {
                    destination.shutdownOutput();
                }
            } catch (IOException ignored) {
                // The socket is already closing.
            }
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The socket is already closing.
        }
    }

    private static Backend backend(String host, int port) {
        Objects.requireNonNull(host, "host");
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        return new Backend(host, port);
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            serverSocket.close();
            for (Socket socket : openSockets) {
                closeQuietly(socket);
            }
            try {
                acceptThread.join(2_000);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Backend(String host, int port) {
    }
}
