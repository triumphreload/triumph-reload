package com.triumphinteractive.reload.browser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Serves the browser client and a loopback server-sent event stream.
 *
 * <p>The stream blocks on the request thread. No publisher thread exists when no browser is
 * connected. Events appear only after {@link BrowserReloadListener} publishes them, which happens
 * after the engine reports a terminal outcome.</p>
 */
public class BrowserEventsServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private final transient BrowserEventBus bus;
    private final transient BrowserConfig config;
    private static final BrowserEventBus.BrowserEvent STOP = new BrowserEventBus.BrowserEvent("", "stop", "{}");
    private final transient java.util.Set<LinkedBlockingQueue<BrowserEventBus.BrowserEvent>> streams = new java.util.HashSet<>();
    private transient boolean stopping;

    /**
     * Creates the events servlet.
     *
     * @param bus shared event bus
     * @param config configuration captured when Triumph attached
     */
    public BrowserEventsServlet(final BrowserEventBus bus, final BrowserConfig config) {
        this.bus = bus;
        this.config = config;
    }

    @Override
    protected void doGet(final HttpServletRequest request, final HttpServletResponse response) throws IOException {
        if (!config.enabled() || !BrowserAccess.allowsTransportPeer(request) || !trustedAuthority(request)
            || request.getHeader("Origin") != null && !sameOrigin(request)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        final String uri = request.getRequestURI() == null ? "" : request.getRequestURI();
        if (uri.endsWith("/client.js")) {
            serveClient(request, response);
            return;
        }
        serveEvents(request, response);
    }

    private static boolean sameOrigin(final HttpServletRequest request) {
        try {
            final java.net.URI origin = java.net.URI.create(request.getHeader("Origin"));
            final int port = origin.getPort() < 0 ? ("https".equals(origin.getScheme()) ? 443 : 80) : origin.getPort();
            return request.getScheme().equals(origin.getScheme())
                && request.getServerName().equals(origin.getHost()) && request.getServerPort() == port;
        } catch (final IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean trustedAuthority(final HttpServletRequest request) {
        jakarta.servlet.ServletRequest transport = request;
        while (transport instanceof jakarta.servlet.ServletRequestWrapper wrapper) {
            transport = wrapper.getRequest();
        }
        if (!(transport instanceof HttpServletRequest http)) {
            return false;
        }
        // Host and getServerName are client-controlled, even for a loopback socket (DNS rebinding).
        // Compare the raw authority to local names from the unwrapped transport, never to DNS resolution.
        final java.util.Enumeration<String> authorities = http.getHeaders("Host");
        if (authorities == null || !authorities.hasMoreElements()) {
            return false;
        }
        final String authority = authorities.nextElement();
        if (authorities.hasMoreElements()) {
            return false;
        }
        try {
            final java.net.URI parsed = java.net.URI.create("http://" + authority);
            final String host = parsed.getHost();
            if (host == null || parsed.getRawUserInfo() != null || !parsed.getRawPath().isEmpty()
                || parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
                return false;
            }
            final String localHost = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
            return "localhost".equalsIgnoreCase(localHost) || "127.0.0.1".equals(localHost) || "::1".equals(localHost)
                || localHost.equalsIgnoreCase(transport.getLocalName()) || localHost.equalsIgnoreCase(transport.getLocalAddr());
        } catch (final IllegalArgumentException invalid) {
            return false;
        }
    }

    private void serveClient(final HttpServletRequest request, final HttpServletResponse response) throws IOException {
        final byte[] body = BrowserClientScript.source(new BrowserConfig(true,
            request.getContextPath() + config.path()), request.getContextPath()).getBytes(StandardCharsets.UTF_8);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/javascript");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    private void serveEvents(final HttpServletRequest request, final HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");
        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            return;
        }
        final String seen = request.getHeader("Last-Event-ID");
        final boolean fresh = seen == null || seen.isBlank();
        final BrowserEventBus.BrowserEvent checkpoint;
        final LinkedBlockingQueue<BrowserEventBus.BrowserEvent> queue;
        synchronized (streams) {
            if (stopping) {
                return;
            }
            // Publish uses the same monitor, so the checkpoint and subscription have no gap.
            synchronized (bus) {
                checkpoint = fresh ? bus.replayAfter(null) : null;
                queue = bus.subscribe();
            }
            streams.add(queue);
        }
        try {
            response.getWriter().write("retry: 1000\n\n");
            if (!flush(response)) {
                return;
            }
            // Fresh streams retain their subscription-time checkpoint, not a post-flush snapshot.
            // Reconnect events queued before the replay are covered by it and must not be resent.
            // The watermark comes from server history, never from a possibly stale client id.
            final boolean published = bus.last() != null;
            final BrowserEventBus.BrowserEvent replay = fresh ? checkpoint : bus.replayAfter(seen);
            long watermark = published ? sequenceOf(seen) : -1L;
            if (replay != null) {
                if (!write(response, replay)) {
                    return;
                }
                watermark = sequenceOf(replay.id());
            }
            while (!Thread.currentThread().isInterrupted()) {
                final BrowserEventBus.BrowserEvent event = bus.poll(queue, 15L);
                if (event == STOP) {
                    return;
                }
                if (event == null) {
                    response.getWriter().write(": ping\n\n");
                    if (!flush(response)) {
                        return;
                    }
                    continue;
                }
                if (sequenceOf(event.id()) <= watermark) {
                    continue;
                }
                if (!write(response, event)) {
                    return;
                }
                watermark = sequenceOf(event.id());
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            bus.unsubscribe(queue);
            synchronized (streams) {
                streams.remove(queue);
            }
        }
    }

    /** Ends this context's streams before its web server begins graceful shutdown. */
    public void closeStreams() {
        synchronized (streams) {
            stopping = true;
            for (final LinkedBlockingQueue<BrowserEventBus.BrowserEvent> queue : streams) {
                bus.unsubscribe(queue);
                queue.clear();
                queue.offer(STOP);
            }
        }
    }

    @Override
    public void destroy() {
        closeStreams();
        super.destroy();
    }

    private static long sequenceOf(final String id) {
        if (id == null) {
            return -1L;
        }
        try {
            return Long.parseLong(id.trim());
        } catch (final NumberFormatException invalid) {
            return -1L;
        }
    }

    private static boolean write(final HttpServletResponse response, final BrowserEventBus.BrowserEvent event)
        throws IOException {
        final String payload = "id: " + event.id() + "\n"
            + "event: " + event.type() + "\n"
            + "data: " + event.data() + "\n\n";
        response.getWriter().write(payload);
        return flush(response);
    }

    private static boolean flush(final HttpServletResponse response) throws IOException {
        response.getWriter().flush();
        if (response.getWriter().checkError()) {
            // Navigating away after a reload normally closes the previous EventSource.
            // Let the caller unsubscribe in finally. Real servlet I/O exceptions still propagate.
            return false;
        }
        response.flushBuffer();
        return true;
    }
}
