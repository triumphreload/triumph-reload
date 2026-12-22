package com.triumphinteractive.reload.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BrowserEventsAsyncTest {
    private static final BrowserConfig CONFIG = new BrowserConfig(true, "/__triumph");
    private static final Duration FAST_HEARTBEAT = Duration.ofMillis(100);
    private static final Duration NO_HEARTBEAT = Duration.ofHours(1);
    private static final int TABS = 8;
    private static final int STALLED = 10;
    /** The servlet promises two seconds. The rest is for a busy machine. */
    private static final Duration SHUTDOWN_LIMIT = Duration.ofSeconds(4);

    enum Container { TOMCAT, JETTY }

    @ParameterizedTest
    @EnumSource(Container.class)
    void openTabsLeaveTheFewRequestThreadsToTheApplication(final Container container, @TempDir final Path temp)
        throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, FAST_HEARTBEAT);
        final List<Tab> tabs = new ArrayList<>();
        try (Server server = Server.start(container, servlet, true, temp); HttpClient client = HttpClient.newHttpClient()) {
            for (int index = 0; index < TABS; index++) {
                final Tab tab = new Tab(server.port());
                tabs.add(tab);
                tab.await("event: checkpoint");
            }
            assertEquals(TABS, servlet.openStreams());

            for (int index = 0; index < 20; index++) {
                assertEquals("page", client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.port() + "/page")).timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            }
            bus.publish("reload", "{\"first\":true}");
            for (final Tab tab : tabs) {
                tab.await("data: {\"first\":true}");
                tab.await(": ping");
            }

            for (final Tab tab : tabs.subList(0, TABS / 2)) {
                tab.close();
            }
            await(() -> servlet.openStreams() == TABS / 2, "heartbeats must find the closed tabs");
            assertEquals(TABS / 2, bus.subscriberCount());
            bus.publish("stylesheet", "{\"second\":true}");
            for (final Tab tab : tabs.subList(TABS / 2, TABS)) {
                tab.await("data: {\"second\":true}");
            }

            assertTimeoutPreemptively(Duration.ofSeconds(10), servlet::closeStreams);
            assertEquals(0, servlet.openStreams());
            assertEquals(0, bus.subscriberCount());
            for (final Tab tab : tabs.subList(TABS / 2, TABS)) {
                tab.awaitEndOfResponse();
            }
            await(() -> streamThreads().isEmpty(), "no thread may outlive the servlet");
            try (Tab late = new Tab(server.port())) {
                late.awaitEndOfResponse();
            }
            assertEquals(0, servlet.openStreams());
        } finally {
            for (final Tab tab : tabs) {
                tab.close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void stoppingTheServerEndsOpenStreams(final Container container, @TempDir final Path temp) throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final Server server = Server.start(container, servlet, true, temp);
        try (Tab tab = new Tab(server.port())) {
            tab.await("event: checkpoint");
            assertTimeoutPreemptively(Duration.ofSeconds(30), server::close);
            tab.awaitEndOfResponse();
        } finally {
            server.close();
        }
        assertEquals(0, servlet.openStreams());
        assertEquals(0, bus.subscriberCount());
        await(() -> streamThreads().isEmpty(), "no thread may outlive the servlet");
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void withoutAsyncSupportTheStreamStillWorksOnItsRequestThread(final Container container, @TempDir final Path temp)
        throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, FAST_HEARTBEAT);
        try (Server server = Server.start(container, servlet, false, temp); Tab tab = new Tab(server.port())) {
            tab.await("event: checkpoint");
            bus.publish("reload", "{\"first\":true}");
            tab.await("data: {\"first\":true}");
            tab.await(": ping");
            assertTrue(streamThreads().isEmpty(), "the fallback needs no thread of its own");
            servlet.closeStreams();
            tab.awaitEndOfResponse();
            await(() -> servlet.openStreams() == 0, "the request thread must release the stream");
        }
    }

    @Test
    void aBrowserThatStopsReadingDelaysNeitherOthersNorPublishingNorShutdown() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final CountDownLatch stuck = new CountDownLatch(1);
        final CountDownLatch never = new CountDownLatch(1);
        final MockHttpServletRequest stalledRequest = asyncRequest();
        final AtomicBoolean stalling = new AtomicBoolean();
        final MockHttpServletResponse stalledResponse = new MockHttpServletResponse() {
            @Override
            public void flushBuffer() {
                super.flushBuffer();
                if (stalling.get()) {
                    stuck.countDown();
                    try {
                        never.await();
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException("write interrupted", interrupted);
                    }
                }
            }
        };
        servlet.service(stalledRequest, stalledResponse);
        await(() -> stalledResponse.isCommitted(), "the stream must start before it stalls");
        stalling.set(true);
        final MockHttpServletRequest healthyRequest = asyncRequest();
        final MockHttpServletResponse healthy = new MockHttpServletResponse();
        servlet.service(healthyRequest, healthy);
        final AtomicInteger stalledCompletions = countCompletions(stalledRequest);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> bus.publish("reload", "{}"));
        assertTrue(stuck.await(10, TimeUnit.SECONDS));
        bus.publish("stylesheet", "{\"later\":true}");
        await(() -> content(healthy).contains("\"later\":true"), "a stalled browser must not delay another one");
        assertEquals(0, stalledCompletions.get());

        assertTimeoutPreemptively(Duration.ofSeconds(10), servlet::closeStreams);
        await(() -> stalledCompletions.get() == 1, "the interrupted stream must complete");
        assertEquals(0, servlet.openStreams());
    }

    @Test
    void writesNeverOverlapAndNothingHappensAfterCompletion() throws Exception {
        for (int round = 0; round < 60; round++) {
            final BrowserEventBus bus = new BrowserEventBus();
            final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, Duration.ofMillis(1));
            final AtomicReference<String> violation = new AtomicReference<>();
            final AtomicInteger writing = new AtomicInteger();
            final AtomicBoolean completed = new AtomicBoolean();
            final AtomicInteger completions = new AtomicInteger();
            final MockHttpServletRequest request = asyncRequest();
            final MockHttpServletResponse response = new MockHttpServletResponse() {
                @Override
                public void flushBuffer() {
                    if (writing.getAndIncrement() != 0) {
                        violation.set("overlapping writes");
                    }
                    if (completed.get()) {
                        violation.set("write after completion");
                    }
                    Thread.yield();
                    super.flushBuffer();
                    writing.decrementAndGet();
                }
            };
            servlet.service(request, response);
            final MockAsyncContext async = (MockAsyncContext) request.getAsyncContext();
            async.addListener(new Completion(() -> {
                completed.set(true);
                completions.incrementAndGet();
                if (writing.get() != 0) {
                    violation.set("completed during a write");
                }
            }));

            final int publishers = 3;
            final CyclicBarrier together = new CyclicBarrier(publishers + 2);
            final List<Worker> workers = new ArrayList<>();
            for (int index = 0; index < publishers; index++) {
                workers.add(start(together, () -> {
                    for (int event = 0; event < 20; event++) {
                        bus.publish("stylesheet", "{}");
                    }
                }));
            }
            final boolean containerFails = round % 2 == 0;
            workers.add(start(together, () -> {
                Thread.sleep(1);
                if (containerFails) {
                    for (final var listener : List.copyOf(async.getListeners())) {
                        listener.onError(new AsyncEvent(async, new IOException("connection reset")));
                    }
                }
            }));
            workers.add(start(together, () -> {
                Thread.sleep(1);
                servlet.closeStreams();
            }));
            for (final Worker worker : workers) {
                worker.join();
            }

            assertNull(violation.get(), "round " + round);
            assertEquals(1, completions.get(), "round " + round);
            assertEquals(0, servlet.openStreams());
            assertEquals(0, bus.subscriberCount());
            final long[] ids = content(response).lines().filter(line -> line.startsWith("id: "))
                .mapToLong(line -> Long.parseLong(line.substring(4))).toArray();
            for (int index = 1; index < ids.length; index++) {
                assertTrue(ids[index] > ids[index - 1], "events must stay in order");
            }
        }
    }

    @Test
    void aFailedWriteCompletesTheRequestWhenTheContainerDoesNotReportIt() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final AtomicBoolean disconnected = new AtomicBoolean();
        final AtomicInteger failedWrites = new AtomicInteger();
        final MockHttpServletRequest request = asyncRequest();
        try {
            servlet.service(request, new MockHttpServletResponse() {
                @Override
                public void flushBuffer() {
                    if (disconnected.get()) {
                        failedWrites.incrementAndGet();
                        throw new IllegalStateException("disconnected");
                    }
                    super.flushBuffer();
                }
            });
            final AtomicInteger completions = countCompletions(request);
            disconnected.set(true);
            bus.publish("reload", "{}");
            bus.publish("reload", "{}");
            await(() -> completions.get() == 1 && servlet.openStreams() == 0, "the request must complete");
            bus.publish("reload", "{}");
            servlet.closeStreams();
            assertEquals(1, completions.get());
            assertEquals(1, failedWrites.get(), "nothing may be written after a failure");
        } finally {
            servlet.destroy();
        }
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void manyBrowsersThatStopReadingHoldNoThreadAndDelayNobody(final Container container, @TempDir final Path temp)
        throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final List<Tab> stalled = new ArrayList<>();
        try (Server server = Server.start(container, servlet, true, temp); HttpClient client = HttpClient.newHttpClient();
            BufferedReader healthy = new BufferedReader(new InputStreamReader(client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.port() + "/__triumph/events")).build(),
                HttpResponse.BodyHandlers.ofInputStream()).body(), StandardCharsets.UTF_8))) {
            awaitLine(healthy, "event: checkpoint");
            for (int index = 0; index < STALLED; index++) {
                stalled.add(Tab.stalled(server.port()));
            }
            await(() -> bus.subscriberCount() == STALLED + 1, "every tab must connect");

            final String padding = "x".repeat(400_000);
            int published = 0;
            while (bus.subscriberCount() > 1) {
                assertTrue(published < 300, "browsers that stopped reading must lose their subscription");
                final String data = "{\"number\":" + published++ + ",\"padding\":\"" + padding + "\"}";
                final long start = System.nanoTime();
                bus.publish("stylesheet", data);
                awaitLine(healthy, "data: " + data);
                assertTrue(System.nanoTime() - start < Duration.ofSeconds(5).toNanos(), "event " + published + " was late");
            }
            assertTrue(published > 32, "a browser may fall behind by a full queue");
            assertEquals(STALLED + 1, servlet.openStreams(), "the container still has to end the exchanges");
            await(() -> busyStreamThreads() == 0, "a stalled browser must not hold a writer");
            for (int index = 0; index < 5; index++) {
                assertEquals("page", client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.port() + "/page")).timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString()).body(), "a stalled browser must not hold a request thread");
            }

            for (final Tab tab : stalled.subList(0, 2)) {
                tab.awaitEndOfResponse();
            }
            await(() -> servlet.openStreams() == STALLED - 1, "a browser that reads again gets the end of its stream");
            stalled.get(2).close();
            await(() -> servlet.openStreams() == STALLED - 2, "a closed connection ends its stream");

            assertTimeoutPreemptively(SHUTDOWN_LIMIT, servlet::closeStreams);
            assertEquals(0, bus.subscriberCount());
            assertEquals(0, servlet.openStreams());
            while (healthy.readLine() != null) {
                // Skips the rest of the last event.
            }
            await(() -> streamThreads().isEmpty(), "no thread may outlive the servlet");
        } finally {
            for (final Tab tab : stalled) {
                tab.close();
            }
        }
    }

    @Test
    void aStalledFirstFlushBlocksNeitherTheRequestThreadNorShutdown() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final Stall stall = new Stall(true);
        final AtomicReference<Thread> writer = new AtomicReference<>();
        final MockHttpServletRequest request = asyncRequest();
        final MockHttpServletResponse response = new MockHttpServletResponse() {
            @Override
            public void flushBuffer() {
                writer.set(Thread.currentThread());
                stall.enter();
            }
        };
        final AtomicReference<Thread> requestThread = new AtomicReference<>();

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            requestThread.set(Thread.currentThread());
            servlet.service(request, response);
        });
        final AtomicInteger completions = countCompletions(request);
        assertTrue(stall.entered.await(10, TimeUnit.SECONDS));
        assertTrue(writer.get() != requestThread.get(), "the request thread must not write");
        assertEquals(1, bus.subscriberCount());

        assertTimeoutPreemptively(SHUTDOWN_LIMIT, servlet::closeStreams);
        assertEquals(0, bus.subscriberCount());
        assertEquals(0, servlet.openStreams());
        await(() -> completions.get() == 1, "the interrupted stream must complete");
        assertEquals("retry: 1000\n\n", content(response), "nothing may follow the interrupted flush");
        await(() -> streamThreads().isEmpty(), "no thread may outlive the servlet");
    }

    @Test
    void withoutAWriteListenerStalledBrowsersStillDelayOnlyThemselves() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final Stall stall = new Stall(true);
        final List<AtomicInteger> completions = new ArrayList<>();
        try {
            for (int index = 0; index < STALLED; index++) {
                final MockHttpServletRequest request = asyncRequest();
                servlet.service(request, new MockHttpServletResponse() {
                    @Override
                    public void flushBuffer() {
                        stall.enter();
                    }
                });
                completions.add(countCompletions(request));
            }
            await(() -> stall.waiting.get() == STALLED, "every stalled browser must be stuck in its own write");
            final MockHttpServletResponse healthy = new MockHttpServletResponse();
            servlet.service(asyncRequest(), healthy);
            for (int index = 0; index < 50; index++) {
                final String data = "{\"number\":" + index + "}";
                final long start = System.nanoTime();
                bus.publish("stylesheet", data);
                await(() -> content(healthy).contains(data), "a healthy browser must get every event");
                assertTrue(System.nanoTime() - start < Duration.ofSeconds(5).toNanos(), "event " + index + " was late");
            }
        } finally {
            assertTimeoutPreemptively(SHUTDOWN_LIMIT, servlet::closeStreams);
        }
        assertEquals(0, bus.subscriberCount());
        await(() -> completions.stream().allMatch(count -> count.get() == 1), "every stream must complete once");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shutdownIsBoundedWhateverWritesAndCompletionCallbacksDo(final boolean destroy) throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, FAST_HEARTBEAT);
        final Stall write = new Stall(false);
        final Stall callback = new Stall(false);
        final List<AtomicInteger> stalledWrites = new ArrayList<>();
        final AtomicInteger writesAfterRelease = new AtomicInteger();
        for (int index = 0; index < 3; index++) {
            final MockHttpServletRequest request = asyncRequest();
            servlet.service(request, new MockHttpServletResponse() {
                @Override
                public void flushBuffer() {
                    if (write.release.getCount() == 0) {
                        writesAfterRelease.incrementAndGet();
                    }
                    write.enter();
                }
            });
            stalledWrites.add(countCompletions(request));
        }
        for (int index = 0; index < 3; index++) {
            final MockHttpServletRequest request = asyncRequest();
            servlet.service(request, new MockHttpServletResponse());
            request.getAsyncContext().addListener(new Completion(callback::enter));
        }
        final MockHttpServletRequest healthyRequest = asyncRequest();
        servlet.service(healthyRequest, new MockHttpServletResponse());
        final AtomicInteger healthy = countCompletions(healthyRequest);
        await(() -> write.waiting.get() == 3, "the writes must be stuck");
        try {
            final long start = System.nanoTime();
            assertTimeoutPreemptively(SHUTDOWN_LIMIT, destroy ? servlet::destroy : servlet::closeStreams);
            assertEquals(3, callback.waiting.get(), "the callbacks must be stuck at the same time");
            assertEquals(0, bus.subscriberCount());
            assertEquals(0, servlet.openStreams());
            assertEquals(1, healthy.get(), "others must not wait for the stuck ones");
            servlet.destroy();
            assertTrue(System.nanoTime() - start < SHUTDOWN_LIMIT.toNanos(), "a second call gets no additional time");
            stalledWrites.forEach(count -> assertEquals(0, count.get(), "a request can't complete during a write"));
        } finally {
            write.release.countDown();
            callback.release.countDown();
        }
        await(() -> stalledWrites.stream().allMatch(count -> count.get() == 1), "a late write must end its stream");
        await(() -> streamThreads().isEmpty(), "no thread may stay after the stuck calls return");
        assertEquals(0, writesAfterRelease.get(), "an ended stream must not write again");
    }

    @Test
    void shutdownDoesNotRunBlockingCompletionInlineWhenThreadCreationFails() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final OutOfMemoryError noThread = new OutOfMemoryError("unable to create native thread");
        final AtomicBoolean failThreads = new AtomicBoolean();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT, task -> {
            if (failThreads.get()) {
                throw noThread;
            }
            final Thread thread = new Thread(task, "triumph-browser-events-test");
            thread.setDaemon(true);
            return thread;
        });
        final Stall callback = new Stall(false);
        final ContainerResponse response = new ContainerResponse(true);
        final MockHttpServletRequest request = asyncRequest();
        servlet.service(request, response);
        request.getAsyncContext().addListener(new Completion(callback::enter));
        response.start();
        await(() -> content(response).contains("event: checkpoint"), "the stream must start");
        failThreads.set(true);
        try {
            final OutOfMemoryError thrown = assertTimeoutPreemptively(SHUTDOWN_LIMIT,
                () -> assertThrows(OutOfMemoryError.class, servlet::closeStreams));
            assertSame(noThread, thrown);
            assertEquals(0, callback.waiting.get(), "completion must not run inline on the shutdown caller");
            assertEquals(0, bus.subscriberCount());
            assertEquals(0, servlet.openStreams());
        } finally {
            callback.release.countDown();
            failThreads.set(false);
            servlet.destroy();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aFatalErrorEndsTheStreamAndIsReported(final boolean listener, final boolean wrapped) throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, FAST_HEARTBEAT);
        final InternalError fatal = new InternalError("injected");
        final UnsupportedOperationException cleanup = new UnsupportedOperationException("completion callback");
        final AtomicReference<Throwable> reported = new AtomicReference<>();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        final ContainerResponse response = new ContainerResponse(listener);
        final MockHttpServletRequest request = asyncRequest();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> reported.set(failure));
        try {
            servlet.service(request, response);
            response.start();
            await(() -> content(response).contains("event: checkpoint"), "the stream must start");
            final AtomicInteger completions = countCompletions(request);
            request.getAsyncContext().addListener(new Completion(() -> {
                throw cleanup;
            }));
            response.beforeOperation = () -> {
                if (wrapped) {
                    throw new IllegalStateException("wrapper", new IOException(fatal));
                }
                throw fatal;
            };
            bus.publish("reload", "{}");

            await(() -> reported.get() != null, "the error must reach the thread's handler");
            assertSame(fatal, reported.get());
            assertEquals(List.of(cleanup), List.of(fatal.getSuppressed()));
            assertEquals(1, completions.get());
            assertEquals(0, bus.subscriberCount());
            assertEquals(0, servlet.openStreams());
            final int operations = response.operations.get();
            bus.publish("reload", "{}");
            Thread.sleep(3 * FAST_HEARTBEAT.toMillis());
            assertEquals(operations, response.operations.get(), "the heartbeat must be canceled");
        } finally {
            servlet.destroy();
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test
    void aFatalErrorOnTheContainerThreadReachesTheContainer() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final InternalError fatal = new InternalError("injected");
        final ContainerResponse response = new ContainerResponse(true);
        final MockHttpServletRequest request = asyncRequest();
        try {
            servlet.service(request, response);
            final AtomicInteger completions = countCompletions(request);
            response.beforeOperation = () -> {
                throw fatal;
            };
            assertSame(fatal, assertThrows(InternalError.class, response::start));
            assertEquals(1, completions.get());
            assertEquals(0, bus.subscriberCount());
            assertEquals(0, servlet.openStreams());
        } finally {
            servlet.destroy();
        }
    }

    /** The operations of the first part are write and flush, and flushBuffer without a write listener. */
    @ParameterizedTest
    @CsvSource({"true,1,false", "true,2,false", "true,2,true", "false,1,false", "false,2,false", "false,3,false",
        "false,3,true"})
    void aCallbackDuringAWriteAllowsNoFurtherWrite(final boolean listener, final int operation,
        final boolean containerCompletes) throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final ContainerResponse response = new ContainerResponse(listener);
        final MockHttpServletRequest request = asyncRequest();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger operationsAtCompletion = new AtomicInteger(-1);
        final AtomicBoolean inOperation = new AtomicBoolean();
        final AtomicBoolean completedInOperation = new AtomicBoolean();
        final CountDownLatch prepared = new CountDownLatch(1);
        response.beforeOperation = () -> {
            assertTrue(awaitUninterruptibly(prepared));
            if (response.operations.get() != operation) {
                return;
            }
            inOperation.set(true);
            final MockAsyncContext async = (MockAsyncContext) request.getAsyncContext();
            if (containerCompletes) {
                async.complete();
            } else {
                for (final AsyncListener callback : List.copyOf(async.getListeners())) {
                    try {
                        callback.onError(new AsyncEvent(async, new IOException("connection reset")));
                    } catch (final IOException impossible) {
                        throw new IllegalStateException(impossible);
                    }
                }
            }
            inOperation.set(false);
        };
        try {
            servlet.service(request, response);
            request.getAsyncContext().addListener(new Completion(() -> {
                completions.incrementAndGet();
                operationsAtCompletion.set(response.operations.get());
                completedInOperation.set(inOperation.get());
            }));
            prepared.countDown();
            response.start();
            await(() -> completions.get() == 1 && servlet.openStreams() == 0, "the stream must end");
            bus.publish("reload", "{}");
            servlet.closeStreams();

            assertEquals(1, completions.get());
            assertEquals(operation, operationsAtCompletion.get());
            assertEquals(operation, response.operations.get(), "nothing may be written or flushed after the callback");
            assertEquals(containerCompletes, completedInOperation.get(), "the servlet completes only after the write");
            assertEquals(0, bus.subscriberCount());
        } finally {
            servlet.destroy();
        }
    }

    @Test
    void anUnwritableStreamWaitsForTheContainerAndIsEvictedWhenItsQueueOverflows() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final ContainerResponse response = new ContainerResponse(true);
        final MockHttpServletRequest request = asyncRequest();
        try {
            servlet.service(request, response);
            assertEquals(0, response.operations.get(), "only the container may start the first write");
            final AtomicInteger completions = countCompletions(request);
            response.start();
            assertTrue(content(response).contains("event: checkpoint"), content(response));

            response.ready = false;
            bus.publish("stylesheet", "{\"queued\":1}");
            bus.publish("stylesheet", "{\"queued\":2}");
            await(() -> response.unready.get() == 1 && busyStreamThreads() == 0, "the writer must give up");
            response.ready = true;
            response.start();
            assertTrue(content(response).contains("{\"queued\":1}") && content(response).contains("{\"queued\":2}"));

            response.ready = false;
            final int operations = response.operations.get();
            await(() -> {
                bus.publish("stylesheet", "{}");
                return bus.subscriberCount() == 0;
            }, "an overflow must end the subscription");
            assertEquals(0, completions.get(), "completing now could block a container thread on the unsent data");
            assertEquals(operations, response.operations.get());
            response.ready = true;
            response.start();
            assertEquals(1, completions.get());
            assertEquals(0, servlet.openStreams());
            assertEquals(operations, response.operations.get());
            assertNull(response.violation.get());
        } finally {
            servlet.destroy();
        }
    }

    @Test
    void aFilterThatIgnoresTheWriteListenerDoesNotSilenceTheStream() throws Exception {
        final BrowserEventBus bus = new BrowserEventBus();
        final BrowserEventsServlet servlet = new BrowserEventsServlet(bus, CONFIG, NO_HEARTBEAT);
        final ContainerResponse response = new ContainerResponse(true);
        try {
            servlet.service(asyncRequest(), response);
            // The test never calls the listener.
            await(() -> content(response).contains("event: checkpoint"), "the stream must start on its own");
            bus.publish("reload", "{\"later\":true}");
            await(() -> content(response).contains("{\"later\":true}"), "later events must arrive too");
        } finally {
            servlet.destroy();
        }
    }

    @Test
    void aFailedWorkerFailsTheTest() {
        final IllegalStateException failure = new IllegalStateException("worker");
        final Worker worker = start(new CyclicBarrier(1), () -> {
            throw failure;
        });
        assertSame(failure, assertThrows(AssertionError.class, worker::join).getCause());
    }

    /** Blocks callers until the test releases them, or until an interrupt if they respond to it. */
    private static final class Stall {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger waiting = new AtomicInteger();
        private final boolean interruptible;

        Stall(final boolean interruptible) {
            this.interruptible = interruptible;
        }

        void enter() {
            waiting.incrementAndGet();
            entered.countDown();
            while (true) {
                try {
                    release.await();
                    return;
                } catch (final InterruptedException interrupted) {
                    if (interruptible) {
                        throw new IllegalStateException("interrupted", interrupted);
                    }
                }
            }
        }
    }

    private static boolean awaitUninterruptibly(final CountDownLatch latch) {
        try {
            return latch.await(10, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    /** Counts every write and flush. With a write listener, the test plays the container that calls it. */
    private static final class ContainerResponse extends MockHttpServletResponse {
        private final boolean supportsListener;
        private final AtomicInteger operations = new AtomicInteger();
        private final AtomicInteger unready = new AtomicInteger();
        private final AtomicReference<String> violation = new AtomicReference<>();
        private volatile Runnable beforeOperation = () -> { };
        private volatile boolean ready = true;
        private volatile WriteListener listener;

        ContainerResponse(final boolean supportsListener) {
            this.supportsListener = supportsListener;
        }

        /** Does nothing without a write listener. */
        void start() throws IOException {
            if (supportsListener) {
                assertNotNull(listener);
                listener.onWritePossible();
            }
        }

        private void operation() {
            if (!ready) {
                violation.set("write or flush while the connection accepts no data");
            }
            operations.incrementAndGet();
            beforeOperation.run();
        }

        @Override
        public void flushBuffer() {
            operation();
            super.flushBuffer();
        }

        @Override
        public ServletOutputStream getOutputStream() {
            final ServletOutputStream target = super.getOutputStream();
            return new ServletOutputStream() {
                @Override
                public void write(final int value) throws IOException {
                    write(new byte[] {(byte) value}, 0, 1);
                }

                @Override
                public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                    operation();
                    target.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    operation();
                    target.flush();
                }

                @Override
                public boolean isReady() {
                    if (!ready) {
                        unready.incrementAndGet();
                    }
                    return ready;
                }

                @Override
                public void setWriteListener(final WriteListener writeListener) {
                    if (!supportsListener) {
                        throw new UnsupportedOperationException();
                    }
                    listener = writeListener;
                }
            };
        }
    }

    /** Writers that are inside the servlet right now, rather than waiting in their pool. */
    private static long busyStreamThreads() {
        return Thread.getAllStackTraces().entrySet().stream()
            .filter(entry -> entry.getKey().getName().startsWith("triumph-browser-events-"))
            .filter(entry -> List.of(entry.getValue()).stream()
                .anyMatch(frame -> frame.getClassName().startsWith(BrowserEventsServlet.class.getName())))
            .count();
    }

    private static MockHttpServletRequest asyncRequest() {
        final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/__triumph/events");
        request.setAsyncSupported(true);
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Host", "localhost");
        return request;
    }

    private static AtomicInteger countCompletions(final MockHttpServletRequest request) {
        final AtomicInteger completions = new AtomicInteger();
        request.getAsyncContext().addListener(new Completion(completions::incrementAndGet));
        return completions;
    }

    private record Completion(Runnable action) implements jakarta.servlet.AsyncListener {
        @Override
        public void onComplete(final AsyncEvent event) {
            action.run();
        }

        @Override
        public void onTimeout(final AsyncEvent event) {
        }

        @Override
        public void onError(final AsyncEvent event) {
        }

        @Override
        public void onStartAsync(final AsyncEvent event) {
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    /** A test thread whose failure fails the test. */
    private record Worker(FutureTask<Void> task) {
        void join() throws Exception {
            try {
                task.get(20, TimeUnit.SECONDS);
            } catch (final ExecutionException failure) {
                throw new AssertionError("A worker thread failed", failure.getCause());
            }
        }
    }

    private static Worker start(final CyclicBarrier together, final Action action) {
        final FutureTask<Void> task = new FutureTask<>(() -> {
            together.await(20, TimeUnit.SECONDS);
            action.run();
            return null;
        });
        final Thread thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return new Worker(task);
    }

    private static String content(final MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static List<String> streamThreads() {
        return Thread.getAllStackTraces().keySet().stream().map(Thread::getName)
            .filter(name -> name.startsWith("triumph-browser-")).toList();
    }

    private static void await(final BooleanSupplier condition, final String message) throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
        }
    }

    private static void awaitLine(final BufferedReader reader, final String expected) throws IOException {
        for (String line = reader.readLine(); line != null; line = reader.readLine()) {
            if (line.equals(expected)) {
                return;
            }
        }
        throw new AssertionError("The stream ended before: " + expected);
    }

    /** A browser tab that listens for events over its own connection. */
    private static final class Tab implements AutoCloseable {
        private final Socket socket;
        private final BufferedReader reader;

        Tab(final int port) throws IOException {
            this(port, new Socket());
        }

        private Tab(final int port, final Socket socket) throws IOException {
            this.socket = socket;
            socket.connect(new InetSocketAddress("127.0.0.1", port));
            socket.setSoTimeout(15_000);
            socket.getOutputStream().write(("GET /__triumph/events HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        }

        /** A tab that never reads. Its small buffer makes the server notice that soon. */
        static Tab stalled(final int port) throws IOException {
            final Socket socket = new Socket();
            socket.setReceiveBufferSize(4096);
            return new Tab(port, socket);
        }

        void await(final String expected) throws IOException {
            awaitLine(reader, expected);
        }

        /** Reads up to the last chunk, the end of an empty response, or the end of the connection. */
        void awaitEndOfResponse() throws IOException {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.equals("0") || line.equalsIgnoreCase("Content-Length: 0")) {
                    return;
                }
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** A server whose request threads would run out if every open tab occupied one. */
    private record Server(int port, Action stop, AtomicBoolean closed) implements AutoCloseable {
        static Server start(final Container container, final BrowserEventsServlet events, final boolean async,
            final Path temp) throws Exception {
            final HttpServlet page = new HttpServlet() {
                private static final long serialVersionUID = 1L;

                @Override
                protected void doGet(final HttpServletRequest request, final HttpServletResponse response)
                    throws IOException {
                    response.getWriter().write("page");
                }
            };
            return container == Container.TOMCAT ? tomcat(events, page, async, temp) : jetty(events, page, async);
        }

        private static Server tomcat(final BrowserEventsServlet events, final HttpServlet page, final boolean async,
            final Path temp) throws Exception {
            final var tomcat = new org.apache.catalina.startup.Tomcat();
            tomcat.setBaseDir(temp.toString());
            tomcat.setPort(0);
            tomcat.getConnector().setProperty("address", "127.0.0.1");
            tomcat.getConnector().setProperty("maxThreads", "2");
            tomcat.getConnector().setProperty("minSpareThreads", "1");
            final var context = tomcat.addContext("", temp.toString());
            org.apache.catalina.startup.Tomcat.addServlet(context, "events", events).setAsyncSupported(async);
            context.addServletMapping("/__triumph/*", "events");
            org.apache.catalina.startup.Tomcat.addServlet(context, "page", page);
            context.addServletMapping("/page", "page");
            tomcat.start();
            return new Server(tomcat.getConnector().getLocalPort(), () -> {
                tomcat.stop();
                tomcat.destroy();
            }, new AtomicBoolean());
        }

        private static Server jetty(final BrowserEventsServlet events, final HttpServlet page, final boolean async)
            throws Exception {
            // One thread accepts, one selects, and two serve requests.
            final var server = new org.eclipse.jetty.server.Server(
                new org.eclipse.jetty.util.thread.QueuedThreadPool(4, 4));
            final var connector = new org.eclipse.jetty.server.ServerConnector(server, 1, 1);
            connector.setHost("127.0.0.1");
            connector.setPort(0);
            server.addConnector(connector);
            final var context = new org.eclipse.jetty.ee11.servlet.ServletContextHandler();
            context.setContextPath("/");
            final var holder = new org.eclipse.jetty.ee11.servlet.ServletHolder(events);
            holder.setAsyncSupported(async);
            context.addServlet(holder, "/__triumph/*");
            context.addServlet(new org.eclipse.jetty.ee11.servlet.ServletHolder(page), "/page");
            server.setHandler(context);
            server.start();
            return new Server(connector.getLocalPort(), () -> {
                server.stop();
                server.destroy();
            }, new AtomicBoolean());
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    stop.run();
                } catch (final Exception failure) {
                    throw new IllegalStateException("The server did not stop", failure);
                }
            }
        }
    }
}
