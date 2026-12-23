package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;
import com.triumphinteractive.reload.spring.exitfixture.ExitingApplication;
import com.triumphinteractive.reload.spring.reactivefixture.ReactiveApplication;
import com.triumphinteractive.reload.spring.restartfixture.RestartApplication;
import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.web.server.reactive.context.AnnotationConfigReactiveWebServerApplicationContext;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class SpringApplicationRestartTest {
    private static final List<String> PROPERTIES = List.of("triumph.reload.attach", "triumph.reload.source-roots",
        "triumph.reload.output-directory", "triumph.reload.resource-output-directory",
        "triumph.reload.application-main-class", SpringReloadAttacher.LAZY_INITIALIZATION);

    @TempDir
    private Path directory;
    private Path configuration;
    private ReloadEngine engine;
    private String[] startArguments;

    @BeforeEach
    void reset() throws Exception {
        SpringReloadAttacher.resetForTests();
        PROPERTIES.forEach(System::clearProperty);
        RestartEvents.reset();
        configuration = directory.resolve("src/main/resources/application.properties");
        Files.createDirectories(configuration.getParent());
        Files.createDirectories(directory.resolve("build/resources/main"));
        // The replacement must run new classes, so its loader gets a copy that the test loader does not use.
        final Path classes = Path.of(RestartApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final Path fixture = classes.relativize(classes.resolve(
            RestartApplication.class.getPackageName().replace('.', '/')));
        final Path target = directory.resolve("build/classes/java/main").resolve(fixture.toString());
        Files.createDirectories(target);
        try (Stream<Path> files = Files.list(classes.resolve(fixture))) {
            for (final Path file : files.toList()) {
                Files.copy(file, target.resolve(file.getFileName().toString()));
            }
        }
    }

    @AfterEach
    void close() {
        if (engine != null) {
            engine.close();
        }
        RestartEvents.READY.forEach(ConfigurableApplicationContext::close);
        RestartEvents.MAIN_THREADS.stream().filter(thread -> thread != Thread.currentThread())
            .forEach(Thread::interrupt);
        SpringReloadAttacher.resetForTests();
        PROPERTIES.forEach(System::clearProperty);
    }

    @Test
    void rebuildStartsEverythingThatSpringApplicationStarts() throws Exception {
        start();
        assertTrue(save("two").applied());

        assertEquals(2, RestartEvents.READY.size());
        final ConfigurableApplicationContext first = RestartEvents.READY.getFirst();
        final ConfigurableApplicationContext second = RestartEvents.READY.getLast();
        assertFalse(first.isActive());
        assertTrue(second.isActive());
        assertInstanceOf(ReloadClassLoader.class, second.getClassLoader());
        assertNotSame(RestartApplication.class, second.getBean("restartApplication").getClass());
        assertTrue(RestartEvents.happened("eager:two"), RestartEvents.EVENTS::toString);
        assertTrue(RestartEvents.happened("not-lazy:two"));
        assertTrue(RestartEvents.happened("arguments:two:[value]"), RestartEvents.EVENTS::toString);
        // Needs the extra source, the initializer, and the default property that main configures.
        assertTrue(RestartEvents.happened("runner:two:present"), RestartEvents.EVENTS::toString);
        awaitTicks("two");

        assertTrue(save("three").applied(), "the replacement can be replaced again");
        awaitTicks("three");
        assertFalse(second.isActive());
        assertTrue(SpringReloadAttacher.attachIfConfigured(
            RestartEvents.READY.getLast(), new String[0], () -> { }).isEmpty(), "attached only once");
    }

    @Test
    void lazyModeIsOptInAndHonorsExplicitModes() throws Exception {
        System.setProperty(SpringReloadAttacher.LAZY_INITIALIZATION, "true");
        start();
        assertTrue(save("two").applied());

        assertFalse(RestartEvents.happened("eager:two"), "an ordinary bean waits for its first use");
        assertTrue(RestartEvents.happened("not-lazy:two"), "@Lazy(false) must be honored");
        awaitTicks("two");
    }

    @Test
    void brokenBeanFailsTheRebuildAndThePreviousApplicationStartsAgain() throws Exception {
        start();
        final ReloadOutcome outcome = save("broken");

        assertFalse(outcome.applied());
        assertTrue(outcome.detail().contains("the greeting is broken"), outcome::detail);
        RestartEvents.EVENTS.clear();
        awaitTicks("one");
        assertTrue(RestartEvents.READY.getLast().isActive());
        assertTrue(save("two").applied(), "the next save must still work");
        awaitTicks("two");
    }

    @Test
    void stackOverflowInARunnerIsReportedAndRecovered() throws Exception {
        start();
        final ReloadOutcome outcome = save("overflow");

        assertFalse(outcome.applied());
        assertTrue(outcome.detail().contains("StackOverflowError"), outcome::detail);
        RestartEvents.EVENTS.clear();
        awaitTicks("one");
    }

    @Test
    void stackOverflowStaysFatalWhenTheFailedContextCannotBeClosed() {
        try (AnnotationConfigApplicationContext current = new AnnotationConfigApplicationContext()) {
            current.refresh();
            final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> new ContextRebuilder()
                .replace(new ContextRebuilder.RebuildRequest(
                    current, restart(OverflowsAndCannotClose.class), List.of(), false)));
            assertEquals("startup", thrown.getMessage());
            assertEquals(List.of("close"), Stream.of(thrown.getSuppressed()).map(Throwable::getMessage).toList());
        }
    }

    @Test
    void stackOverflowWhileClosingTheCurrentContextStaysFatal() {
        final StackOverflowError overflow = new StackOverflowError("closing");
        final ConfigurableApplicationContext current = new AnnotationConfigApplicationContext() {
            @Override
            public void close() {
                throw overflow;
            }
        };
        assertSame(overflow, assertThrows(StackOverflowError.class, () -> new ContextRebuilder().replace(
            new ContextRebuilder.RebuildRequest(current, restart(RunsAnotherInside.class), List.of(), false))));
    }

    @Test
    void aResourceRootThatIsCreatedWhileTheApplicationRunsIsPickedUp() throws Exception {
        start();
        engine.close();
        SpringReloadAttacher.resetForTests();
        Files.delete(configuration);
        Files.delete(configuration.getParent());
        engine = ReactiveRestartProbe.attach(RestartEvents.READY.getFirst(), directory,
            RestartApplication.class.getName(), startArguments);

        Files.createDirectories(configuration.getParent());
        Files.writeString(configuration, "greeting=two\n");
        await(() -> RestartEvents.happened("runner:two:present"), "the new resource root was not watched");
    }

    @Test
    void failureBeforeTheContextExistsLeavesTheRunningApplicationAlone() throws Exception {
        start();
        final ReloadOutcome outcome = saveText(
            "greeting=two\nspring.config.import=file:./does-not-exist.properties\n");

        assertFalse(outcome.applied());
        assertEquals(1, RestartEvents.READY.size(), "nothing had to be recovered");
        assertTrue(RestartEvents.READY.getFirst().isActive());
    }

    @Test
    void aMainMethodThatBlocksIsStoppedWhenItsApplicationIsReplaced() throws Exception {
        start("--block");
        assertTrue(save("two").applied());
        final Thread replacementMain = RestartEvents.MAIN_THREADS.getLast();
        assertTrue(replacementMain.isAlive());

        assertTrue(save("three").applied());
        replacementMain.join(Duration.ofSeconds(20));
        assertFalse(replacementMain.isAlive(), "the replaced application must not stay reachable");
        assertTrue(RestartEvents.MAIN_THREADS.getFirst().isAlive(), "the original main thread is not ours");
    }

    @Test
    void servletApplicationKeepsItsPort() throws Exception {
        final int port = freePort();
        start("--spring.main.web-application-type=servlet", "--server.port=" + port);
        assertTrue(get(port) > 0);
        assertTrue(save("two").applied());

        assertInstanceOf(
            AnnotationConfigServletWebServerApplicationContext.class, RestartEvents.READY.getLast());
        assertTrue(get(port) > 0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reactiveApplicationRebuildsWithAndWithoutTheServletApi(final boolean servletApi) throws Exception {
        final List<String> classPath = new ArrayList<>(List.of(location(ReactiveApplication.class)));
        classPath.addAll(List.of(System.getProperty("triumph.test.reactiveClasspath").split(File.pathSeparator)));
        assertTrue(classPath.stream().noneMatch(entry -> entry.contains("servlet")), classPath::toString);
        if (servletApi) {
            classPath.add(location(jakarta.servlet.Servlet.class));
        }
        final Path project = directory.resolve("reactive");
        final Path source = project.resolve(ReactiveApplication.SOURCE_FILE);
        final Path classes = Files.createDirectories(project.resolve("build/classes/java/main"));
        Files.createDirectories(source.getParent());
        Files.writeString(source, ReactiveApplication.source("one", ""));
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp",
            String.join(File.pathSeparator, classPath), "-d", classes.toString(), source.toString()));
        classPath.addFirst(classes.toString());

        final List<String> output = new ArrayList<>();
        assertEquals(0, fork(output, String.join(File.pathSeparator, classPath), ReactiveApplication.Probe.class,
            project.toString(), String.valueOf(freePort())), output::toString);
        for (final String expected : List.of(
            "PROBE type=AnnotationConfigReactiveWebServerApplicationContext",
            "PROBE before=one",
            "PROBE applied=true CONTEXT_REBUILD",
            "PROBE after=two",
            "PROBE contexts=2 previousActive=false replacementActive=true",
            "PROBE replacementType=AnnotationConfigReactiveWebServerApplicationContext",
            "PROBE replacementLoader=ReloadClassLoader",
            "PROBE classLoaderMatches=true",
            "PROBE sameClass=false",
            "PROBE addedField=int")) {
            assertTrue(output.stream().anyMatch(line -> line.startsWith(expected)), () -> expected + " in " + output);
        }
    }

    /** Runs a probe to its end and returns the exit code. */
    private int fork(final List<String> output, final String classPath, final Class<?> probe, final String... arguments)
        throws Exception {
        final Path log = directory.resolve("probe.log");
        final List<String> command = new ArrayList<>(List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classPath, probe.getName()));
        command.addAll(List.of(arguments));
        final Process process = new ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), () -> "The JVM did not exit: " + read(log));
            output.addAll(read(log).lines().toList());
            return process.exitValue();
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"before-boot", "while-starting"})
    void aReplacementThatExitsEndsTheJvm(final String when) throws Exception {
        final List<String> output = new ArrayList<>();
        final long before = System.nanoTime();
        assertEquals(3, fork(output, System.getProperty("triumph.testClasspath"), ExitingApplication.Probe.class,
            directory.resolve("exiting").toString(), when), output::toString);
        assertTrue(output.contains("PROBE exiting"), output::toString);
        assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(60), output::toString);
    }

    @Test
    void beansAreDestroyedWithTheClassLoaderOfTheirApplication() throws Exception {
        start();
        assertTrue(save("two").applied());
        assertTrue(save("three").applied());

        final List<ClassLoader> destroyedWith = List.copyOf(RestartEvents.DESTROYED_WITH);
        assertEquals(2, destroyedWith.size(), destroyedWith::toString);
        assertSame(RestartApplication.class.getClassLoader(), destroyedWith.getFirst());
        assertInstanceOf(ReloadClassLoader.class, destroyedWith.getLast());
        assertSame(RestartEvents.READY.get(1).getClassLoader(), destroyedWith.getLast());
    }

    @ParameterizedTest
    @ValueSource(strings = {"early", "joined", "late", "foreign-loader"})
    void anApplicationThatStartsOnAnotherThreadIsRejectedBeforeItHasAContext(final String how) throws Exception {
        start("--async=" + how);
        assertEquals(1, RestartEvents.CONTEXTS.size());
        for (int attempt = 1; attempt <= 2; attempt++) {
            final int rejections = attempt;
            final ReloadOutcome outcome = save("two" + attempt);

            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("restart the JVM to apply this change"), outcome::detail);
            await(() -> RestartEvents.EVENTS.stream().filter(event -> event.startsWith("rejected:")).count()
                >= rejections, "the application on the other thread was not stopped");
            assertEquals(1, RestartEvents.CONTEXTS.size(), "nothing may start that nobody closes");
            assertEquals(1, RestartEvents.READY.size());
            assertTrue(RestartEvents.READY.getFirst().isActive(), "the running application stays up");
        }
    }

    @Test
    void anApplicationThatAFailedRecoveryLeftBehindIsRejected() throws Exception {
        StartsAfterMain.starter = null;
        StartsAfterMain.stoppedBy = null;
        StartsAfterMain.context = null;
        // A recovery of the first application uses its class loader, which nothing closes.
        final SpringApplicationRestart.Attempt attempt = new SpringApplicationRestart(StartsAfterMain.class.getName(),
            new String[] {"--spring.main.banner-mode=off"}, StartsAfterMain.class::getClassLoader,
            new RestartLifecycle()).start(context -> { });
        assertTrue(attempt.failure().getMessage().contains("restart the JVM to apply this change"),
            attempt.failure()::getMessage);

        StartsAfterMain.release.countDown();
        StartsAfterMain.starter.join(Duration.ofSeconds(30));
        assertInstanceOf(RestartCancelledException.class, StartsAfterMain.stoppedBy);
        assertNull(StartsAfterMain.context);
    }

    @Test
    void aFurtherApplicationOnAnotherThreadIsClosedWithTheFailedOne() throws Exception {
        StartsAnotherElsewhere.other = null;
        final SpringApplicationRestart restart = new SpringApplicationRestart(StartsAnotherElsewhere.class.getName(),
            new String[] {"--spring.main.banner-mode=off"}, SpringApplicationRestartTest::separateLoader,
            new RestartLifecycle());
        final SpringApplicationRestart.Attempt attempt = restart.start(context -> { });
        assertEquals("not today", attempt.failure().getMessage());
        assertFalse(StartsAnotherElsewhere.other.isActive());
    }

    @Test
    void aStartThatTakesTooLongIsCancelledAndNeverGetsAContext() throws Exception {
        final Gate gate = Gate.reset();
        final List<ConfigurableApplicationContext> prepared = new ArrayList<>();
        final RestartLifecycle lifecycle = new RestartLifecycle(Duration.ofSeconds(1), Duration.ofMillis(200));
        final SpringApplicationRestart.Attempt attempt = new SpringApplicationRestart(BlocksBeforeBoot.class.getName(),
            new String[0], SpringApplicationRestartTest::separateLoader, lifecycle).start(prepared::add);
        try {
            assertNull(attempt.context());
            assertTrue(attempt.failure().getMessage().contains("was not ready within 1 s"),
                attempt.failure()::getMessage);
            assertTrue(attempt.failure().getMessage().contains(RestartLifecycle.STARTUP_TIMEOUT),
                attempt.failure()::getMessage);
        } finally {
            gate.release.countDown();
        }
        gate.main.join(Duration.ofSeconds(30));
        assertFalse(gate.main.isAlive());
        assertInstanceOf(RestartCancelledException.class, gate.stoppedBy.get());
        assertEquals(List.of(), prepared, "the current context must stay open");
        assertNull(gate.context.get());
    }

    @Test
    void aContextThatIsReadyAfterTheTimeoutIsClosed() throws Exception {
        final Gate gate = Gate.reset();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>();
        final ReloadClassLoader loader = separateLoader();
        final AnnotationConfigApplicationContext current = new AnnotationConfigApplicationContext();
        current.refresh();
        final ContextRebuilder.ReplacementAttempt attempt = new ContextRebuilder().replace(
            new ContextRebuilder.RebuildRequest(current, new SpringApplicationRestart(
                BlocksWhileRefreshing.class.getName(), new String[0], () -> loader,
                new RestartLifecycle(Duration.ofSeconds(3), Duration.ofMillis(200))), List.of(), false,
                published::set));
        try {
            assertFalse(attempt.result().success());
            assertTrue(attempt.result().failureReason().contains("was not ready within 3 s"),
                attempt.result()::failureReason);
            assertTrue(attempt.recoveryRequired(), "the current context was closed for the replacement");
        } finally {
            gate.release.countDown();
        }
        gate.main.join(Duration.ofSeconds(30));
        assertFalse(gate.main.isAlive());
        assertFalse(gate.context.get().isActive(), "nobody else closes a context that comes too late");
        // The thread that waited for the end of the refresh holds the loader until it is done, possibly after main.
        awaitClosed(loader);
        assertNull(published.get());
    }

    /** The application holds its port while application code that ignores interrupts blocks its main thread. */
    @ParameterizedTest
    @ValueSource(strings = {"runner", "started", "refreshed", "late-refreshed"})
    void aRefreshedContextIsReleasedWhileItsOwnThreadStillBlocks(final String where) throws Exception {
        final Gate gate = Gate.reset();
        final int port = freePort();
        final String[] arguments = {"--spring.main.banner-mode=off", "--server.port=" + port, "--gate=" + where};
        final String[] recoveryArguments = {"--spring.main.banner-mode=off", "--server.port=" + port, "--gate=none"};
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>();
        final ReloadClassLoader loader = separateLoader();
        final AnnotationConfigApplicationContext current = new AnnotationConfigApplicationContext();
        current.refresh();
        final RestartLifecycle lifecycle = new RestartLifecycle(Duration.ofSeconds(60), Duration.ofMillis(200));
        final ContextRebuilder rebuilder = new ContextRebuilder();
        final ContextRebuilder.RebuildRequest request = new ContextRebuilder.RebuildRequest(current,
            new SpringApplicationRestart(BlocksWithAPort.class.getName(), arguments, () -> loader, lifecycle),
            new SpringApplicationRestart(BlocksWithAPort.class.getName(), recoveryArguments,
                SpringApplicationRestartTest::separateLoader,
                new RestartLifecycle(Duration.ofSeconds(60), Duration.ofSeconds(10))),
            List.of(), false, published::set);
        final FutureTask<ContextRebuilder.ReplacementAttempt> replacing =
            new FutureTask<>(() -> rebuilder.replace(request));
        Thread.ofPlatform().daemon(true).start(replacing);
        try {
            assertTrue(gate.entered.await(50, TimeUnit.SECONDS));
            final ConfigurableApplicationContext blocked = gate.context.get();
            assertTrue(get(port) > 0, "the replacement serves its port already");
            lifecycle.shutdown("the test cancels it", false);
            final ContextRebuilder.ReplacementAttempt attempt = replacing.get(40, TimeUnit.SECONDS);

            assertEquals(1, gate.release.getCount(), "nobody released the application");
            assertTrue(gate.main.isAlive());
            assertFalse(attempt.result().success());
            assertTrue(attempt.recoveryRequired());
            if (!where.endsWith("refreshed")) {
                assertFalse(blocked.isActive(), "a refreshed context must be closed");
                assertTrue(BlocksWithAPort.destroyed, "its beans must be destroyed");
            }
            final boolean windows = System.getProperty("os.name", "").startsWith("Windows");
            try (ServerSocket free = new ServerSocket()) {
                // On POSIX, SO_REUSEADDR=false rejects TIME_WAIT sockets left by get(port) above while
                // SO_REUSEADDR=true still rejects any active listener on the port. On Windows, SO_REUSEADDR=false
                // rejects an active listener while still allowing rebinding over TIME_WAIT.
                free.setReuseAddress(!windows);
                free.bind(new java.net.InetSocketAddress(port));
            }

            // The previous application needs the same port, and starts while the thread still blocks.
            final RebuildResult recovery = rebuilder.recover(request, "cancelled");
            assertTrue(recovery.success(), recovery::failureReason);
            assertTrue(get(port) > 0);
            assertTrue(gate.main.isAlive());
        } finally {
            gate.release.countDown();
        }
        final ConfigurableApplicationContext recovered = published.get();
        try {
            gate.main.join(Duration.ofSeconds(30));
            assertFalse(gate.main.isAlive());
            if (!"runner".equals(where) && !"late-refreshed".equals(where)) {
                // Spring Boot itself says nothing more about a context that was closed or stopped before.
                assertInstanceOf(RestartCancelledException.class, gate.stoppedBy.get());
            }
            assertFalse(gate.context.get().isActive());
            assertTrue(BlocksWithAPort.destroyed);
            assertSame(recovered, published.get(), "the cancelled application is never published");
            assertTrue(recovered.isActive());
            assertTrue(get(port) > 0);
            awaitClosed(loader);
        } finally {
            recovered.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"during", "after-ready", "blocked-runner"})
    void aFurtherApplicationOnAnotherThreadIsClosedWhenItsOwnerIsReplaced(final String when) throws Exception {
        OwnsAnother.reset(when);
        final SpringApplicationRestart.Attempt first = ownsAnother(new AnnotationConfigApplicationContext());
        final ConfigurableApplicationContext firstOther = OwnsAnother.awaitOther(1);
        assertTrue(first.context().isActive());
        assertTrue(firstOther.isActive(), "a further application is allowed");

        final SpringApplicationRestart.Attempt second = ownsAnother(first.context());
        final ConfigurableApplicationContext secondOther = OwnsAnother.awaitOther(2);
        try {
            assertFalse(first.context().isActive());
            assertFalse(firstOther.isActive(), "nobody else closes it");
            assertTrue(second.context().isActive());
            assertTrue(secondOther.isActive());

            // A thread that the replaced application left behind can't start another one that nobody owns.
            final Thread late = Thread.ofPlatform().unstarted(OwnsAnother::startOther);
            late.setContextClassLoader(first.context().getClassLoader());
            late.start();
            late.join(Duration.ofSeconds(30));
            assertEquals(2, OwnsAnother.OTHERS.size());
            assertInstanceOf(RestartCancelledException.class, OwnsAnother.rejectedBy);
        } finally {
            second.context().close();
        }
        assertFalse(secondOther.isActive(), "an application that closes itself takes the other one along");
        OwnsAnother.release.countDown();
    }

    /** Spring Boot reports nothing about a context that was stopped, so nothing else would close it. */
    @ParameterizedTest
    @ValueSource(strings = {"replaced", "closed"})
    void aFurtherApplicationThatBlocksItsRefreshIsClosedWhenItContinues(final String how) throws Exception {
        OwnsAnother.reset("blocked-refresh");
        final SpringApplicationRestart.Attempt first = ownsAnother(new AnnotationConfigApplicationContext());
        final ConfigurableApplicationContext blocked = OwnsAnother.awaitOther(1);
        ConfigurableApplicationContext second = null;
        try {
            assertTrue(blocked.isRunning());
            if ("replaced".equals(how)) {
                OwnsAnother.when = "during";
                second = ownsAnother(first.context()).context();
            } else {
                first.context().close();
            }
            assertFalse(first.context().isActive());
            assertFalse(blocked.isRunning(), "it is stopped at once");
            assertTrue(blocked.isActive(), "Spring can't close it during its refresh");
            assertEquals(List.of(), OwnsAnother.BLOCKED_EVENTS);
            // A reload closes the replaced class loader as soon as the replacement is published.
            final ReloadClassLoader loader = (ReloadClassLoader) first.context().getClassLoader();
            loader.close();

            OwnsAnother.release.countDown();
            await(() -> !blocked.isActive(), "the blocked application was never closed");
            assertEquals(List.of("pre-destroy", "destroy"), OwnsAnother.BLOCKED_EVENTS,
                "its beans are destroyed with a usable class loader, and its runners never run");
            awaitClosed(loader);
            assertTrue(second == null || second.isActive());
        } finally {
            OwnsAnother.release.countDown();
            if (second != null) {
                second.close();
            }
        }
    }

    @Test
    void theClassLoaderOfARecoveredApplicationStaysUsableAfterItsReplacement() throws Exception {
        OwnsAnother.reset("during");
        final SpringApplicationRestart.Attempt recovered = new SpringApplicationRestart(OwnsAnother.class.getName(),
            new String[] {"--spring.main.banner-mode=off"}, SpringApplicationRestartTest.class::getClassLoader,
            new RestartLifecycle()).start(context -> { });
        assertNull(recovered.failure(), () -> recovered.failure().toString());
        final ConfigurableApplicationContext firstOther = OwnsAnother.awaitOther(1);

        // The replacement uses classes of the same class loader, but belongs to its own.
        final SpringApplicationRestart.Attempt replacement = ownsAnother(recovered.context());
        final ConfigurableApplicationContext secondOther = OwnsAnother.awaitOther(2);
        assertFalse(firstOther.isActive());
        assertTrue(secondOther.isActive());
        assertTrue(replacement.context().isActive());

        final SpringApplication unrelated = new SpringApplication(RunsNothing.class);
        unrelated.setWebApplicationType(WebApplicationType.NONE);
        try (ConfigurableApplicationContext context = unrelated.run()) {
            replacement.context().close();
            assertFalse(secondOther.isActive());
            assertTrue(context.isActive(), "it belongs to no restart");
        }
    }

    private static SpringApplicationRestart.Attempt ownsAnother(final ConfigurableApplicationContext current) {
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>();
        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(current,
            new SpringApplicationRestart(OwnsAnother.class.getName(), new String[] {"--spring.main.banner-mode=off"},
                SpringApplicationRestartTest::separateLoader, new RestartLifecycle()), List.of(), false,
            published::set));
        assertTrue(result.success(), result::failureReason);
        return new SpringApplicationRestart.Attempt(published.get(), null, null);
    }

    public static class OwnsAnother {
        private static final List<ConfigurableApplicationContext> OTHERS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
        /** What the application that blocked its refresh did afterwards. */
        private static final List<String> BLOCKED_EVENTS = new java.util.concurrent.CopyOnWriteArrayList<>();
        private static volatile String when;
        private static volatile CountDownLatch release;
        private static volatile Throwable rejectedBy;

        private static void reset(final String mode) {
            OTHERS.clear();
            BLOCKED_EVENTS.clear();
            when = mode;
            rejectedBy = null;
            release = new CountDownLatch(1);
        }

        private static ConfigurableApplicationContext awaitOther(final int count) throws InterruptedException {
            await(() -> OTHERS.size() >= count, "the further application did not start");
            return OTHERS.get(count - 1);
        }

        private static void startOther() {
            final SpringApplication other = new SpringApplication(Other.class);
            other.setWebApplicationType(WebApplicationType.NONE);
            try {
                final ConfigurableApplicationContext context = other.run();
                if (!"blocked-runner".equals(when)) {
                    OTHERS.add(context);
                }
            } catch (final RuntimeException rejected) {
                rejectedBy = rejected;
            }
        }

        public static void main(final String[] args) throws InterruptedException {
            final SpringApplication application = new SpringApplication(OwnsAnother.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            if (!"after-ready".equals(when)) {
                application.addListeners((ApplicationListener<ApplicationPreparedEvent>) event -> {
                    final int before = OTHERS.size();
                    new Thread(OwnsAnother::startOther).start();
                    try {
                        await(() -> OTHERS.size() > before, "the further application did not start");
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                });
            }
            application.run(args);
            if ("after-ready".equals(when)) {
                new Thread(OwnsAnother::startOther).start();
            }
        }

        public static class Other implements org.springframework.beans.factory.DisposableBean {
            private volatile boolean blockedRefresh;

            @org.springframework.context.event.EventListener
            public void refreshed(final org.springframework.context.event.ContextRefreshedEvent event) {
                if ("blocked-refresh".equals(when)) {
                    blockedRefresh = true;
                    OTHERS.add((ConfigurableApplicationContext) event.getApplicationContext());
                    awaitReleaseIgnoringInterrupts();
                }
            }

            private void record(final String event) {
                if (blockedRefresh) {
                    BLOCKED_EVENTS.add(event);
                }
            }

            @jakarta.annotation.PreDestroy
            public void preDestroy() throws ClassNotFoundException {
                if (blockedRefresh) {
                    Thread.currentThread().getContextClassLoader().loadClass("java.lang.String");
                }
                record("pre-destroy");
            }

            @Override
            public void destroy() {
                record("destroy");
            }

            @org.springframework.context.annotation.Bean
            org.springframework.boot.ApplicationRunner block(final ConfigurableApplicationContext context) {
                return arguments -> {
                    record("runner");
                    if ("blocked-runner".equals(when)) {
                        OTHERS.add(context);
                        awaitReleaseIgnoringInterrupts();
                    }
                };
            }

            private static void awaitReleaseIgnoringInterrupts() {
                while (true) {
                    try {
                        release.await();
                        return;
                    } catch (final InterruptedException ignored) {
                        // Like application code that swallows interrupts.
                    }
                }
            }
        }
    }

    public static class BlocksWithAPort implements org.springframework.beans.factory.DisposableBean {
        private static volatile boolean destroyed;
        private final boolean blocking;

        public BlocksWithAPort(final org.springframework.core.env.Environment environment) {
            blocking = !"none".equals(environment.getProperty("gate"));
        }

        @org.springframework.context.annotation.Bean
        org.springframework.boot.web.server.servlet.ServletWebServerFactory webServer(
            final org.springframework.core.env.Environment environment) {
            return new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory(
                environment.getRequiredProperty("server.port", Integer.class));
        }

        @org.springframework.context.annotation.Bean
        org.springframework.boot.ApplicationRunner runner(final org.springframework.core.env.Environment environment) {
            return arguments -> passAt("runner", environment);
        }

        @org.springframework.context.event.EventListener
        public void refreshed(final org.springframework.context.event.ContextRefreshedEvent event) {
            passAt("late-refreshed", event.getApplicationContext().getEnvironment());
        }

        private static void passAt(final String place, final org.springframework.core.env.Environment environment) {
            if (place.equals(environment.getProperty("gate"))) {
                Gate.current.pass();
            }
        }

        @Override
        public void destroy() {
            if (blocking) {
                destroyed = true;
            }
        }

        public static void main(final String[] args) {
            final SpringApplication application = new SpringApplication(BlocksWithAPort.class);
            final boolean blocks = !List.of(args).contains("--gate=none");
            if (blocks) {
                destroyed = false;
                application.addInitializers(Gate.current.context::set);
            }
            application.addListeners((ApplicationListener<org.springframework.context.event.ContextRefreshedEvent>)
                event -> passAt("refreshed", event.getApplicationContext().getEnvironment()));
            application.addListeners(
                (ApplicationListener<org.springframework.boot.context.event.ApplicationStartedEvent>)
                event -> passAt("started", event.getApplicationContext().getEnvironment()));
            try {
                application.run(args);
            } catch (final RuntimeException stopped) {
                if (blocks) {
                    Gate.current.stoppedBy.set(stopped);
                }
                throw stopped;
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aShutdownEndsTheStartAndPreventsLaterOnes(final boolean jvmExit) throws Exception {
        final Gate gate = Gate.reset();
        final RestartLifecycle lifecycle = new RestartLifecycle(
            Duration.ofMinutes(5), jvmExit ? Duration.ofMinutes(5) : Duration.ofMillis(200));
        final SpringApplicationRestart restart = new SpringApplicationRestart(BlocksBeforeBoot.class.getName(),
            new String[0], SpringApplicationRestartTest::separateLoader, lifecycle);
        final FutureTask<SpringApplicationRestart.Attempt> start = new FutureTask<>(() -> restart.start(context -> { }));
        Thread.ofPlatform().daemon(true).start(start);
        try {
            assertTrue(gate.entered.await(30, TimeUnit.SECONDS));
            lifecycle.shutdown("the test ends", jvmExit);
            final SpringApplicationRestart.Attempt attempt = start.get(20, TimeUnit.SECONDS);
            assertEquals("the test ends", attempt.failure().getMessage());

            final SpringApplicationRestart.Attempt later = new SpringApplicationRestart(
                RunsAnotherInside.class.getName(), new String[0], () -> {
                    throw new AssertionError("no class loader is needed any more");
                }, lifecycle).start(context -> { });
            assertEquals("the test ends", later.failure().getMessage());
        } finally {
            gate.release.countDown();
        }
        gate.main.join(Duration.ofSeconds(30));
        assertInstanceOf(RestartCancelledException.class, gate.stoppedBy.get());
    }

    @Test
    void anInvalidStartupTimeoutIsRejected() {
        for (final String value : List.of("", "0", "3601", "soon", "1.5")) {
            System.setProperty(RestartLifecycle.STARTUP_TIMEOUT, value);
            try {
                final IllegalArgumentException failure =
                    assertThrows(IllegalArgumentException.class, RestartLifecycle::new);
                assertTrue(failure.getMessage().contains("'" + value + "'"), failure::getMessage);
            } finally {
                System.clearProperty(RestartLifecycle.STARTUP_TIMEOUT);
            }
        }
        assertEquals(Duration.ofSeconds(300), new RestartLifecycle().startupTimeout());
    }

    /** Sees the same classes as the test, but identifies the applications of one restart. */
    private static void awaitClosed(final ReloadClassLoader loader) throws InterruptedException {
        await(() -> {
            try {
                loader.loadClass("java.lang.String");
                return false;
            } catch (final IllegalStateException closed) {
                return true;
            } catch (final ClassNotFoundException impossible) {
                throw new AssertionError(impossible);
            }
        }, "the loader was not closed");
    }

    private static ReloadClassLoader separateLoader() {
        return new ReloadClassLoader(
            new java.net.URL[0], SpringApplicationRestartTest.class.getClassLoader(), Set.of());
    }

    /** Lets a test hold an application at a point where interrupts do not help. */
    private static final class Gate {
        private static volatile Gate current;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicReference<Throwable> stoppedBy = new AtomicReference<>();
        private final AtomicReference<ConfigurableApplicationContext> context = new AtomicReference<>();
        private volatile Thread main;

        private static Gate reset() {
            current = new Gate();
            return current;
        }

        private void pass() {
            main = Thread.currentThread();
            entered.countDown();
            while (true) {
                try {
                    release.await();
                    return;
                } catch (final InterruptedException ignored) {
                    // Like application code that swallows interrupts.
                }
            }
        }

        private void run(final Class<?> source, final String[] args) {
            final SpringApplication application = new SpringApplication(source);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.addInitializers(context::set);
            try {
                application.run(args);
            } catch (final RuntimeException stopped) {
                stoppedBy.set(stopped);
                throw stopped;
            }
        }
    }

    public static class BlocksBeforeBoot {
        public static void main(final String[] args) {
            Gate.current.pass();
            Gate.current.run(BlocksBeforeBoot.class, args);
        }
    }

    public static class BlocksWhileRefreshing {
        public BlocksWhileRefreshing() {
            Gate.current.pass();
        }

        public static void main(final String[] args) {
            Gate.current.run(BlocksWhileRefreshing.class, args);
        }
    }

    public static class StartsAfterMain {
        private static CountDownLatch release;
        private static Thread starter;
        private static volatile Throwable stoppedBy;
        private static volatile ConfigurableApplicationContext context;

        public static void main(final String[] args) {
            release = new CountDownLatch(1);
            starter = new Thread(() -> {
                try {
                    release.await();
                    final SpringApplication application = new SpringApplication(StartsAfterMain.class);
                    application.setWebApplicationType(WebApplicationType.NONE);
                    context = application.run(args);
                } catch (final InterruptedException | RuntimeException stopped) {
                    stoppedBy = stopped;
                }
            });
            starter.start();
        }
    }

    public static class StartsAnotherElsewhere {
        private static volatile ConfigurableApplicationContext other;

        public static void main(final String[] args) {
            final SpringApplication application = new SpringApplication(StartsAnotherElsewhere.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.addListeners((ApplicationListener<ApplicationPreparedEvent>) event -> {
                final Thread thread = new Thread(() -> {
                    final SpringApplication further = new SpringApplication(RunsNothing.class);
                    further.setWebApplicationType(WebApplicationType.NONE);
                    other = further.run();
                });
                thread.start();
                try {
                    thread.join();
                } catch (final InterruptedException interrupted) {
                    throw new IllegalStateException(interrupted);
                }
                assertTrue(other.isActive());
                throw new IllegalStateException("not today");
            });
            application.run(args);
        }
    }

    @Test
    void directlyAttachedContextKeepsItsWebType() {
        final Path classes = directory.resolve("build/classes/java/main");
        try (var none = new AnnotationConfigApplicationContext();
             var servlet = new AnnotationConfigServletWebServerApplicationContext();
             var reactive = new AnnotationConfigReactiveWebServerApplicationContext()) {
            assertEquals(WebApplicationType.NONE, SpringReloadAttacher.webApplicationType(none));
            assertEquals(WebApplicationType.SERVLET, SpringReloadAttacher.webApplicationType(servlet));
            assertEquals(WebApplicationType.REACTIVE, SpringReloadAttacher.webApplicationType(reactive));
            try (var replacement = SpringReloadAttacher.replacementContext(reactive, classes, classes,
                getClass().getClassLoader(), RestartApplication.class.getName(), java.util.Set.of(),
                SpringReloadAttacher.captureProfileInputs(reactive.getEnvironment(), getClass().getClassLoader()))) {
                assertInstanceOf(AnnotationConfigReactiveWebServerApplicationContext.class, replacement);
            }
        }
    }

    @Test
    void mainThatRunsNoApplicationFailsWithAnExplanation() {
        final SpringApplicationRestart.Attempt attempt = restart(RunsNothing.class).start(context -> { });
        assertNull(attempt.context());
        assertTrue(attempt.failure().getMessage().contains("returned without running a SpringApplication"),
            () -> attempt.failure().toString());
    }

    @Test
    void anApplicationInsideTheApplicationIsNotTheReplacement() {
        final List<ConfigurableApplicationContext> prepared = new ArrayList<>();
        final SpringApplicationRestart.Attempt attempt = restart(RunsAnotherInside.class).start(prepared::add);
        assertNull(attempt.failure(), () -> attempt.failure().toString());
        try (ConfigurableApplicationContext context = attempt.context()) {
            assertEquals(List.of(context), prepared);
            assertTrue(context.containsBean("springApplicationRestartTest.RunsAnotherInside"),
                () -> List.of(context.getBeanDefinitionNames()).toString());
        }
    }

    @Test
    void theFailureOfTheApplicationIsReportedWithoutAWrapper() {
        final StackOverflowError overflow = new StackOverflowError("injected");
        final SpringApplicationRestart.Attempt attempt = restart(RunsNothing.class).start(context -> { });
        assertNull(attempt.cleanupFailure());
        final SpringApplicationRestart.Attempt failed = restart(RunsAnotherInside.class).start(context -> {
            throw overflow;
        });
        assertSame(overflow, failed.failure());
        assertFalse(failed.context().isActive());
    }

    private static SpringApplicationRestart restart(final Class<?> main) {
        return new SpringApplicationRestart(main.getName(), new String[] {"--spring.main.banner-mode=off"},
            SpringApplicationRestartTest.class::getClassLoader, new RestartLifecycle());
    }

    public static final class RunsNothing {
        public static void main(final String[] args) {
        }
    }

    public static class OverflowsAndCannotClose {
        public static void main(final String[] args) {
            final SpringApplication application = new SpringApplication(OverflowsAndCannotClose.class);
            application.setApplicationContextFactory(type -> new AnnotationConfigApplicationContext() {
                private boolean refused;

                @Override
                public void refresh() {
                    throw new StackOverflowError("startup");
                }

                @Override
                public void close() {
                    if (!refused) {
                        refused = true;
                        throw new IllegalStateException("close");
                    }
                }
            });
            application.run(args);
        }
    }

    public static class RunsAnotherInside {
        public static void main(final String[] args) {
            final SpringApplication application = new SpringApplication(RunsAnotherInside.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.addListeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) event -> {
                final SpringApplication inner = new SpringApplication(RunsNothing.class);
                inner.setWebApplicationType(WebApplicationType.NONE);
                inner.run().close();
            });
            application.run(args);
        }
    }

    private void start(final String... more) throws Exception {
        final Path output = directory.resolve("build/resources/main/application.properties");
        Files.writeString(configuration, "greeting=one\n");
        Files.writeString(output, "greeting=one\n");
        final List<String> arguments = new ArrayList<>(List.of(
            "--sample=value", "--spring.config.location=" + output.toUri(), "--spring.main.banner-mode=off"));
        if (Stream.of(more).noneMatch(argument -> argument.startsWith("--spring.main.web-application-type"))) {
            arguments.add("--spring.main.web-application-type=none");
        }
        arguments.addAll(List.of(more));
        final String[] all = arguments.toArray(String[]::new);
        startArguments = all;
        final Thread main = new Thread(() -> {
            try {
                RestartApplication.main(all);
            } catch (final InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }, "original-main");
        main.setDaemon(true);
        main.start();
        // Attaching sets properties that the run listener of an application that still starts would act on.
        await(() -> !RestartEvents.STARTED.isEmpty(), "the application did not start");
        engine = ReactiveRestartProbe.attach(
            RestartEvents.READY.getFirst(), directory, RestartApplication.class.getName(), all);
    }

    private ReloadOutcome save(final String greeting) throws Exception {
        return saveText("greeting=" + greeting + "\n");
    }

    /** Reloads exactly once. The watcher would reload the same edit again. */
    private ReloadOutcome saveText(final String text) throws Exception {
        engine.stop();
        Files.writeString(configuration, text);
        return engine.reloadNow(List.of(configuration));
    }

    private static void awaitTicks(final String greeting) throws InterruptedException {
        await(() -> RestartEvents.EVENTS.stream().filter(("tick:" + greeting)::equals).count() >= 2,
            "@Scheduled did not run for " + greeting);
    }

    private static void await(final BooleanSupplier condition, final String message) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, () -> message + ": " + RestartEvents.EVENTS);
            Thread.sleep(10);
        }
    }

    private static int get(final int port) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/"))
            .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String location(final Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final java.io.IOException failure) {
            return failure.toString();
        }
    }
}
