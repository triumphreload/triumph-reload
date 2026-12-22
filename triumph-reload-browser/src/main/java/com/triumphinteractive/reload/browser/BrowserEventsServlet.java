package com.triumphinteractive.reload.browser;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.triumphinteractive.reload.core.FatalErrors;

/**
 * Serves the browser client and a loopback server-sent event stream.
 *
 * <p>A stream holds no request thread while it is open, so open tabs can't use up the request threads of the
 * application. It writes only when the container reports that the connection accepts data, so a browser that
 * stops reading holds no thread at all. There are two fallbacks:</p>
 *
 * <ul>
 * <li>When a filter's response wrapper or the container doesn't support a {@link WriteListener}, a daemon thread
 * writes to the stream while there is something to write. No two streams share one, so a browser that stops
 * reading delays only itself.</li>
 * <li>When a filter, the servlet registration, or the container doesn't support asynchronous requests, the
 * stream blocks its request thread.</li>
 * </ul>
 *
 * <p>Events appear only after {@link BrowserReloadListener} publishes them, which happens after the engine
 * reports a terminal outcome.</p>
 */
public class BrowserEventsServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final Duration HEARTBEAT = Duration.ofSeconds(15);
    /** After a failed write, the container reports the error itself. It gets this long to do so. */
    private static final long CONTAINER_ERROR_MILLIS = 1000L;
    /** A container calls the write listener right away. A filter that ignores the listener never does. */
    private static final long LISTENER_MILLIS = 2000L;
    /** Upper bound for closing all streams, whatever their browsers and completion callbacks do. */
    private static final long SHUTDOWN_NANOS = Duration.ofSeconds(2).toNanos();
    /** The last part of the shutdown, in which interrupted writes can still end in an orderly way. */
    private static final long INTERRUPTED_NANOS = Duration.ofMillis(500).toNanos();
    private static final String PING = ": ping\n\n";
    private final transient BrowserEventBus bus;
    private final transient BrowserConfig config;
    private final transient Duration heartbeat;
    private static final BrowserEventBus.BrowserEvent STOP = new BrowserEventBus.BrowserEvent("", "stop", "{}");
    private final transient Set<EventStream> streams = new HashSet<>();
    private final transient ThreadFactory writerThreads;
    private final transient ThreadPoolExecutor writers;
    private final transient ScheduledThreadPoolExecutor timer;
    private transient boolean stopping;
    /** Set by the first call that closes the streams. Later calls get no additional time. */
    private transient long shutdownDeadline;

    /**
     * Creates the events servlet.
     *
     * @param bus shared event bus
     * @param config configuration captured when Triumph attached
     */
    public BrowserEventsServlet(final BrowserEventBus bus, final BrowserConfig config) {
        this(bus, config, HEARTBEAT);
    }

    BrowserEventsServlet(final BrowserEventBus bus, final BrowserConfig config, final Duration heartbeat) {
        this(bus, config, heartbeat, daemonThreads("triumph-browser-events-"));
    }

    BrowserEventsServlet(final BrowserEventBus bus, final BrowserConfig config, final Duration heartbeat,
        final ThreadFactory writerThreads) {
        this.bus = bus;
        this.config = config;
        this.heartbeat = heartbeat;
        this.writerThreads = writerThreads;
        // Neither pool starts a thread before the first stream needs it. Writers have no limit and no queue, so a
        // task never waits for another one that is stuck. A stream uses at most one writer at a time.
        writers = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 10L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            writerThreads);
        timer = new ScheduledThreadPoolExecutor(1, daemonThreads("triumph-browser-heartbeat-"));
        timer.setRemoveOnCancelPolicy(true);
    }

    private static ThreadFactory daemonThreads(final String prefix) {
        final AtomicInteger number = new AtomicInteger();
        return task -> {
            // A request thread creates these, but they must not keep its application class loader alive.
            final Thread thread = new Thread(null, task, prefix + number.incrementAndGet(), 0L, false);
            thread.setContextClassLoader(BrowserEventsServlet.class.getClassLoader());
            thread.setDaemon(true);
            return thread;
        };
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
        final AsyncContext async = startAsync(request);
        if (async == null) {
            final EventStream stream = new EventStream(response, request.getHeader("Last-Event-ID"));
            if (register(stream)) {
                stream.block();
            }
            return;
        }
        final AsyncStream stream = new AsyncStream(async, response, request.getHeader("Last-Event-ID"));
        try {
            async.setTimeout(0L);
            async.addListener(stream);
            if (register(stream)) {
                stream.start();
            } else {
                stream.finish();
            }
        } catch (final IOException | RuntimeException | Error failure) {
            final Throwable primary = attempt(FatalErrors.unwrap(failure), stream::finish);
            rethrow(primary);
            throw (IOException) primary;
        }
    }

    /** Returns null when a filter, the servlet registration, or the container doesn't support it. */
    private static AsyncContext startAsync(final HttpServletRequest request) {
        if (!request.isAsyncSupported()) {
            return null;
        }
        try {
            return request.startAsync();
        } catch (final IllegalStateException unsupported) {
            return null;
        }
    }

    private boolean register(final EventStream stream) {
        synchronized (streams) {
            if (stopping) {
                return false;
            }
            stream.subscribe();
            streams.add(stream);
            return true;
        }
    }

    int openStreams() {
        synchronized (streams) {
            return streams.size();
        }
    }

    /**
     * Ends this context's streams before its web server begins graceful shutdown.
     *
     * <p>Nothing here writes to a browser or completes a request on the calling thread. Afterwards no stream is
     * subscribed anymore. A write or a completion callback that ignores its interrupt can outlast this call, but
     * only on its own thread, which ends the stream when it returns. That is a daemon thread, or the request
     * thread of a stream without support for asynchronous requests.</p>
     */
    public void closeStreams() {
        final long deadline;
        final List<EventStream> open;
        synchronized (streams) {
            if (!stopping) {
                stopping = true;
                shutdownDeadline = System.nanoTime() + SHUTDOWN_NANOS;
            }
            deadline = shutdownDeadline;
            open = List.copyOf(streams);
            streams.clear();
        }
        Throwable failure = null;
        for (final EventStream stream : open) {
            failure = attempt(failure, stream::detach);
        }
        for (final EventStream stream : open) {
            failure = attempt(failure, stream::stop);
        }
        timer.shutdownNow();
        writers.shutdown();
        try {
            if (!writers.awaitTermination(deadline - INTERRUPTED_NANOS - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                // Without a queue, there are no waiting tasks that this could drop.
                writers.shutdownNow();
                writers.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            }
        } catch (final InterruptedException interrupted) {
            writers.shutdownNow();
            Thread.currentThread().interrupt();
        }
        rethrow(failure);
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

    /** Runs one cleanup step. An earlier failure stays primary unless only the new one is fatal. */
    private static Throwable attempt(final Throwable earlier, final Runnable step) {
        try {
            step.run();
            return earlier;
        } catch (final RuntimeException | Error failure) {
            return FatalErrors.combine(earlier, FatalErrors.unwrap(failure));
        }
    }

    private static void rethrow(final Throwable failure) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException exception) {
            throw exception;
        }
    }

    /** A timer only stores the failure of a task, so this also reports it like that of any other thread. */
    private static Runnable reporting(final Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (final RuntimeException | Error failure) {
                final Thread thread = Thread.currentThread();
                thread.getUncaughtExceptionHandler().uncaughtException(thread, failure);
                throw failure;
            }
        };
    }

    /** One connected browser. Only one thread at a time may write to it. */
    private class EventStream {
        final HttpServletResponse response;
        private final String seen;
        private final boolean fresh;
        private BrowserEventBus.BrowserEvent checkpoint;
        private long watermark = -1L;
        private boolean opened;
        private boolean replayed;
        private volatile boolean stopped;
        /** Published before any other thread can see this stream. */
        LinkedBlockingQueue<BrowserEventBus.BrowserEvent> queue;

        EventStream(final HttpServletResponse response, final String seen) {
            this.response = response;
            this.seen = seen;
            this.fresh = seen == null || seen.isBlank();
        }

        final void subscribe() {
            // Publish uses the same monitor, so the checkpoint and subscription have no gap.
            synchronized (bus) {
                checkpoint = fresh ? bus.replayAfter(null) : null;
                queue = bus.subscribe(this::wakeUp, this::overflow);
            }
        }

        /** Called without blocking when there is something to write. */
        void wakeUp() {
        }

        /** Called without blocking when events were dropped, because the browser is too far behind. */
        void overflow() {
        }

        /** Whether nothing may be written anymore. */
        boolean ended() {
            return stopped;
        }

        /** Takes the stream off the bus. Never waits for its writer. */
        void detach() {
            bus.unsubscribe(queue);
        }

        /** Asks the stream to end. Its writer does that, because it may be writing right now. */
        void stop() {
            stopped = true;
            queue.offer(STOP);
        }

        final void release() {
            detach();
            synchronized (streams) {
                streams.remove(this);
            }
        }

        /** Writes until the browser disconnects or the servlet stops. */
        final void block() throws IOException {
            try {
                boolean connected = true;
                for (String part = opening(); connected && part != null; part = connected ? opening() : null) {
                    connected = send(part, null);
                }
                while (connected && !ended() && !Thread.currentThread().isInterrupted()) {
                    final BrowserEventBus.BrowserEvent event = queue.poll(heartbeat.toMillis(), TimeUnit.MILLISECONDS);
                    if (event == STOP) {
                        return;
                    }
                    final String part = event == null ? PING : unseen(event);
                    connected = part == null || send(part, null);
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                release();
            }
        }

        /** The next part of the start of the stream, or null after it. Each part is flushed before the next one. */
        final String opening() {
            if (!opened) {
                opened = true;
                return "retry: 1000\n\n";
            }
            if (replayed) {
                return null;
            }
            replayed = true;
            // Fresh streams retain their subscription-time checkpoint, not a post-flush snapshot.
            // Reconnect events queued before the replay are covered by it and must not be resent.
            // The watermark comes from server history, never from a possibly stale client id.
            final boolean published = bus.last() != null;
            final BrowserEventBus.BrowserEvent replay = fresh ? checkpoint : bus.replayAfter(seen);
            watermark = published ? sequenceOf(seen) : -1L;
            return replay == null ? null : format(replay);
        }

        /** Returns null for an event that the replay already covered. */
        final String unseen(final BrowserEventBus.BrowserEvent event) {
            return sequenceOf(event.id()) <= watermark ? null : format(event);
        }

        private String format(final BrowserEventBus.BrowserEvent event) {
            watermark = sequenceOf(event.id());
            return "id: " + event.id() + "\n"
                + "event: " + event.type() + "\n"
                + "data: " + event.data() + "\n\n";
        }

        /**
         * Writes and flushes, and may block. The container can end the stream from within each of these calls, so
         * nothing follows one of them unchecked.
         *
         * @param output stream to write to, or null to use the writer of the response
         * @return whether the stream is still connected
         */
        final boolean send(final String part, final ServletOutputStream output) throws IOException {
            if (output != null) {
                output.write(part.getBytes(StandardCharsets.UTF_8));
                if (ended()) {
                    return false;
                }
                output.flush();
            } else {
                final PrintWriter writer = response.getWriter();
                writer.write(part);
                if (ended()) {
                    return false;
                }
                // This also flushes. Navigating away after a reload normally closes the previous EventSource.
                // Real servlet I/O exceptions still propagate.
                if (writer.checkError()) {
                    return false;
                }
            }
            if (ended()) {
                return false;
            }
            response.flushBuffer();
            return !ended();
        }
    }

    /** What the threads of an {@link AsyncStream} do. */
    private enum Activity { IDLE, SCHEDULED, WRITING }

    /**
     * A stream without a thread of its own.
     *
     * <p>The lock guards only the state and is never held during a write or a completion. Whoever moves the
     * activity to {@code WRITING} is the only writer until it moves it back. A callback of the container, which
     * can arrive on the writing thread itself, only marks the stream as terminal then. The writer checks that
     * after each write, and completes the request itself.</p>
     */
    private final class AsyncStream extends EventStream implements AsyncListener, WriteListener {
        private final AsyncContext async;
        private final Object lock = new Object();
        private volatile Future<?> heartbeats;
        private volatile boolean heartbeatDue;
        private volatile ServletOutputStream output;
        /** Whether writes may block because there is no write listener. */
        private volatile boolean blocking;
        /** Only the writer uses it. */
        private boolean unflushed;
        private Activity activity = Activity.IDLE;
        /** Something happened since the writer last looked. */
        private boolean again;
        /** Whether a write is allowed. Otherwise the container still has to call {@link #onWritePossible()}. */
        private boolean writable;
        private boolean listenerCalled;
        /** Nothing may be written anymore. */
        private boolean terminal;
        /** The request must be completed as soon as nobody writes. */
        private boolean completionDue;
        /** Someone completes the request or has done so. */
        private boolean completed;

        private AsyncStream(final AsyncContext async, final HttpServletResponse response, final String seen) {
            super(response, seen);
            this.async = async;
        }

        /** Runs on the request thread, so it leaves even the first write to others. */
        private void start() throws IOException {
            try {
                heartbeats = timer.scheduleWithFixedDelay(reporting(() -> {
                    heartbeatDue = true;
                    wakeUp();
                }), heartbeat.toMillis(), heartbeat.toMillis(), TimeUnit.MILLISECONDS);
                timer.schedule(reporting(this::assumeWritable), LISTENER_MILLIS, TimeUnit.MILLISECONDS);
            } catch (final RejectedExecutionException stopped) {
                // Closing the servlet ends every registered stream, including this one.
                return;
            }
            try {
                output = response.getOutputStream();
                output.setWriteListener(this);
            } catch (final UnsupportedOperationException | IllegalStateException unsupported) {
                FatalErrors.rethrow(FatalErrors.find(unsupported));
                blocking = true;
                synchronized (lock) {
                    listenerCalled = true;
                    writable = true;
                }
                wakeUp();
            }
        }

        /**
         * Some response wrappers accept a write listener and never call it. The write that follows still asks
         * {@code isReady}, so this is harmless when the container is only late.
         */
        private void assumeWritable() {
            synchronized (lock) {
                if (listenerCalled) {
                    return;
                }
                writable = true;
            }
            wakeUp();
        }

        @Override
        void wakeUp() {
            synchronized (lock) {
                if (terminal) {
                    return;
                }
                if (activity != Activity.IDLE || !writable) {
                    again = true;
                    return;
                }
                activity = Activity.SCHEDULED;
            }
            try {
                writers.execute(this::writeScheduled);
            } catch (final RejectedExecutionException stopped) {
                // Closing the servlet ends every registered stream before it stops the writers.
                rethrow(settle(false, null));
            } catch (final Error noThread) {
                // This can be the publishing thread, so the timer completes the request.
                rethrow(attempt(noThread, () -> rethrow(settle(false, null))));
            }
        }

        /**
         * Events were dropped. If that is because the browser stopped reading, the stream ends. The container still
         * holds unsent data, so completing the request now could block one of its threads. That waits until the
         * container reports that the browser reads again, or that the connection failed. The browser then
         * reconnects by itself and gets a full reload.
         */
        @Override
        void overflow() {
            synchronized (lock) {
                if (activity != Activity.IDLE || writable || !listenerCalled) {
                    return;
                }
                terminal = true;
            }
            detach();
        }

        @Override
        boolean ended() {
            synchronized (lock) {
                return terminal;
            }
        }

        @Override
        void detach() {
            super.detach();
            final Future<?> scheduled = heartbeats;
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }

        /** Never completes the request on the calling thread, because that can block. */
        @Override
        void stop() {
            if (!claimCompletion()) {
                return;
            }
            try {
                writers.execute(this::complete);
            } catch (final RejectedExecutionException stopped) {
                // Another thread closed the servlet in the meantime.
                writerThreads.newThread(this::complete).start();
            }
        }

        @Override
        public void onWritePossible() {
            final boolean evicted;
            synchronized (lock) {
                listenerCalled = true;
                writable = true;
                evicted = terminal;
                if (!evicted) {
                    if (activity != Activity.IDLE) {
                        again = true;
                        return;
                    }
                    activity = Activity.WRITING;
                }
            }
            if (evicted) {
                finish();
            } else {
                write();
            }
        }

        private void writeScheduled() {
            synchronized (lock) {
                if (terminal) {
                    activity = Activity.IDLE;
                    return;
                }
                activity = Activity.WRITING;
            }
            write();
        }

        private void write() {
            boolean connected;
            Throwable failure = null;
            do {
                try {
                    connected = transfer();
                } catch (final IOException | RuntimeException disconnected) {
                    // Navigating away after a reload normally closes the previous EventSource.
                    connected = false;
                    failure = FatalErrors.find(disconnected);
                } catch (final Error error) {
                    connected = false;
                    failure = FatalErrors.unwrap(error);
                }
            } while (connected && continues());
            rethrow(settle(connected, failure));
        }

        /** Whether there is more to write. Otherwise the caller must settle right away. */
        private boolean continues() {
            synchronized (lock) {
                if (again && writable && !terminal) {
                    again = false;
                    return true;
                }
                return false;
            }
        }

        /** Writes what there is. Returns whether the browser is still connected. */
        private boolean transfer() throws IOException {
            final ServletOutputStream target = output;
            if (blocking) {
                for (String part = next(); part != null; part = next()) {
                    if (!send(part, target)) {
                        return false;
                    }
                }
                return true;
            }
            while (ready(target)) {
                if (unflushed) {
                    unflushed = false;
                    target.flush();
                    continue;
                }
                final String part = next();
                if (part == null) {
                    return true;
                }
                unflushed = true;
                target.write(part.getBytes(StandardCharsets.UTF_8));
            }
            return true;
        }

        /** When this returns false, the stream ended, or the container calls {@link #onWritePossible()} later. */
        private boolean ready(final ServletOutputStream target) {
            synchronized (lock) {
                if (terminal) {
                    return false;
                }
                // The callback can come on another thread before isReady returns, so this can't be set afterwards.
                writable = false;
            }
            if (!target.isReady()) {
                return false;
            }
            synchronized (lock) {
                writable = true;
                return !terminal;
            }
        }

        private String next() {
            final String opening = opening();
            if (opening != null) {
                return opening;
            }
            for (BrowserEventBus.BrowserEvent event = queue.poll(); event != null; event = queue.poll()) {
                final String part = unseen(event);
                if (part != null) {
                    return part;
                }
            }
            if (heartbeatDue) {
                heartbeatDue = false;
                return PING;
            }
            return null;
        }

        /**
         * Gives up the writer role. Every way out of a write passes through here, so no failure can leave a
         * stream behind that nobody ends.
         *
         * @param failure error to pass on, or null
         * @return the primary failure after the cleanup, or null
         */
        private Throwable settle(final boolean connected, final Throwable failure) {
            final boolean schedule;
            final boolean complete;
            final boolean retire;
            synchronized (lock) {
                activity = Activity.IDLE;
                terminal |= !connected;
                completionDue |= failure != null;
                complete = completionDue && !completed;
                completed |= complete;
                retire = !connected && !completed;
                schedule = !terminal && again && writable;
            }
            if (schedule) {
                // Something arrived after the last look.
                wakeUp();
                return failure;
            }
            Throwable primary = failure;
            if (!connected) {
                primary = attempt(primary, this::detach);
            }
            if (complete) {
                primary = attempt(primary, this::complete);
            } else if (retire) {
                primary = attempt(primary, this::finishLater);
            }
            return primary;
        }

        /** Ends the stream after a failed write, once the container had the chance to report the error itself. */
        private void finishLater() {
            try {
                timer.schedule(reporting(this::stop), CONTAINER_ERROR_MILLIS, TimeUnit.MILLISECONDS);
            } catch (final RejectedExecutionException stopped) {
                finish();
            }
        }

        /** Ends the stream now, or as soon as the active write returns. */
        private void finish() {
            final Throwable failure = attempt(null, this::detach);
            rethrow(claimCompletion() ? attempt(failure, this::complete) : failure);
        }

        /** Stops further writes. Returns whether the caller must complete the request. */
        private boolean claimCompletion() {
            synchronized (lock) {
                terminal = true;
                completionDue = true;
                if (completed || activity == Activity.WRITING) {
                    return false;
                }
                completed = true;
                return true;
            }
        }

        private void complete() {
            final Throwable failure = attempt(null, this::release);
            rethrow(attempt(failure, () -> {
                try {
                    async.complete();
                } catch (final IllegalStateException endedByContainer) {
                    // The container completed the request on its own.
                    FatalErrors.rethrow(FatalErrors.find(endedByContainer));
                }
            }));
        }

        @Override
        public void onComplete(final AsyncEvent event) {
            synchronized (lock) {
                terminal = true;
                completed = true;
            }
            release();
        }

        @Override
        public void onTimeout(final AsyncEvent event) {
            finish();
        }

        @Override
        public void onError(final AsyncEvent event) {
            finish();
        }

        @Override
        public void onError(final Throwable failure) {
            finish();
        }

        @Override
        public void onStartAsync(final AsyncEvent event) {
            // Nothing dispatches this request again.
        }
    }
}
