package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import com.triumphinteractive.reload.core.FatalErrors;

/**
 * A loopback-only TCP holder whose next accepted connection uses the current backend.
 *
 * <p>The public port stays bound while Grails contexts bind internal ports. Existing connections
 * keep the backend selected when they were accepted. This is not servlet connector transfer, not
 * in-flight preservation, and not zero-downtime.</p>
 */
public final class GrailsLoopbackPortHolder implements AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(GrailsLoopbackPortHolder.class.getName());
    private static final long FIRST_BACKOFF_MILLIS = 50L;
    private static final long LONGEST_BACKOFF_MILLIS = 1_000L;

    private final ServerSocket serverSocket;
    private final Acceptor acceptor;
    private final CountDownLatch closing = new CountDownLatch(1);
    private final AtomicReference<Backend> activeBackend;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final Thread acceptThread;

    /**
     * Binds a loopback public port and forwards new connections to {@code backendHost:backendPort}.
     *
     * @param publicPort public loopback port, or {@code 0} for an ephemeral port
     * @param backendHost current backend host
     * @param backendPort current backend port
     * @throws IOException when the public port cannot be bound
     */
    public GrailsLoopbackPortHolder(final int publicPort, final String backendHost, final int backendPort)
        throws IOException {
        this(publicPort, backendHost, backendPort, ServerSocket::accept);
    }

    GrailsLoopbackPortHolder(
        final int publicPort,
        final String backendHost,
        final int backendPort,
        final Acceptor acceptor
    ) throws IOException {
        this.acceptor = Objects.requireNonNull(acceptor, "acceptor");
        this.activeBackend = new AtomicReference<>(backend(backendHost, backendPort));
        this.serverSocket = new ServerSocket(
            publicPort, 50, InetAddress.getByName(GrailsLoopbackPortHandoff.LOOPBACK_HOST));
        this.acceptThread = Thread.ofVirtual().name("triumph-grails-port-holder-accept").start(this::acceptConnections);
    }

    /** Returns the bound public loopback port. */
    public int publicPort() {
        return serverSocket.getLocalPort();
    }

    /** Returns the port currently selected for newly accepted connections. */
    public int backendPort() {
        return activeBackend.get().port();
    }

    /** Returns whether the public port is still bound. */
    public boolean isListening() {
        return !serverSocket.isClosed() && serverSocket.isBound();
    }

    /** Selects the backend used by subsequently accepted connections. */
    public void failOverTo(final String host, final int port) {
        activeBackend.set(backend(host, port));
    }

    /**
     * Accepts connections until the holder closes.
     *
     * <p>One failed accept, for example while the process is out of file handles, must not end the only
     * accept thread: the port would stay bound with nobody answering. If the loop does end while the holder is
     * open, the port is released so that clients get a refusal instead of a hang.</p>
     */
    private void acceptConnections() {
        try {
            int failures = 0;
            while (!closed.get() && !serverSocket.isClosed()) {
                try {
                    accept();
                    failures = 0;
                } catch (final IOException | RuntimeException | Error failure) {
                    FatalErrors.rethrow(FatalErrors.unwrap(failure));
                    if (closed.get() || serverSocket.isClosed()) {
                        return;
                    }
                    final long delay = Math.min(LONGEST_BACKOFF_MILLIS,
                        FIRST_BACKOFF_MILLIS << Math.min(failures, 5));
                    failures++;
                    LOGGER.log(System.Logger.Level.WARNING, "[triumph] accepting a connection on port "
                        + publicPort() + " failed; trying again in " + delay + " ms", failure);
                    if (closing.await(delay, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                }
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(serverSocket);
        }
    }

    private void accept() throws IOException {
        final Socket client = acceptor.accept(serverSocket);
        openSockets.add(client);
        boolean forwarding = false;
        try {
            if (!closed.get()) {
                final Backend backend = activeBackend.get();
                Thread.ofVirtual().name("triumph-grails-port-holder-connection").start(() -> forward(client, backend));
                forwarding = true;
            }
        } finally {
            if (!forwarding) {
                openSockets.remove(client);
                closeQuietly(client);
            }
        }
    }

    private void forward(final Socket client, final Backend backend) {
        final Socket target = new Socket();
        openSockets.add(target);
        try {
            if (closed.get()) {
                return;
            }
            target.connect(new InetSocketAddress(backend.host(), backend.port()));
            final Thread clientToBackend = Thread.ofVirtual().name("triumph-grails-port-holder-client-to-backend")
                .start(() -> copy(client, target));
            copy(target, client);
            clientToBackend.join();
        } catch (final IOException ignored) {
            // A backend can disappear while a connection is being established or forwarded.
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
        } finally {
            openSockets.remove(client);
            openSockets.remove(target);
            closeQuietly(client);
            closeQuietly(target);
        }
    }

    private static void copy(final Socket source, final Socket destination) {
        try {
            source.getInputStream().transferTo(destination.getOutputStream());
        } catch (final IOException ignored) {
            // Closing either half of a proxied connection stops the other copy direction.
        } finally {
            try {
                if (!destination.isClosed() && !destination.isOutputShutdown()) {
                    destination.shutdownOutput();
                }
            } catch (final IOException ignored) {
                // The socket is already closing.
            }
        }
    }

    private static void closeQuietly(final java.io.Closeable socket) {
        try {
            socket.close();
        } catch (final IOException ignored) {
            // The socket is already closing.
        }
    }

    private static Backend backend(final String host, final int port) {
        Objects.requireNonNull(host, "host");
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        try {
            if (!InetAddress.getByName(host).isLoopbackAddress()) {
                throw new IllegalArgumentException("Grails loopback port holder backend must be loopback: " + host);
            }
        } catch (final java.net.UnknownHostException exception) {
            throw new IllegalArgumentException("Grails loopback port holder backend host is unknown: " + host, exception);
        }
        return new Backend(host, port);
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            closing.countDown();
            serverSocket.close();
            for (final Socket socket : openSockets) {
                closeQuietly(socket);
            }
            try {
                acceptThread.join(2_000);
            } catch (final InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Backend(String host, int port) {
    }

    /** Waits for the next connection. */
    @FunctionalInterface
    interface Acceptor {
        Socket accept(ServerSocket serverSocket) throws IOException;
    }
}
