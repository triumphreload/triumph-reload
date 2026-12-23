package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import grails.config.Config;
import grails.core.GrailsApplication;
import grails.plugins.GrailsPlugin;
import grails.plugins.GrailsPluginManager;
import groovy.lang.GroovyClassLoader;
import groovy.lang.GroovyObject;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Consumer;
import org.grails.config.PropertySourcesConfig;
import org.grails.plugins.support.WatchPattern;
import org.grails.plugins.support.WatchPatternParser;
import org.grails.plugins.DefaultGrailsPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;

class GrailsPluginChangeBridgeTest {
    @Test
    void zeroRecipientClassNotificationAllowsRollbackAfterLaterResourceFailure() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy");
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), new DefaultGrailsRuntime(
                configApplication(new PropertySourcesConfig(), new ArrayList<>()), manager()),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                helper, GrailsArtefactType.OTHER, String.class, false, false)));

        assertTrue(handler.afterRedefinition(List.of(helper)).success());
        assertTrue(handler.afterRollback(List.of(helper)).success(),
            "a later resource failure must not terminalize a batch with no plugin deliveries");
    }

    @Test
    void attachedEngineNotifiesPluginsForUnloadedClassPublication(@TempDir final Path directory) throws Exception {
        final Path sources = directory.resolve("src/main/java");
        final Path source = sources.resolve("example/Helper.java");
        final Path classes = directory.resolve("build/classes/java/main");
        final Path resources = directory.resolve("build/resources/main");
        Files.createDirectories(source.getParent());
        Files.createDirectories(classes);
        Files.createDirectories(resources);
        Files.writeString(source, "package example; public class Helper { public int value() { return 1; } }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
            null, null, null, "-d", classes.toString(), source.toString()));
        final Path classFile = classes.resolve("example/Helper.class");
        final byte[] previous = Files.readAllBytes(classFile);
        final AtomicReference<byte[]> publishedDuringEvent = new AtomicReference<>();
        final GrailsPlugin watcher = (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(), new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "unloaded-class-watcher";
                case "hasInterestInChange" -> source.toString().equals(args[0]);
                case "notifyOfEvent" -> {
                    assertTrue(args[1] instanceof FileSystemResource, "unloaded class must not be eagerly resolved");
                    publishedDuringEvent.set(Files.readAllBytes(classFile));
                    yield null;
                }
                default -> defaultValue(method.getReturnType());
            });
        configureAttach(sources, classes, resources);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton(GrailsPluginManager.BEAN_NAME, manager(watcher));
            context.refresh();
            try (ReloadEngine engine = GrailsReloadAttacher.attachIfConfigured(
                context, new String[0], false, () -> { }).orElseThrow()) {
                Files.writeString(source, "package example; public class Helper { public int value() { return 2; } }");

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertTrue(outcome.applied(), outcome::detail);
                assertFalse(java.util.Arrays.equals(previous, Files.readAllBytes(classFile)));
                org.junit.jupiter.api.Assertions.assertArrayEquals(Files.readAllBytes(classFile), publishedDuringEvent.get(),
                    "watched-resource plugin must see the published generation before reload reports applied");
            }
        }
    }

    @Test
    void rejectedUnloadedStructuralReloadDoesNotDefineServingClass(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = directory.resolve("grails-app").resolve("controllers");
        final Path source = sourceRoot.resolve("example").resolve("LazyController.java");
        final Path classes = directory.resolve("build").resolve("classes").resolve("groovy").resolve("main");
        final Path resources = directory.resolve("build").resolve("resources").resolve("main");
        Files.createDirectories(source.getParent());
        Files.createDirectories(classes);
        Files.createDirectories(resources);
        final String original = """
            package example;
            public class LazyController {
                public String evidence() { return "old"; }
            }
            """;
        Files.writeString(source, original);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(
            null, null, null, "-d", classes.toString(), source.toString()));
        configureAttach(sourceRoot, classes, resources);
        System.setProperty("triumph.reload.application-main-class", "example.MissingTriumphApplication");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()},
                GrailsPluginChangeBridgeTest.class.getClassLoader());
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setClassLoader(loader);
            context.refresh();
            assertTrue(new RedefinitionService().findLoadedClass("example.LazyController", loader).isEmpty(),
                "fixture class was already loaded");
            try (ReloadEngine engine = GrailsReloadAttacher.attachIfConfigured(
                context, new String[0], false, () -> { }).orElseThrow()) {
                Files.writeString(source, """
                    package example;
                    public class LazyController {
                        private final String cached = "field";
                        public String evidence() { return "new"; }
                    }
                    """);

                final ReloadOutcome outcome = engine.reloadNow(List.of(source));

                assertFalse(outcome.applied(), outcome::detail);
                assertTrue(new RedefinitionService().findLoadedClass("example.LazyController", loader).isEmpty(),
                    () -> "rejected reload left the new LazyController defined in the serving loader: "
                        + outcome.detail());
            }
        }
    }

    @Test
    void postRedefinitionRetainsPluginEffectsUntilClassRollbackIsReconciled() {
        for (final boolean reject : List.of(false, true)) {
            final Path source = Path.of("src/main/groovy/demo/Helper.groovy");
            final AtomicReference<String> cache = new AtomicReference<>("v1");
            final GrailsPlugin plugin = (GrailsPlugin) Proxy.newProxyInstance(
                GrailsPlugin.class.getClassLoader(), new Class<?>[] {GrailsPlugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "class-cache";
                    case "hasInterestInChange" -> true;
                    case "notifyOfEvent" -> {
                        cache.set("v2");
                        if (reject) {
                            throw new IllegalStateException("rejected after mutation");
                        }
                        yield null;
                    }
                    default -> defaultValue(method.getReturnType());
                });
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(), recordingRuntime(new ArrayList<>()), sources -> List.of(),
                new GrailsPluginChangeBridge(() -> manager(plugin)));

            assertEquals(!reject, handler.afterRedefinition(List.of(source)).success());
            assertEquals("v2", cache.get());
            assertFalse(handler.afterRollback(List.of(source)).success(),
                "class-byte rollback cannot reconcile plugin cache after " + (reject ? "rejection" : "later resource failure"));
        }
    }

    @Test
    void identityPreservingRollbackRenotifiesUsingRestoredBytes(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve("app.css");
        Files.writeString(source, "v1");
        final AtomicReference<String> cache = new AtomicReference<>("v1");
        final List<Path> events = new ArrayList<>();
        final ResourcePublisher publisher = paths -> {
            Files.writeString(source, "v2");
            return new ResourcePublisher.PublishedResources() {
                @Override
                public void commit() { }

                @Override
                public void rollback() throws IOException { Files.writeString(source, "v1"); }

                @Override
                public Optional<Path> restoredResource(final Path changed) { return Optional.of(source); }
            };
        };
        final EvictionOutcome outcome = new GrailsResourceEvictionHandler(recordingRuntime(new ArrayList<>()), publisher,
            new GrailsPluginChangeBridge(() -> manager(eventSourceCachingPlugin(source, cache, events)))).evict(List.of(source));

        assertFalse(outcome.success());
        assertFalse(outcome.terminal(), outcome::detail);
        assertEquals("v1", cache.get());
        assertEquals(List.of(source, source), events);
    }

    @Test
    void identityPreservingRollbackRenotificationPropagatesFatalError(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve("app.css");
        Files.writeString(source, "v1");
        final AtomicInteger rollbacks = new AtomicInteger();
        final List<Path> events = new ArrayList<>();
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated during re-notification");
        final ResourcePublisher publisher = paths -> {
            Files.writeString(source, "v2");
            return new ResourcePublisher.PublishedResources() {
                @Override
                public void commit() { }

                @Override
                public void rollback() throws IOException {
                    rollbacks.incrementAndGet();
                    Files.writeString(source, "v1");
                }

                @Override
                public Optional<Path> restoredResource(final Path changed) { return Optional.of(source); }
            };
        };
        final GrailsPlugin failingOnRenotify = (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(), new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "source-reader";
                case "hasInterestInChange" -> source.toString().equals(args[0]);
                case "notifyOfEvent" -> {
                    final FileSystemResource resource = (FileSystemResource) args[1];
                    events.add(resource.getFile().toPath());
                    if (events.size() == 1) {
                        throw new IllegalStateException("reject first generation");
                    }
                    throw fatal;
                }
                default -> defaultValue(method.getReturnType());
            });
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            recordingRuntime(new ArrayList<>()), publisher,
            new GrailsPluginChangeBridge(() -> manager(failingOnRenotify)));

        final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, () -> handler.evict(List.of(source)));
        assertSame(fatal, thrown);
        assertEquals(1, rollbacks.get(), "resource rollback must run once before fatal re-notification propagates");
        assertEquals("v1", Files.readString(source));
        assertEquals(List.of(source, source), events);
    }

    @Test
    void classDeliverySuppressesOnlyItsActualPluginRecipient() {
        final Path job = Path.of("grails-app/jobs/demo/ReportJob.groovy");
        final List<String> ownerEvents = new ArrayList<>();
        final List<String> watcherEvents = new ArrayList<>();
        final String pattern = watchPattern(job.toAbsolutePath().getParent(), "groovy");
        final GrailsPlugin owner = plugin(pattern, ownerEvents, false, null);
        final GrailsPlugin watcher = plugin(pattern, watcherEvents, false, null);
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), recordingRuntime(new ArrayList<>(), owner),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                job, GrailsArtefactType.OTHER, String.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(owner, watcher)));

        assertTrue(handler.afterRedefinition(List.of(job)).success());
        assertTrue(ownerEvents.isEmpty(), "owner was already delivered by the runtime");
        assertEquals(1, watcherEvents.size(), "other watching plugin must still receive the event");
    }

    @Test
    void controllerOutsideControllersDirectoryStillNotifiesIndependentWatcher() {
        final Path controller = Path.of("src/main/groovy/demo/OwnedController.groovy");
        final List<String> ownerEvents = new ArrayList<>();
        final List<String> watcherEvents = new ArrayList<>();
        final List<String> runtimeCalls = new ArrayList<>();
        final String pattern = watchPattern(controller.toAbsolutePath().getParent(), "groovy");
        final GrailsPlugin owner = plugin("controllers", pattern, ownerEvents, false, null);
        final GrailsPlugin watcher = plugin("watcher", pattern, watcherEvents, false, null);
        final PostRedefinitionOutcome outcome = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), recordingRuntime(runtimeCalls, owner),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                controller, GrailsArtefactType.CONTROLLER, OwnedController.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(owner, watcher)))
            .afterRedefinition(List.of(controller));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtimeCalls.isEmpty(), runtimeCalls::toString);
        assertTrue(ownerEvents.isEmpty(), () -> "owner was notified: " + ownerEvents);
        assertTrue(watcherEvents.isEmpty(), () -> "independent watcher was notified: " + watcherEvents);
    }

    @Test
    void ordinaryControllerBodyRequiresRebuildWithoutPluginNotification() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy");
        final List<String> controllerEvents = new ArrayList<>();
        final List<String> observerEvents = new ArrayList<>();
        final List<String> runtimeCalls = new ArrayList<>();
        final String pattern = watchPattern(controller.toAbsolutePath().getParent(), "groovy");
        final GrailsPlugin controllers = plugin("controllers", pattern, controllerEvents, false, null);
        final GrailsPlugin observer = plugin("observer", pattern, observerEvents, false, null);
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), recordingRuntime(runtimeCalls),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                controller, GrailsArtefactType.CONTROLLER, String.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(controllers, observer)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(controller));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtimeCalls.isEmpty(), runtimeCalls::toString);
        assertTrue(controllerEvents.isEmpty(), "controller plugin must not re-register");
        assertTrue(observerEvents.isEmpty(), "observer plugin must wait for context rebuild");
    }

    @Test
    void observeOnlyControllerPluginsWaitForContextRebuild() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy");
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final List<Object> disabledEvents = new ArrayList<>();
        final List<Object> watchedEvents = new ArrayList<>();
        final List<String> runtimeCalls = new ArrayList<>();
        final String pattern = watchPattern(controller.toAbsolutePath().getParent(), "groovy");
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, true);
        final GrailsPlugin observer = eventPlugin("observer", null, observerEvents, true);
        final GrailsPlugin disabled = eventPlugin("disabled", null, disabledEvents, false);
        final GrailsPlugin watched = eventPlugin("watched", pattern, watchedEvents, true);
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), recordingRuntime(runtimeCalls),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                controller, GrailsArtefactType.CONTROLLER, ObserveOnlyController.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(
                List.of(controllers, observer, disabled, watched), controllers, observer, disabled, watched)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(controller));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtimeCalls.isEmpty(), runtimeCalls::toString);
        assertTrue(controllerEvents.isEmpty(), () -> "controllers plugin must stay silent: " + controllerEvents);
        assertTrue(observerEvents.isEmpty(), "observer plugin must wait for context rebuild");
        assertTrue(disabledEvents.isEmpty(), () -> "disabled observer must receive nothing: " + disabledEvents);
        assertTrue(watchedEvents.isEmpty(), "watched plugin must wait for context rebuild");
    }

    @Test
    void controllerObserverKeepsControllersPluginAndSkipsNestedObservers() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final List<Object> nestedEvents = new ArrayList<>();
        final GrailsPlugin nested = nestedObserver("nested", nestedEvents);
        final GrailsPlugin observer = forwardingObserver("observer", observerEvents, nested);
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, true);
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(List.of(observer), controllers, observer, nested))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertEquals(1, dispatch.result().completedCount());
        assertTrue(controllerEvents.isEmpty(), () -> "controllers plugin must stay silent: " + controllerEvents);
        assertEquals(1, observerEvents.size());
        assertSame(controllers.getInstance(), ((Map<?, ?>) observerEvents.getFirst()).get("plugin"));
        assertSame(ObserveOnlyController.class, ((Map<?, ?>) observerEvents.getFirst()).get("source"));
        assertTrue(nestedEvents.isEmpty(), () -> "nested observer was informed: " + nestedEvents);
    }

    @Test
    void disabledControllerWatcherReceivesNothingAndWatchingObserverReceivesOneEvent() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(controller.getParent(), "groovy");
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> disabledEvents = new ArrayList<>();
        final List<Object> bothEvents = new ArrayList<>();
        final List<Object> nestedEvents = new ArrayList<>();
        final GrailsPlugin nested = nestedObserver("nested", nestedEvents);
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, true);
        final GrailsPlugin disabled = eventPlugin("disabled", pattern, disabledEvents, false);
        final GrailsPlugin both = forwardingObserver("both", pattern, bothEvents, nested);
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(List.of(disabled, both), controllers, disabled, both))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertTrue(controllerEvents.isEmpty(), controllerEvents::toString);
        assertTrue(disabledEvents.isEmpty(), () -> "disabled watcher was notified: " + disabledEvents);
        assertEquals(1, bothEvents.size(), () -> "watching observer was notified " + bothEvents.size() + " times");
        final Map<?, ?> event = (Map<?, ?>) bothEvents.getFirst();
        assertSame(controllers.getInstance(), event.get("plugin"));
        assertSame(ObserveOnlyController.class, event.get("source"));
        assertTrue(nestedEvents.isEmpty(), () -> "nested observer was informed: " + nestedEvents);
    }

    @Test
    void independentWatcherDoesNotNotifyDeliveredObserverTwice() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(controller.getParent(), "groovy");
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final List<Object> watcherEvents = new ArrayList<>();
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, true);
        final GrailsPlugin observer = eventPlugin("observer", null, observerEvents, true);
        final GrailsPlugin watcher = forwardingObserver("watcher", pattern, watcherEvents, observer);
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(controllers, List.of(observer));
        observers.put(watcher, List.of(observer));
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(observers, controllers, observer, watcher))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertEquals(2, dispatch.result().completedCount());
        assertTrue(controllerEvents.isEmpty(), controllerEvents::toString);
        assertEquals(1, observerEvents.size());
        assertSame(controllers.getInstance(), ((Map<?, ?>) observerEvents.getFirst()).get("plugin"));
        assertSame(ObserveOnlyController.class, ((Map<?, ?>) observerEvents.getFirst()).get("source"));
        assertEquals(1, watcherEvents.size());
        assertSame(ObserveOnlyController.class, ((Map<?, ?>) watcherEvents.getFirst()).get("source"));
    }

    @Test
    void alreadyNotifiedObserverIsNotDeliveredTwice() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(controller.getParent(), "groovy");
        final List<Object> observerEvents = new ArrayList<>();
        final List<Object> watcherEvents = new ArrayList<>();
        final GrailsPlugin observer = eventPlugin("observer", null, observerEvents, true);
        final GrailsPlugin watcher = forwardingObserver("watcher", pattern, watcherEvents, observer);
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(watcher, List.of(observer));
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(observers, watcher, observer))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class),
                (type, plugin) -> plugin == observer);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertEquals(1, watcherEvents.size());
        assertTrue(observerEvents.isEmpty(), () -> "already notified observer was delivered again: " + observerEvents);
    }

    @Test
    void watcherForwardIsNotDeliveredAgain() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(controller.getParent(), "groovy");
        final List<Object> watcherEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final GrailsPlugin observer = eventPlugin("observer", pattern, observerEvents, true);
        final GrailsPlugin watcher = forwardingObserver("watcher", pattern, watcherEvents, observer);
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(watcher, List.of(observer));
        observers.put(observer, List.of());
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(observers, watcher, observer))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertEquals(1, watcherEvents.size(), () -> "watcher recorded " + watcherEvents);
        assertSame(ObserveOnlyController.class, watcherEvents.getFirst());
        assertEquals(1, observerEvents.size(), () -> "forwarded observer recorded " + observerEvents);
        assertSame(ObserveOnlyController.class, ((Map<?, ?>) observerEvents.getFirst()).get("source"));
    }

    @Test
    void nonControllerProfileObserverIsNotRejected() throws Exception {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy").toAbsolutePath().normalize();
        final String watched = helper.toFile().getAbsolutePath();
        final List<Object> profileEvents = new ArrayList<>();
        try (GroovyClassLoader loader = new GroovyClassLoader(getClass().getClassLoader())) {
            final DefaultGrailsPlugin watcher = new DefaultGrailsPlugin(
                loader.parseClass("class HelperWatcherGrailsPlugin { def version = '1.0' }"), null) {
                @Override
                public boolean hasInterestInChange(final String path) {
                    return watched.equals(path);
                }
            };
            final DefaultGrailsPlugin profiled = new DefaultGrailsPlugin(
                loader.parseClass("class DevProfileObserverGrailsPlugin { def version = '1.0' }"), null) {
                @Override
                public boolean isEnabled(final String[] active) {
                    if (active == null) {
                        throw new IllegalStateException("null profiles");
                    }
                    for (final String profile : active) {
                        if ("dev".equals(profile)) {
                            return true;
                        }
                    }
                    return false;
                }

                @Override
                public boolean hasInterestInChange(final String path) {
                    return watched.equals(path);
                }

                @Override
                @SuppressWarnings("rawtypes")
                public void notifyOfEvent(final Map event) {
                    profileEvents.add(event);
                }
            };
            final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
            observers.put(watcher, List.of(profiled));
            final GrailsPluginManager plugins = fanoutManager(observers, new String[] {"dev"}, watcher, profiled);
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles("dev");
                final GrailsApplication application = (GrailsApplication) Proxy.newProxyInstance(
                    GrailsApplication.class.getClassLoader(),
                    new Class<?>[] {GrailsApplication.class},
                    (proxy, method, args) -> "getMainContext".equals(method.getName())
                        ? context : defaultValue(method.getReturnType()));
                final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
                    () -> plugins, () -> application)
                    .dispatch(List.of(helper), Map.of(), (type, plugin) -> false);

                assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
                assertTrue(dispatch.result().failures().isEmpty(), dispatch.result().failures()::toString);
                assertEquals(1, profileEvents.size(), () -> "profile observer recorded " + profileEvents);
            }
        }
    }

    @Test
    void sharedObserveOnlyPluginIsDeliveredOnce() throws Exception {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final String watched = controller.toFile().getAbsolutePath();
        final List<Object> leftEvents = new ArrayList<>();
        final List<Object> rightEvents = new ArrayList<>();
        final List<Object> sharedEvents = new ArrayList<>();
        try (GroovyClassLoader loader = new GroovyClassLoader(getClass().getClassLoader())) {
            final DefaultGrailsPlugin left = new DefaultGrailsPlugin(
                loader.parseClass("class LeftWatcherGrailsPlugin { def version = '1.0' }"), null) {
                @Override
                public boolean hasInterestInChange(final String path) {
                    return watched.equals(path);
                }

                @Override
                @SuppressWarnings("rawtypes")
                public void notifyOfEvent(final Map event) {
                    leftEvents.add(event);
                }
            };
            final DefaultGrailsPlugin right = new DefaultGrailsPlugin(
                loader.parseClass("class RightWatcherGrailsPlugin { def version = '1.0' }"), null) {
                @Override
                public boolean hasInterestInChange(final String path) {
                    return watched.equals(path);
                }

                @Override
                @SuppressWarnings("rawtypes")
                public void notifyOfEvent(final Map event) {
                    rightEvents.add(event);
                }
            };
            final DefaultGrailsPlugin shared = new DefaultGrailsPlugin(
                loader.parseClass("class SharedObserveGrailsPlugin { def version = '1.0' }"), null) {
                @Override
                @SuppressWarnings("rawtypes")
                public void notifyOfEvent(final Map event) {
                    sharedEvents.add(event);
                }
            };
            final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
            observers.put(left, List.of(shared));
            observers.put(right, List.of(shared));
            final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
                () -> fanoutManager(observers, new String[0], left, right, shared))
                .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

            assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
            assertEquals(1, leftEvents.size(), () -> "left watcher recorded " + leftEvents);
            assertEquals(1, rightEvents.size(), () -> "right watcher recorded " + rightEvents);
            assertEquals(1, sharedEvents.size(), () -> "observe-only plugin recorded " + sharedEvents);
            assertSame(ObserveOnlyController.class, ((Map<?, ?>) sharedEvents.getFirst()).get("source"));
        }
    }

    @Test
    void profileEnabledWatcherObserverIsNotified() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(helper.getParent(), "groovy");
        final List<Object> sharedEvents = new ArrayList<>();
        final List<Object> leftEvents = new ArrayList<>();
        final List<Object> rightEvents = new ArrayList<>();
        final List<Object> profileEvents = new ArrayList<>();
        final GrailsPlugin shared = eventPlugin("shared", pattern, sharedEvents, true);
        final GrailsPlugin profiled = profileEnabledObserver("profiled", profileEvents);
        final GrailsPlugin left = eventPlugin("left", pattern, leftEvents, true);
        final GrailsPlugin right = eventPlugin("right", pattern, rightEvents, true);
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(shared, List.of());
        observers.put(left, List.of(shared, profiled));
        observers.put(right, List.of(shared, profiled));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("dev");
            final GrailsApplication application = (GrailsApplication) Proxy.newProxyInstance(
                GrailsApplication.class.getClassLoader(),
                new Class<?>[] {GrailsApplication.class},
                (proxy, method, args) -> "getMainContext".equals(method.getName())
                    ? context : defaultValue(method.getReturnType()));
            final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
                () -> manager(observers, shared, left, right, profiled),
                () -> application)
                .dispatch(List.of(helper), Map.of(), (type, plugin) -> false);

            assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
            assertEquals(1, profileEvents.size(), () -> "profile observer recorded " + profileEvents);
            assertEquals(1, leftEvents.size());
            assertEquals(1, rightEvents.size());
            assertEquals(1, sharedEvents.size());
        }
    }

    @Test
    void controllerProfileLookupFailureFailsTheDispatch() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(controller.getParent(), "groovy");
        final List<Object> events = new ArrayList<>();
        final GrailsPlugin watcher = eventPlugin("watcher", pattern, events, true);
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(watcher),
            () -> {
                throw new IllegalStateException("profiles down");
            })
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertFalse(dispatch.result().successful());
        assertEquals(0, dispatch.result().completedCount());
        assertTrue(events.isEmpty(), () -> "delivery continued after profile lookup failed: " + events);
        assertTrue(dispatch.result().failures().getFirst().contains("profiles"), dispatch.result().failures()::toString);
    }

    @Test
    void alreadyNotifiedControllerObserverIsNotSentAgain() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, true);
        final GrailsPlugin observer = eventPlugin("observer", null, observerEvents, true);
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(List.of(observer), controllers, observer))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class),
                (type, plugin) -> plugin == observer);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertTrue(controllerEvents.isEmpty(), controllerEvents::toString);
        assertTrue(observerEvents.isEmpty(), () -> "already informed observer was sent again: " + observerEvents);
    }

    @Test
    void controllerObserverLookupFailureFailsTheDispatch() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final List<Object> controllerEvents = new ArrayList<>();
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, true);
        final GrailsPluginManager exploding = (GrailsPluginManager) Proxy.newProxyInstance(
            GrailsPluginManager.class.getClassLoader(),
            new Class<?>[] {GrailsPluginManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getAllPlugins" -> new GrailsPlugin[] {controllers};
                case "getPluginObservers" -> throw new IllegalStateException("observers unavailable");
                case "isShutdown" -> false;
                case "isInitialised" -> true;
                case "toString" -> "exploding-plugin-manager";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(() -> exploding)
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertFalse(dispatch.result().successful());
        assertEquals(0, dispatch.result().completedCount());
        assertTrue(dispatch.result().failures().getFirst().contains("observers unavailable"),
            dispatch.result().failures()::toString);
        assertTrue(controllerEvents.isEmpty(), controllerEvents::toString);
    }

    @Test
    void disabledWatcherDoesNotForwardObserveOnlyPluginOnDeduplicatedPath() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy").toAbsolutePath().normalize();
        final String pattern = watchPattern(helper.getParent(), "groovy");
        final List<Object> sharedEvents = new ArrayList<>();
        final List<Object> pendingEvents = new ArrayList<>();
        final GrailsPlugin shared = eventPlugin("shared", null, sharedEvents, true);
        final GrailsPlugin pending = eventPlugin("pending", null, pendingEvents, true);
        final GrailsPlugin enabled = forwardingObserver("enabled", pattern, new ArrayList<>(), shared);
        final GrailsPlugin disabled = eventPlugin("disabled", pattern, new ArrayList<>(), false);
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(enabled, List.of(shared));
        observers.put(disabled, List.of(shared, pending));
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(observers, enabled, disabled, shared, pending))
            .dispatch(List.of(helper), Map.of(), (type, plugin) -> false);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertEquals(1, sharedEvents.size(), () -> "shared observer recorded " + sharedEvents);
        assertTrue(pendingEvents.isEmpty(),
            () -> "disabled watcher delivered observe-only plugin: " + pendingEvents);
    }

    @Test
    void disabledProfileOwnerDoesNotConsumeEnabledObserver() throws Exception {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy").toAbsolutePath().normalize();
        final String watched = helper.toFile().getAbsolutePath();
        final List<Object> observerEvents = new ArrayList<>();
        final GrailsPlugin owner = profileWatcher("owner", watched, false, new ArrayList<>());
        final GrailsPlugin observer = profileWatcher("observer", watched, true, observerEvents);
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(owner, List.of(observer));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("dev");
            final GrailsApplication application = (GrailsApplication) Proxy.newProxyInstance(
                GrailsApplication.class.getClassLoader(),
                new Class<?>[] {GrailsApplication.class},
                (proxy, method, args) -> "getMainContext".equals(method.getName())
                    ? context : defaultValue(method.getReturnType()));
            final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
                () -> manager(observers, owner, observer), () -> application)
                .dispatch(List.of(helper), Map.of(), (type, plugin) -> false);

            assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
            assertEquals(1, observerEvents.size(), () -> "enabled observer was dropped: " + observerEvents);
        }
    }

    @Test
    void sharedWatcherKeepsOwningPluginApplication() throws Exception {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy").toAbsolutePath().normalize();
        final String watched = helper.toFile().getAbsolutePath();
        final List<Object> rightEvents = new ArrayList<>();
        try (GroovyClassLoader loader = new GroovyClassLoader(getClass().getClassLoader());
             AnnotationConfigApplicationContext leftContext = new AnnotationConfigApplicationContext();
             AnnotationConfigApplicationContext rightContext = new AnnotationConfigApplicationContext()) {
            final GrailsApplication leftApplication = applicationProxy(leftContext);
            final GrailsApplication rightApplication = applicationProxy(rightContext);
            final DefaultGrailsPlugin left = new DefaultGrailsPlugin(
                loader.parseClass("class LeftOwnedWatcherGrailsPlugin { def version = '1.0' }"), leftApplication) {
                @Override
                public boolean hasInterestInChange(final String path) {
                    return watched.equals(path);
                }
            };
            left.setApplicationContext(leftContext);
            final DefaultGrailsPlugin right = new DefaultGrailsPlugin(
                loader.parseClass("class RightOwnedWatcherGrailsPlugin { def version = '1.0' }"), rightApplication) {
                @Override
                public boolean hasInterestInChange(final String path) {
                    return watched.equals(path);
                }

                @Override
                @SuppressWarnings("rawtypes")
                public void notifyOfEvent(final Map event) {
                    rightEvents.add(event);
                }
            };
            right.setApplicationContext(rightContext);
            final DefaultGrailsPlugin shared = new DefaultGrailsPlugin(
                loader.parseClass("class SharedOwnedObserverGrailsPlugin { def version = '1.0' }"), null);
            final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
            observers.put(left, List.of(shared));
            observers.put(right, List.of(shared));
            final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
                () -> fanoutManager(observers, new String[0], left, right, shared))
                .dispatch(List.of(helper), Map.of(), (type, plugin) -> false);

            assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
            assertEquals(1, rightEvents.size(), () -> "owning watcher recorded " + rightEvents);
            final Map<?, ?> event = (Map<?, ?>) rightEvents.getFirst();
            assertSame(rightApplication, event.get("application"));
            assertSame(rightContext, event.get("ctx"));
        }
    }

    @Test
    void watcherFailureSkipsRemainingObservers() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy").toAbsolutePath().normalize();
        final String watched = helper.toFile().getAbsolutePath();
        final List<Object> pendingEvents = new ArrayList<>();
        final GrailsPlugin already = eventPlugin("already", null, new ArrayList<>(), true);
        final GrailsPlugin pending = eventPlugin("pending", null, pendingEvents, true);
        final GrailsPlugin watcher = (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "watcher";
                case "isEnabled" -> true;
                case "getInstance" -> pluginInstance("watcher");
                case "hasInterestInChange" -> watched.equals(args[0]);
                case "notifyOfEvent" -> {
                    throw new IllegalStateException("watcher exploded");
                }
                case "toString" -> "watcher";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
        final Map<GrailsPlugin, List<GrailsPlugin>> observers = new IdentityHashMap<>();
        observers.put(watcher, List.of(already, pending));
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(observers, watcher, already, pending))
            .dispatch(List.of(helper), Map.of(), (type, plugin) -> plugin == already);

        assertFalse(dispatch.result().successful());
        assertEquals(0, dispatch.result().completedCount());
        assertTrue(pendingEvents.isEmpty(), () -> "observe-only plugin ran after watcher failure: " + pendingEvents);
        assertTrue(dispatch.result().failures().getFirst().contains("watcher exploded"),
            dispatch.result().failures()::toString);
    }

    @Test
    void disabledControllersOwnerDoesNotNotifyEnabledObservers() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final GrailsPlugin controllers = eventPlugin("controllers", null, controllerEvents, false);
        final GrailsPlugin observer = eventPlugin("observer", null, observerEvents, true);
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(List.of(observer), controllers, observer))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertTrue(dispatch.result().successful(), () -> String.join("; ", dispatch.result().failures()));
        assertEquals(0, dispatch.result().completedCount());
        assertTrue(observerEvents.isEmpty(), () -> "disabled owner notified an observer: " + observerEvents);
        assertTrue(controllerEvents.isEmpty(), () -> "controllers plugin was invoked: " + controllerEvents);
    }

    @Test
    void controllersOwnerEnablementFailureFailsTheDispatch() {
        final Path controller = Path.of("grails-app/controllers/demo/BookController.groovy").toAbsolutePath().normalize();
        final List<Object> controllerEvents = new ArrayList<>();
        final List<Object> observerEvents = new ArrayList<>();
        final GrailsPlugin observer = eventPlugin("observer", null, observerEvents, true);
        final GrailsPlugin controllers = (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "controllers";
                case "isEnabled" -> throw new IllegalStateException("enabled unreadable");
                case "getInstance" -> pluginInstance("controllers");
                case "hasInterestInChange" -> false;
                case "notifyOfEvent" -> {
                    controllerEvents.add(args == null ? "invoked" : args[args.length - 1]);
                    yield null;
                }
                case "toString" -> "controllers";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
        final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(
            () -> manager(List.of(observer), controllers, observer))
            .dispatch(List.of(controller), Map.of(controller, ObserveOnlyController.class), (type, plugin) -> false);

        assertFalse(dispatch.result().successful());
        assertEquals(0, dispatch.result().completedCount());
        assertTrue(observerEvents.isEmpty(), () -> "enablement failure still notified an observer: " + observerEvents);
        assertTrue(controllerEvents.isEmpty(), () -> "controllers plugin was invoked: " + controllerEvents);
        assertTrue(dispatch.result().failures().getFirst().contains("enabled"), dispatch.result().failures()::toString);
    }

    @Test
    void inPlaceRebuildPluginFailureRequiresRecovery() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy");
        final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(), recordingRuntime(new ArrayList<>()), sources -> List.of(),
            new GrailsContextReplacement() {
                @Override
                public com.triumphinteractive.reload.engine.RebuildOutcome replace(final List<Path> sources) {
                    throw new AssertionError("not a context replacement");
                }
            }, new GrailsPluginChangeBridge(() -> manager(plugin(
                watchPattern(helper.toAbsolutePath().getParent(), "groovy"), new ArrayList<>(), true, null))));

        assertTrue(handler.replace(List.of(helper)).recoveryRequired(), "plugin mutation must not be recoverable by bytes alone");
    }

    @Test
    void checkedGroovyCallbackFailureRetainsAttemptedDelivery(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve("app.css");
        Files.writeString(source, "v2");
        try (GroovyClassLoader loader = new GroovyClassLoader(getClass().getClassLoader())) {
            final Class<?> descriptor = loader.parseClass("""
                class CheckedGrailsPlugin {
                    def version = '1.0'
                    def onChange = { event -> throw new IOException('checked callback failure') }
                }
                """);
            final GrailsPlugin concrete = new DefaultGrailsPlugin(descriptor, null) {
                @Override
                public boolean hasInterestInChange(final String path) {
                    return true;
                }
            };
            final GrailsPluginChangeBridge.Dispatch dispatch = new GrailsPluginChangeBridge(() -> manager(concrete))
                .dispatch(List.of(source), List.of());

            assertFalse(dispatch.result().successful());
            assertTrue(dispatch.result().failures().getFirst().contains("checked callback failure"));
            assertFalse(dispatch.renotifyAfterRollback().successful(), "attempted delivery must not be lost");
        }
    }

    @Test
    void rollbackCannotChangeIdentityOfAPathKeyedPlugin(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve("src/app.css");
        final Path output = directory.resolve("output/app.css");
        Files.createDirectories(source.getParent());
        Files.createDirectories(output.getParent());
        Files.writeString(source, "v2");
        Files.writeString(output, "v1");
        final Map<Path, String> cache = new HashMap<>();
        cache.put(source, "v1");
        final GrailsPlugin plugin = (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(), new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "path-keyed";
                case "hasInterestInChange" -> true;
                case "notifyOfEvent" -> {
                    final FileSystemResource resource = (FileSystemResource) args[1];
                    cache.put(resource.getFile().toPath(), resource.getContentAsString(StandardCharsets.UTF_8));
                    if (resource.getFile().toPath().equals(source)) {
                        throw new IllegalStateException("reject v2");
                    }
                    yield null;
                }
                default -> defaultValue(method.getReturnType());
            });
        final EvictionOutcome outcome = new GrailsResourceEvictionHandler(recordingRuntime(new ArrayList<>()),
            copyingPublisher(source, output), new GrailsPluginChangeBridge(() -> manager(plugin))).evict(List.of(source));

        assertFalse(outcome.success());
        assertTrue(outcome.terminal(), "identity-changing replay leaves original cache key at " + cache.get(source));
        assertFalse(cache.containsKey(output), "must not invent a second plugin resource identity");
    }

    @Test
    void loadedNonArtefactFallbackUsesTheLoadedClass() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy");
        final AtomicReference<Object> eventSource = new AtomicReference<>();
        final GrailsPlugin plugin = (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(), new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "class-watcher";
                case "hasInterestInChange" -> true;
                case "notifyOfEvent" -> { eventSource.set(args[1]); yield null; }
                default -> defaultValue(method.getReturnType());
            });
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), new DefaultGrailsRuntime(
                configApplication(new PropertySourcesConfig(), new ArrayList<>()), manager()),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                helper, GrailsArtefactType.OTHER, String.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(plugin)));

        assertTrue(handler.afterRedefinition(List.of(helper)).success());
        assertSame(String.class, eventSource.get());
    }

    @AfterEach
    void resetAttachGate() {
        GrailsReloadAttacher.resetForTests();
        System.clearProperty("triumph.reload.attach");
        System.clearProperty("triumph.reload.source-roots");
        System.clearProperty("triumph.reload.output-directory");
        System.clearProperty("triumph.reload.resource-output-directory");
        System.clearProperty("triumph.reload.application-main-class");
        System.clearProperty("triumph.reload.poll-interval-ms");
        System.clearProperty("triumph.reload.quiet-period-ms");
    }

    @Test
    void skipsArtefactsTriumphAlreadyRefreshesAndReportsPluginFailures() {
        final List<String> events = new ArrayList<>();
        final GrailsPluginChangeBridge bridge = new GrailsPluginChangeBridge(
            () -> manager(plugin("file:./src/main/resources/watched/**/*.css", events, true, null)));

        final GrailsOperationResult skipped = bridge.notifyPublished(List.of(
            Path.of("grails-app/controllers/demo/BookController.groovy"),
            Path.of("grails-app/views/book/show.gsp"),
            Path.of("grails-app/i18n/messages.properties")));

        assertTrue(skipped.successful(), skipped::toString);
        assertEquals(0, skipped.completedCount(), skipped::toString);
        assertTrue(events.isEmpty(), events::toString);

        final GrailsOperationResult failed = bridge.notifyPublished(List.of(
            Path.of("src/main/resources/watched/app.css")));
        assertFalse(failed.successful());
        assertTrue(failed.failures().getFirst().contains("plugin refresh exploded"), failed.failures().toString());
        assertEquals(List.of("onChange:app.css"), events);
    }

    @Test
    void doesNotNotifyTheOwningArtefactPluginAgainAfterRedefinition() {
        final List<String> events = new ArrayList<>();
        final List<String> runtimeCalls = new ArrayList<>();
        final GrailsPlugin owner = plugin(
            "file:./grails-app/controllers/**/*Controller.groovy", events, true, null);
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            recordingRuntime(runtimeCalls, owner),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, OwnedController.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(owner)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(
            Path.of("grails-app/controllers/demo/BookController.groovy")));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtimeCalls.isEmpty(), runtimeCalls::toString);
        assertTrue(events.isEmpty(), events::toString);
    }

    @Test
    void attachedEngineNotifiesAMatchingPluginAfterPublication(@TempDir final Path temporaryDirectory) throws Exception {
        final Path resources = temporaryDirectory.resolve("src/main/resources");
        final Path watched = resources.resolve("watched/app.css");
        final Path unrelated = resources.resolve("other/app.css");
        final Path classes = temporaryDirectory.resolve("build/classes/groovy/main");
        final Path resourceOutput = temporaryDirectory.resolve("build/resources/main");
        Files.createDirectories(watched.getParent());
        Files.createDirectories(unrelated.getParent());
        Files.createDirectories(classes);
        Files.createDirectories(resourceOutput);
        Files.writeString(watched, "v1", StandardCharsets.UTF_8);
        Files.writeString(unrelated, "other", StandardCharsets.UTF_8);
        final List<String> events = new ArrayList<>();
        final AtomicReference<String> publishedDuringEvent = new AtomicReference<>();
        final String pattern = "file:" + resources.resolve("watched").toAbsolutePath().normalize()
            .toString().replace('\\', '/') + "/**/*.css";
        final GrailsPluginManager manager = manager(plugin(pattern, events, false, publishedDuringEvent));
        configureAttach(resources, classes, resourceOutput);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton(GrailsPluginManager.BEAN_NAME, manager);
            context.refresh();
            final Optional<ReloadEngine> engine = GrailsReloadAttacher.attachIfConfigured(
                context, new String[0], false, () -> { });
            assertTrue(engine.isPresent());
            try {
                Files.writeString(watched, "v2", StandardCharsets.UTF_8);
                final Path published = resourceOutput.resolve("watched/app.css");
                final ReloadOutcome matched = engine.get().reloadNow(List.of(watched));
                final ReloadOutcome ignored = engine.get().reloadNow(List.of(unrelated));

                assertTrue(matched.applied(), matched::detail);
                assertEquals("v2", publishedDuringEvent.get());
                assertEquals("v2", Files.readString(published));
                assertEquals(List.of("onChange:" + watched.toAbsolutePath().normalize().getFileName()), events);
                assertTrue(ignored.applied(), ignored::detail);
                assertEquals(1, events.size());
            } finally {
                engine.get().close();
            }
        }
    }

    @Test
    void attachedEngineDoesNotReportAppliedWhenPluginRefreshFails(@TempDir final Path temporaryDirectory) throws Exception {
        final Path resources = temporaryDirectory.resolve("src/main/resources");
        final Path watched = resources.resolve("watched/app.css");
        final Path classes = temporaryDirectory.resolve("build/classes/groovy/main");
        final Path resourceOutput = temporaryDirectory.resolve("build/resources/main");
        Files.createDirectories(watched.getParent());
        Files.createDirectories(classes);
        Files.createDirectories(resourceOutput);
        Files.writeString(watched, "v2", StandardCharsets.UTF_8);
        final Path published = resourceOutput.resolve("watched/app.css");
        final AtomicReference<String> pluginCache = new AtomicReference<>("unset");
        final GrailsPluginManager manager = manager(cachingPlugin(
            "evidence", watchPattern(watched.getParent(), "css"), published, pluginCache, "v2"::equals));
        configureAttach(resources, classes, resourceOutput);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton(GrailsPluginManager.BEAN_NAME, manager);
            context.refresh();
            final Optional<ReloadEngine> engine = GrailsReloadAttacher.attachIfConfigured(
                context, new String[0], false, () -> { });
            assertTrue(engine.isPresent());
            try {
                final IllegalStateException failure = assertThrows(
                    IllegalStateException.class, () -> engine.get().reloadNow(List.of(watched)));

                assertTrue(failure.getMessage().contains("plugin cache rejected v2"), failure::getMessage);
                assertFalse(Files.exists(published));
                assertFalse(engine.get().isRunning());
                assertEquals("v2", pluginCache.get());
                assertThrows(IllegalStateException.class, () -> engine.get().reloadNow(List.of(watched)));
            } finally {
                engine.get().close();
            }
        }
    }

    @Test
    void rollbackWithChangedResourceIdentityIsTerminal(@TempDir final Path temporaryDirectory)
        throws Exception {
        final Path source = temporaryDirectory.resolve("src/main/resources/watched/app.css");
        final Path published = temporaryDirectory.resolve("build/resources/main/watched/app.css");
        Files.createDirectories(source.getParent());
        Files.createDirectories(published.getParent());
        Files.writeString(published, "v1", StandardCharsets.UTF_8);
        Files.writeString(source, "v2", StandardCharsets.UTF_8);
        final String pattern = watchPattern(source.getParent(), "css");
        final AtomicReference<String> first = new AtomicReference<>("v1");
        final AtomicReference<String> second = new AtomicReference<>("v1");
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            recordingRuntime(new ArrayList<>()),
            copyingPublisher(source, published),
            new GrailsPluginChangeBridge(() -> manager(
                cachingPlugin("first", pattern, published, first, content -> false),
                cachingPlugin("second", pattern, published, second, "v2"::equals))));

        final EvictionOutcome outcome = handler.evict(List.of(source));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("plugin cache rejected v2"), outcome::detail);
        assertEquals("v1", Files.readString(published));
        assertEquals("v2", first.get());
        assertEquals("v2", second.get());
    }

    @Test
    void failedPluginRenotificationAfterRollbackIsTerminal(@TempDir final Path temporaryDirectory) throws Exception {
        final Path source = temporaryDirectory.resolve("src/main/resources/watched/app.css");
        final Path published = temporaryDirectory.resolve("build/resources/main/watched/app.css");
        Files.createDirectories(source.getParent());
        Files.createDirectories(published.getParent());
        Files.writeString(published, "v1", StandardCharsets.UTF_8);
        Files.writeString(source, "v2", StandardCharsets.UTF_8);
        final AtomicReference<String> cache = new AtomicReference<>("v1");
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            recordingRuntime(new ArrayList<>()),
            copyingPublisher(source, published),
            new GrailsPluginChangeBridge(() -> manager(cachingPlugin(
                "stuck", watchPattern(source.getParent(), "css"), published, cache, content -> true))));

        final EvictionOutcome outcome = handler.evict(List.of(source));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("re-notification after rollback failed"), outcome::detail);
        assertEquals("v1", Files.readString(published));
    }

    @Test
    void rollbackDoesNotReplayRejectedSourceOrChangeItsIdentity(@TempDir final Path directory) throws Exception {
        final Path resources = directory.resolve("src/main/resources");
        final Path output = directory.resolve("build/resources/main");
        final Path source = resources.resolve("watched/app.css");
        final Path published = output.resolve("watched/app.css");
        Files.createDirectories(source.getParent());
        Files.createDirectories(published.getParent());
        Files.writeString(source, "v2");
        Files.writeString(published, "v1");
        final AtomicReference<String> cache = new AtomicReference<>("v1");
        final List<Path> eventSources = new ArrayList<>();
        final GrailsPlugin plugin = eventSourceCachingPlugin(source, cache, eventSources);
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            recordingRuntime(new ArrayList<>()),
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(resources, output))),
            new GrailsPluginChangeBridge(() -> manager(plugin)));

        final EvictionOutcome outcome = handler.evict(List.of(source));

        assertFalse(outcome.success(), outcome::detail);
        assertEquals("v1", Files.readString(published));
        assertEquals("v2", Files.readString(source));
        assertEquals("v2", cache.get());
        assertTrue(outcome.terminal(), outcome::detail);
        assertEquals(List.of(source), eventSources);
    }

    @Test
    void rollbackWithoutKnownRuntimeRepresentationIsTerminal(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve("watched/app.css");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "v2");
        final AtomicReference<String> cache = new AtomicReference<>("v1");
        final List<Path> eventSources = new ArrayList<>();
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            recordingRuntime(new ArrayList<>()), paths -> ResourcePublisher.PublishedResources.none(),
            new GrailsPluginChangeBridge(() -> manager(eventSourceCachingPlugin(source, cache, eventSources))));

        final EvictionOutcome outcome = handler.evict(List.of(source));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.terminal(), outcome::detail);
        assertEquals(List.of(source), eventSources, "must not replay rejected source bytes");
    }

    @Test
    void loadedNonArtefactStillNotifiesWatchedResourcePlugin() {
        final Path helper = Path.of("src/main/groovy/demo/Helper.groovy");
        final List<String> events = new ArrayList<>();
        final GrailsApplication application = configApplication(new PropertySourcesConfig(), new ArrayList<>());
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(), new DefaultGrailsRuntime(application, manager()),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                helper, GrailsArtefactType.OTHER, String.class, false, false)),
            new GrailsPluginChangeBridge(() -> manager(plugin(
                watchPattern(helper.toAbsolutePath().getParent(), "groovy"), events, false, null))));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(helper));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals(List.of("onChange:String"), events);
    }

    private static GrailsPlugin eventSourceCachingPlugin(
        final Path source, final AtomicReference<String> cache, final List<Path> eventSources
    ) {
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(), new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "source-reader";
                case "hasInterestInChange" -> source.toString().equals(args[0]);
                case "notifyOfEvent" -> {
                    final FileSystemResource resource = (FileSystemResource) args[1];
                    eventSources.add(resource.getFile().toPath());
                    final String content = resource.getContentAsString(StandardCharsets.UTF_8);
                    cache.set(content);
                    if (eventSources.size() == 1) {
                        throw new IllegalStateException("reject first generation " + content);
                    }
                    yield null;
                }
                default -> defaultValue(method.getReturnType());
            });
    }

    @Test
    void doesNotResendAPluginDefinedArtefactTheSequencerAlreadyInformed() {
        final List<String> events = new ArrayList<>();
        final List<String> runtimeCalls = new ArrayList<>();
        final Path job = Path.of("grails-app/jobs/demo/ReportJob.groovy");
        final Path unloaded = Path.of("grails-app/jobs/demo/Helper.groovy");
        final GrailsPlugin owner = plugin(watchPattern(job.toAbsolutePath().getParent(), "groovy"), events, false, null);
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            recordingRuntime(runtimeCalls, owner),
            sources -> List.of(
                new GrailsRefreshSequencer.ChangedArtefact(job, GrailsArtefactType.OTHER, String.class, false, false),
                new GrailsRefreshSequencer.ChangedArtefact(unloaded, GrailsArtefactType.OTHER, null, false, false)),
            new GrailsPluginChangeBridge(() -> manager(owner)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(job, unloaded));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals(List.of("inform:String", "remove:String"), runtimeCalls);
        assertEquals(List.of("onChange:Helper.groovy"), events);
    }

    @Test
    void applicationConfigChangeDeliversTheUpdatedLiveConfig(@TempDir final Path temporaryDirectory) throws Exception {
        final Path applicationGroovy = temporaryDirectory.resolve("grails-app/conf/application.groovy");
        Files.createDirectories(applicationGroovy.getParent());
        Files.writeString(applicationGroovy, "demo { greeting = 'v2' }\n", StandardCharsets.UTF_8);
        final Config liveConfig = new PropertySourcesConfig();
        final List<String> calls = new ArrayList<>();
        final AtomicReference<Object> eventSource = new AtomicReference<>();
        final AtomicReference<String> greetingDuringEvent = new AtomicReference<>();
        final GrailsPluginChangeBridge bridge = new GrailsPluginChangeBridge(
            () -> manager(configPlugin(calls, eventSource, greetingDuringEvent, false)),
            () -> configApplication(liveConfig, calls));

        final GrailsOperationResult result = bridge.notifyPublished(List.of(applicationGroovy));

        assertTrue(result.successful(), result::toString);
        assertSame(liveConfig, eventSource.get());
        assertEquals("v2", greetingDuringEvent.get());
        assertEquals(List.of("configChanged", "notify:" + GrailsPlugin.EVENT_ON_CONFIG_CHANGE), calls);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void rebuiltApplicationConfigNotifiesReplacementPluginsWithItsLiveConfig(final boolean reject) {
        final List<String> calls = new ArrayList<>();
        final AtomicReference<Object> eventSource = new AtomicReference<>();
        final AtomicReference<String> greeting = new AtomicReference<>();
        final Config liveConfig = new PropertySourcesConfig();
        liveConfig.merge(Map.of("demo.greeting", "replacement-live-value"));
        final AtomicReference<GrailsApplication> active = new AtomicReference<>(
            configApplication(new PropertySourcesConfig(), calls));
        final AtomicReference<GrailsPluginManager> activePlugins = new AtomicReference<>(manager());
        final var replacement = new GrailsContextReplacement() {
            @Override
            public com.triumphinteractive.reload.engine.RebuildOutcome replace(final List<Path> changed) {
                active.set(configApplication(liveConfig, calls));
                activePlugins.set(manager(configPlugin(calls, eventSource, greeting, reject)));
                return com.triumphinteractive.reload.engine.RebuildOutcome.success(java.time.Duration.ZERO, "replaced");
            }
        };
        final var handler = new GrailsContextRebuildHandler(new GrailsRefreshSequencer(), recordingRuntime(calls),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(sources.getFirst(), GrailsArtefactType.OTHER,
                null, true, false)), replacement, new GrailsPluginChangeBridge(activePlugins::get, active::get));

        final var result = handler.replace(List.of(Path.of("grails-app/conf/application.groovy")));

        assertSame(liveConfig, eventSource.get(), "replacement config must be delivered without reparsing edited source");
        assertEquals("replacement-live-value", greeting.get());
        assertEquals(List.of("notify:" + GrailsPlugin.EVENT_ON_CONFIG_CHANGE), calls);
        assertEquals(!reject, result.outcome().success());
        assertEquals(reject, result.recoveryRequired());
    }

    @Test
    void jsonOnlyViewsReachPluginWithoutAGspCache(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve("grails-app/views/book/show.gson");
        final Path output = directory.resolve("output/show.gson");
        Files.createDirectories(source.getParent());
        Files.createDirectories(output.getParent());
        Files.writeString(source, "v2");
        Files.writeString(output, "v1");
        final List<String> events = new ArrayList<>();
        final AtomicReference<String> published = new AtomicReference<>();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final GrailsApplication application = (GrailsApplication) Proxy.newProxyInstance(
                GrailsApplication.class.getClassLoader(), new Class<?>[] {GrailsApplication.class},
                (proxy, method, args) -> method.getName().equals("getMainContext") ? context : defaultValue(method.getReturnType()));
            final GrailsRuntime noGspCaches = new DefaultGrailsRuntime(application, manager());
            assertEquals(GrailsOperationResult.completed(0), noGspCaches.evictTemplateCaches());
            final var handler = new GrailsResourceEvictionHandler(noGspCaches, copyingPublisher(source, output),
                new GrailsPluginChangeBridge(() -> manager(plugin(watchPattern(source.getParent(), "gson"), events,
                    false, published))));

            final var result = handler.evict(List.of(source));

            assertTrue(result.success(), result::detail);
            assertEquals(List.of("onChange:show.gson"), events);
            assertEquals("v2", Files.readString(output));
            assertEquals("v2", published.get());
            final var gspResult = handler.evict(List.of(source, source.resolveSibling("show.gsp")));
            assertFalse(gspResult.success(), gspResult::detail);
            assertTrue(gspResult.detail().contains("no owning cache"), gspResult::detail);
            assertEquals(1, events.size(), "missing GSP owner must reject before plugin dispatch");
        }
    }

    @Test
    void replacementConfigCallbackFailureRecoversThePreviousLoader(@TempDir final Path output) throws Exception {
        final Path published = output.resolve("application.groovy");
        Files.writeString(published, "previous");
        final var calls = new ArrayList<String>();
        final var eventSource = new AtomicReference<Object>();
        final var greeting = new AtomicReference<String>();
        final var generation = new java.util.concurrent.atomic.AtomicInteger();
        final var serving = new AnnotationConfigApplicationContext();
        serving.refresh();
        final var active = new AtomicReference<org.springframework.context.ConfigurableApplicationContext>(serving);
        try (var rebuilder = new GrailsContextRebuilder(active, "example.Application", List.of(output),
            getClass().getClassLoader(), java.util.Set.of("example."), new String[0],
            (name, loader, outputs, sources) -> arguments -> {
                final var candidate = new AnnotationConfigApplicationContext();
                final var config = new PropertySourcesConfig();
                config.merge(Map.of("demo.greeting", Files.readString(published)));
                candidate.getBeanFactory().registerSingleton("grailsApplication", configApplication(config, calls));
                candidate.getBeanFactory().registerSingleton("pluginManager", manager(configPlugin(calls, eventSource,
                    greeting, generation.incrementAndGet() == 2)));
                candidate.refresh();
                return candidate;
            })) {
            assertTrue(rebuilder.replacePhase(List.of()).outcome().success());
            final ClassLoader previousLoader = rebuilder.activeClassLoader();
            final var handler = new GrailsContextRebuildHandler(new GrailsRefreshSequencer(), recordingRuntime(calls),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(sources.getFirst(), GrailsArtefactType.OTHER,
                    null, true, false)), rebuilder, new GrailsPluginChangeBridge(
                        () -> active.get().getBean(GrailsPluginManager.class),
                        () -> active.get().getBean(GrailsApplication.class)));
            final var sources = List.of(Path.of("grails-app/conf/application.groovy"));
            Files.writeString(published, "rejected");

            final var failed = handler.replace(sources);

            assertFalse(failed.outcome().success());
            assertTrue(failed.recoveryRequired(), failed.outcome()::detail);
            assertTrue(failed.outcome().detail().contains("onConfigChange"), failed.outcome()::detail);
            assertEquals("rejected", greeting.get());
            assertFalse(active.get().isActive(), "failed replacement must be closed");
            assertSame(previousLoader, rebuilder.activeClassLoader());
            org.junit.jupiter.api.Assertions.assertNotNull(previousLoader.getResource("application.groovy"),
                "previous loader must remain open for rollback recovery");
            Files.writeString(published, "previous");

            final var recovered = handler.recover(sources);

            assertTrue(recovered.success(), recovered::detail);
            assertTrue(active.get().isActive());
            assertSame(previousLoader, rebuilder.activeClassLoader());
            assertEquals("previous", active.get().getBean(GrailsApplication.class).getConfig()
                .getProperty("demo.greeting", String.class));
        } finally {
            active.get().close();
            serving.close();
        }
    }

    @Test
    void mergedApplicationConfigCannotBeRestoredByRenotification(@TempDir final Path temporaryDirectory)
        throws Exception {
        final Path applicationGroovy = temporaryDirectory.resolve("grails-app/conf/application.groovy");
        Files.createDirectories(applicationGroovy.getParent());
        Files.writeString(applicationGroovy, "demo { greeting = 'v2' }\n", StandardCharsets.UTF_8);
        final Config liveConfig = new PropertySourcesConfig();
        final List<String> calls = new ArrayList<>();
        final GrailsPluginChangeBridge bridge = new GrailsPluginChangeBridge(
            () -> manager(configPlugin(calls, new AtomicReference<>(), new AtomicReference<>(), true)),
            () -> configApplication(liveConfig, calls));

        final GrailsPluginChangeBridge.Dispatch dispatch = bridge.dispatch(List.of(applicationGroovy), List.of());
        final GrailsOperationResult restored = dispatch.renotifyAfterRollback();

        assertFalse(dispatch.result().successful());
        assertTrue(dispatch.result().failures().getFirst().contains("config plugin exploded"),
            dispatch.result().failures().toString());
        assertFalse(restored.successful());
        assertTrue(restored.failures().getFirst().contains("cannot be reverted in place"),
            restored.failures().toString());
    }

    private static GrailsApplication configApplication(final Config liveConfig, final List<String> calls) {
        return (GrailsApplication) Proxy.newProxyInstance(
            GrailsApplication.class.getClassLoader(),
            new Class<?>[] {GrailsApplication.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getConfig" -> liveConfig;
                case "configChanged" -> {
                    calls.add("configChanged");
                    yield null;
                }
                case "toString" -> "test-grails-application";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsPlugin configPlugin(
        final List<String> calls,
        final AtomicReference<Object> eventSource,
        final AtomicReference<String> greetingDuringEvent,
        final boolean fails
    ) {
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "config-evidence";
                case "notifyOfEvent" -> {
                    calls.add("notify:" + args[0]);
                    eventSource.set(args[1]);
                    greetingDuringEvent.set(args[1] instanceof Config config
                        ? config.getProperty("demo.greeting", String.class) : null);
                    if (fails) {
                        throw new IllegalStateException("config plugin exploded");
                    }
                    yield null;
                }
                case "toString" -> "config-evidence-plugin";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GroovyObject pluginInstance(final String name) {
        return (GroovyObject) Proxy.newProxyInstance(
            GroovyObject.class.getClassLoader(),
            new Class<?>[] {GroovyObject.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "toString" -> name + "-instance";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> null;
            });
    }

    private static String watchPattern(final Path directory, final String extension) {
        return "file:" + directory.toAbsolutePath().normalize().toString().replace('\\', '/') + "/**/*." + extension;
    }

    private static GrailsPlugin cachingPlugin(
        final String name,
        final String watchedResources,
        final Path published,
        final AtomicReference<String> cache,
        final Predicate<String> rejects
    ) {
        final List<WatchPattern> patterns = new WatchPatternParser().getWatchPatterns(List.of(watchedResources));
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "hasInterestInChange" -> patterns.stream().anyMatch(pattern -> pattern.matchesPath((String) args[0]));
                case "notifyOfEvent" -> {
                    final String content = Files.exists(published) ? Files.readString(published) : null;
                    cache.set(content);
                    if (rejects.test(content)) {
                        throw new IllegalStateException("plugin cache rejected " + content);
                    }
                    yield null;
                }
                case "toString" -> name + "-plugin";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static ResourcePublisher copyingPublisher(final Path source, final Path published) {
        return changedPaths -> {
            final byte[] previous = Files.readAllBytes(published);
            Files.copy(source, published, StandardCopyOption.REPLACE_EXISTING);
            return new ResourcePublisher.PublishedResources() {
                @Override
                public void commit() {
                }

                @Override
                public void rollback() throws IOException {
                    Files.write(published, previous);
                }

                @Override
                public Optional<Path> restoredResource(final Path changedSource) {
                    return source.toAbsolutePath().normalize().equals(changedSource.toAbsolutePath().normalize())
                        ? Optional.of(published) : Optional.empty();
                }
            };
        };
    }

    private static void configureAttach(final Path resources, final Path classes, final Path resourceOutput) {
        System.setProperty("triumph.reload.attach", "auto");
        System.setProperty("triumph.reload.source-roots", resources.toString());
        System.setProperty("triumph.reload.output-directory", classes.toString());
        System.setProperty("triumph.reload.resource-output-directory", resourceOutput.toString());
        System.setProperty("triumph.reload.application-main-class", "example.Application");
        System.setProperty("triumph.reload.poll-interval-ms", "600000");
        System.setProperty("triumph.reload.quiet-period-ms", "600000");
    }

    private static GrailsPluginManager manager(final GrailsPlugin... plugins) {
        return manager(List.of(), plugins);
    }

    private static GrailsPluginManager manager(final List<GrailsPlugin> observers, final GrailsPlugin... plugins) {
        return (GrailsPluginManager) Proxy.newProxyInstance(
            GrailsPluginManager.class.getClassLoader(),
            new Class<?>[] {GrailsPluginManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getAllPlugins" -> plugins.clone();
                case "getPluginObservers" -> observers;
                case "isShutdown" -> false;
                case "isInitialised" -> true;
                case "toString" -> "test-plugin-manager";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsPluginManager manager(
        final Map<GrailsPlugin, List<GrailsPlugin>> observersByPlugin, final GrailsPlugin... plugins
    ) {
        return (GrailsPluginManager) Proxy.newProxyInstance(
            GrailsPluginManager.class.getClassLoader(),
            new Class<?>[] {GrailsPluginManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getAllPlugins" -> plugins.clone();
                case "getPluginObservers" -> {
                    if (args == null || args.length == 0 || !(args[0] instanceof GrailsPlugin plugin)) {
                        yield List.of();
                    }
                    final List<GrailsPlugin> observers = observersByPlugin.get(plugin);
                    yield observers == null ? List.of() : observers;
                }
                case "isShutdown" -> false;
                case "isInitialised" -> true;
                case "toString" -> "per-plugin-manager";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    @SuppressWarnings("unchecked")
    private static GrailsPluginManager fanoutManager(
        final Map<GrailsPlugin, List<GrailsPlugin>> observersByPlugin,
        final String[] activeProfiles,
        final DefaultGrailsPlugin... plugins
    ) {
        final Map<String, GrailsPlugin> byName = new HashMap<>();
        for (final DefaultGrailsPlugin plugin : plugins) {
            byName.put(plugin.getName(), plugin);
        }
        final GrailsPluginManager manager = (GrailsPluginManager) Proxy.newProxyInstance(
            GrailsPluginManager.class.getClassLoader(),
            new Class<?>[] {GrailsPluginManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getAllPlugins" -> plugins.clone();
                case "getPluginObservers" -> {
                    if (args == null || args.length == 0 || !(args[0] instanceof final GrailsPlugin plugin)) {
                        yield List.of();
                    }
                    final List<GrailsPlugin> observers = observersByPlugin.get(plugin);
                    yield observers == null ? List.of() : observers;
                }
                case "informObservers" -> {
                    if (args == null || args.length < 2 || !(args[0] instanceof final String name)
                        || !(args[1] instanceof final Map<?, ?> event)) {
                        yield null;
                    }
                    final GrailsPlugin plugin = byName.get(name);
                    if (plugin != null && plugin.isEnabled(activeProfiles)) {
                        final List<GrailsPlugin> observers = observersByPlugin.get(plugin);
                        if (observers != null) {
                            for (final GrailsPlugin observer : observers) {
                                if (observer.isEnabled(activeProfiles)) {
                                    observer.notifyOfEvent((Map<Object, Object>) event);
                                }
                            }
                        }
                    }
                    yield null;
                }
                case "isShutdown" -> false;
                case "isInitialised" -> true;
                case "toString" -> "fanout-plugin-manager";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
        for (final DefaultGrailsPlugin plugin : plugins) {
            plugin.setManager(manager);
        }
        return manager;
    }

    private static GrailsPlugin nestedObserver(final String name, final List<Object> events) {
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isEnabled" -> true;
                case "hasInterestInChange" -> false;
                case "notifyOfEvent" -> {
                    if (args != null && args.length == 1) {
                        events.add(args[0]);
                    } else if (args != null && args.length == 2) {
                        events.add(args[1]);
                    }
                    yield args != null && args.length == 2 ? Map.of() : null;
                }
                case "toString" -> name;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsPlugin forwardingObserver(
        final String name,
        final List<Object> events,
        final GrailsPlugin nested
    ) {
        return forwardingObserver(name, null, events, nested);
    }

    private static GrailsPlugin forwardingObserver(
        final String name,
        final String watchedResources,
        final List<Object> events,
        final GrailsPlugin nested
    ) {
        final List<WatchPattern> patterns = watchedResources == null
            ? List.of()
            : new WatchPatternParser().getWatchPatterns(List.of(watchedResources));
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isEnabled" -> true;
                case "hasInterestInChange" -> patterns.stream()
                    .anyMatch(pattern -> pattern.matchesPath((String) args[0]));
                case "notifyOfEvent" -> {
                    if (args != null && args.length == 1 && args[0] instanceof Map<?, ?> event) {
                        events.add(event);
                    } else if (args != null && args.length == 2) {
                        events.add(args[1]);
                        nested.notifyOfEvent(Map.of("plugin", proxy, "source", args[1]));
                    }
                    yield args != null && args.length == 2 ? Map.of() : null;
                }
                case "toString" -> name;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsApplication applicationProxy(final AnnotationConfigApplicationContext context) {
        return (GrailsApplication) Proxy.newProxyInstance(
            GrailsApplication.class.getClassLoader(),
            new Class<?>[] {GrailsApplication.class},
            (proxy, method, args) -> "getMainContext".equals(method.getName())
                ? context : defaultValue(method.getReturnType()));
    }

    private static GrailsPlugin profileWatcher(
        final String name,
        final String watched,
        final boolean enabledForDev,
        final List<Object> events
    ) {
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isEnabled" -> {
                    if (args == null || args.length != 1 || !(args[0] instanceof String[] profiles)) {
                        yield !enabledForDev;
                    }
                    boolean dev = false;
                    for (final String profile : profiles) {
                        if ("dev".equals(profile)) {
                            dev = true;
                        }
                    }
                    yield dev == enabledForDev;
                }
                case "getInstance" -> pluginInstance(name);
                case "hasInterestInChange" -> watched.equals(args[0]);
                case "notifyOfEvent" -> {
                    if (args != null && args.length == 1 && args[0] instanceof Map<?, ?> event) {
                        events.add(event);
                    } else if (args != null && args.length == 2) {
                        events.add(args[1]);
                    }
                    yield args != null && args.length == 2 ? Map.of() : null;
                }
                case "toString" -> name;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsPlugin profileEnabledObserver(final String name, final List<Object> events) {
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isEnabled" -> {
                    if (args == null || args.length != 1 || !(args[0] instanceof String[] profiles)) {
                        yield false;
                    }
                    boolean dev = false;
                    for (final String profile : profiles) {
                        if ("dev".equals(profile)) {
                            dev = true;
                        }
                    }
                    yield dev;
                }
                case "hasInterestInChange" -> false;
                case "getInstance" -> pluginInstance(name);
                case "notifyOfEvent" -> {
                    if (args != null && args.length == 1 && args[0] instanceof Map<?, ?> event) {
                        events.add(event);
                    } else if (args != null && args.length == 2) {
                        events.add(args[1]);
                    }
                    yield args != null && args.length == 2 ? Map.of() : null;
                }
                case "toString" -> name;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsPlugin eventPlugin(
        final String name,
        final String watchedResources,
        final List<Object> events,
        final boolean enabled
    ) {
        final List<WatchPattern> patterns = watchedResources == null
            ? List.of()
            : new WatchPatternParser().getWatchPatterns(List.of(watchedResources));
        final GroovyObject instance = pluginInstance(name);
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isEnabled" -> enabled;
                case "getInstance" -> instance;
                case "hasInterestInChange" -> patterns.stream()
                    .anyMatch(pattern -> pattern.matchesPath((String) args[0]));
                case "notifyOfEvent" -> {
                    if (args != null && args.length == 1 && args[0] instanceof Map<?, ?> event) {
                        events.add(event);
                    } else if (args != null && args.length == 2) {
                        events.add(args[1]);
                    }
                    yield args != null && args.length == 2 ? Map.of() : null;
                }
                case "toString" -> name;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static GrailsPlugin plugin(
        final String watchedResources,
        final List<String> events,
        final boolean failOnChange,
        final AtomicReference<String> publishedDuringEvent
    ) {
        return plugin("evidence", watchedResources, events, failOnChange, publishedDuringEvent);
    }

    private static GrailsPlugin plugin(
        final String name,
        final String watchedResources,
        final List<String> events,
        final boolean failOnChange,
        final AtomicReference<String> publishedDuringEvent
    ) {
        final List<WatchPattern> patterns = new WatchPatternParser().getWatchPatterns(List.of(watchedResources));
        return (GrailsPlugin) Proxy.newProxyInstance(
            GrailsPlugin.class.getClassLoader(),
            new Class<?>[] {GrailsPlugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isEnabled" -> true;
                case "hasInterestInChange" -> patterns.stream().anyMatch(pattern -> pattern.matchesPath((String) args[0]));
                case "notifyOfEvent" -> record(events, failOnChange, publishedDuringEvent, args);
                case "toString" -> "evidence-plugin";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Object record(
        final List<String> events,
        final boolean failOnChange,
        final AtomicReference<String> publishedDuringEvent,
        final Object[] args
    ) throws Exception {
        if (args != null && args.length == 2 && args[1] instanceof Class<?> type) {
            events.add("onChange:" + type.getSimpleName());
            return null;
        }
        if (args == null || args.length != 2 || !(args[1] instanceof FileSystemResource resource)) {
            return null;
        }
        final Path source = resource.getFile().toPath();
        if (publishedDuringEvent != null) {
            final Path published = publishedOutput(source);
            publishedDuringEvent.set(Files.exists(published) ? Files.readString(published) : null);
        }
        events.add((Integer.valueOf(GrailsPlugin.EVENT_ON_CHANGE).equals(args[0]) ? "onChange:" : "onConfigChange:")
            + source.getFileName());
        if (failOnChange) {
            throw new IllegalStateException("plugin refresh exploded");
        }
        return null;
    }

    private static Path publishedOutput(final Path source) {
        final String configured = System.getProperty("triumph.reload.resource-output-directory");
        if (configured == null) {
            return source;
        }
        final Path output = Path.of(configured);
        final Path fileName = source.getFileName();
        Path cursor = source.getParent();
        while (cursor != null && cursor.getFileName() != null
            && !"resources".equalsIgnoreCase(cursor.getFileName().toString())) {
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return output.resolve(fileName);
        }
        return output.resolve(cursor.relativize(source));
    }

    public static final class OwnedController {
        public static String getNamespace() {
            return "demo";
        }
    }

    public static final class ObserveOnlyController {
        public String index() {
            return "books";
        }
    }

    private static GrailsRuntime recordingRuntime(final List<String> calls, final GrailsPlugin... recipients) {
        return new GrailsRuntime() {
            @Override
            public GrailsOperationResult informOfClassChange(final Class<?> changed, final Consumer<GrailsPlugin> delivered) {
                final GrailsOperationResult result = informOfClassChange(changed);
                for (final GrailsPlugin recipient : recipients) {
                    delivered.accept(recipient);
                }
                return result;
            }

            @Override
            public GrailsOperationResult informOfClassChange(final Class<?> changed) {
                calls.add("inform:" + changed.getSimpleName());
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult refreshApplication() {
                calls.add("refresh");
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult republishUrlMappings() {
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult evictTemplateCaches() {
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult evictMessageSourceCache() {
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> type) {
                calls.add("remove:" + type.getSimpleName());
                return GrailsOperationResult.completed();
            }
        };
    }

    private static Object defaultValue(final Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class || type == short.class || type == byte.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == double.class) {
            return 0D;
        }
        return '\0';
    }
}
