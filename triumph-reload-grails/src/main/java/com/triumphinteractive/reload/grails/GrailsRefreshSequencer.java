package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Applies a safe in-place Grails refresh in the framework's required order.
 */
public final class GrailsRefreshSequencer {
    private static final Map<Class<?>, byte[]> PREVIOUS_CLASS_BYTES =
        Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Applies an atomic batch of changed artefacts.
     *
     * <p>Partial application is forbidden when a context rebuild or JVM restart is required:
     * applying only some classes would leave Grails artefact metadata, Spring bean definitions,
     * and Groovy dispatch state mutually inconsistent. For an in-place batch, loaded artefacts
     * are notified in dependency direction. {@code GrailsApplication.refresh()} re-initialises
     * every artefact handler, so it runs only when a changed artefact is structural or newly
     * created. Body-only edits re-register through plugin notification and the explicit cache
     * clears below. A controller notified before the service it depends on can retain a reference
     * to the previous service instance. MetaClasses are removed last so Groovy call sites relink
     * only after artefact and mapping state is rebuilt.</p>
     *
     * @param changed changed artefacts in one atomic batch
     * @param runtime Grails runtime operations
     * @return a non-null execution report
     */
    public RefreshReport refresh(final List<ChangedArtefact> changed, final GrailsRuntime runtime) {
        return refresh(changed, runtime, false, false);
    }

    /**
     * Refreshes framework metadata after JVM redefinition without replacing existing service beans.
     *
     * <p>Body-only redefinition does not call {@code GrailsApplication.refresh()}. A structural or
     * newly created artefact still does when that batch stays in place. Batches that require a
     * context rebuild return before any runtime mutation.</p>
     *
     * @param changed changed artefacts in one atomic batch
     * @param runtime Grails runtime operations
     * @return a non-null execution report
     */
    public RefreshReport refreshAfterRedefinition(final List<ChangedArtefact> changed, final GrailsRuntime runtime) {
        return refreshAfterRedefinition(changed, runtime, false);
    }

    RefreshReport refreshAfterRedefinition(final List<ChangedArtefact> changed, final GrailsRuntime runtime,
        final boolean requestOnly) {
        return refresh(changed, runtime, true, requestOnly, false);
    }

    RefreshReport refreshAfterRedefinition(final List<ChangedArtefact> changed, final GrailsRuntime runtime,
        final boolean requestOnly, final boolean preserveTaglibTemplates) {
        return refresh(changed, runtime, true, requestOnly, preserveTaglibTemplates);
    }

    private RefreshReport refresh(
        final List<ChangedArtefact> changed,
        final GrailsRuntime runtime,
        final boolean afterRedefinition,
        final boolean requestOnly
    ) {
        return refresh(changed, runtime, afterRedefinition, requestOnly, false);
    }

    private RefreshReport refresh(
        final List<ChangedArtefact> changed,
        final GrailsRuntime runtime,
        final boolean afterRedefinition,
        final boolean requestOnly,
        final boolean preserveTaglibTemplates
    ) {
        final long startedAt = System.nanoTime();
        final List<ChangedArtefact> artefacts = List.copyOf(Objects.requireNonNull(changed, "changed"));
        final GrailsRuntime grailsRuntime = Objects.requireNonNull(runtime, "runtime");
        final List<String> steps = new ArrayList<>();
        final List<String> failedSteps = new ArrayList<>();
        boolean contextRebuild = false;
        boolean jvmRestart = false;
        boolean mappingsAffected = false;
        boolean templatesAffected = false;
        final boolean skipTaglibTemplateEviction = preserveTaglibTemplates && afterRedefinition && requestOnly
            && artefacts.size() == 1 && !artefacts.getFirst().structural() && !artefacts.getFirst().newlyCreated()
            && classifiedType(artefacts.getFirst()) == GrailsArtefactType.TAGLIB;

        for (final ChangedArtefact artefact : artefacts) {
            final GrailsArtefactType type = classifiedType(artefact);
            final GrailsReloadPolicy policy = artefact.newlyCreated()
                ? GrailsReloadPolicies.forNewArtefact(type)
                : GrailsReloadPolicies.forType(type, artefact.structural());
            steps.add("classify " + artefact.path() + " as " + type + ": " + policy.rationale());
            contextRebuild |= policy.requiresContextRebuild();
            jvmRestart |= policy.requiresJvmRestart();
            mappingsAffected |= type == GrailsArtefactType.URL_MAPPINGS;
            templatesAffected |= type == GrailsArtefactType.VIEW
                || (type == GrailsArtefactType.TAGLIB && !skipTaglibTemplateEviction);
        }
        if (contextRebuild || jvmRestart) {
            steps.add(jvmRestart ? "report JVM restart required" : "report context rebuild required");
            return new RefreshReport(steps, contextRebuild, jvmRestart, false, failedSteps, elapsed(startedAt));
        }
        if (artefacts.stream().allMatch(artefact -> classifiedType(artefact) == GrailsArtefactType.VIEW)) {
            // Eviction is the entire action for a view-only change, so clearing nothing means the
            // refresh did not happen. Reporting that as clean would serve stale templates silently.
            recordEviction(grailsRuntime.evictTemplateCaches(), "evict template caches", failedSteps);
            steps.add("evict template caches");
            return new RefreshReport(steps, false, false, !failedSteps.isEmpty(), failedSteps, elapsed(startedAt));
        }

        final List<ChangedArtefact> loaded = orderedLoadedArtefacts(artefacts);
        if (!requestOnly && instanceInitializerStale(loaded, grailsRuntime, afterRedefinition)) {
            steps.add("report context rebuild required");
            return new RefreshReport(steps, true, false, false, failedSteps, elapsed(startedAt));
        }
        for (final ChangedArtefact artefact : loaded) {
            if (requestOnly || afterRedefinition && skipsPluginNotification(artefact)) {
                continue;
            }
            final GrailsOperationResult informed = grailsRuntime.informOfClassChange(artefact.loadedClass());
            final String step = "inform class change " + artefact.loadedClass().getName();
            recordFailure(informed, step, failedSteps);
            steps.add(step);
            if (informed.successful() && informed.completedCount() == 0
                && controllerMetadataRequiresNotification(artefact)) {
                steps.add("report context rebuild required");
                return new RefreshReport(steps, true, false, !failedSteps.isEmpty(), failedSteps, elapsed(startedAt));
            }
        }
        if (applicationRefreshRequired(artefacts)) {
            recordFailure(grailsRuntime.refreshApplication(), "refresh application", failedSteps);
            steps.add("refresh application");
        }
        if (mappingsAffected) {
            recordFailure(grailsRuntime.republishUrlMappings(), "republish URL mappings", failedSteps);
            steps.add("republish URL mappings");
        }
        if (templatesAffected) {
            recordFailure(grailsRuntime.evictTemplateCaches(), "evict template caches", failedSteps);
            steps.add("evict template caches");
        }
        for (final ChangedArtefact artefact : loaded) {
            recordFailure(grailsRuntime.removeMetaClass(artefact.loadedClass()),
                "remove MetaClass " + artefact.loadedClass().getName(), failedSteps);
            steps.add("remove MetaClass " + artefact.loadedClass().getName());
        }
        return new RefreshReport(steps, false, false, !failedSteps.isEmpty(), failedSteps, elapsed(startedAt));
    }

    /**
     * Returns whether this in-place batch must re-initialise every artefact handler.
     *
     * <p>TagLib and GSP template caches are cleared by {@code evictTemplateCaches} when those
     * artefacts are in the batch. Service and TagLib redefinition skip plugin notification.
     * Controller action and evidence body edits require a context rebuild rather than a skip,
     * because an existing singleton may have captured the previous value. That rebuild is requested
     * before plugin notification or bean mutation. Controller in-place skip is unsupported for
     * 1.0.0-RC1, including a body-only {@code getDefaultAction}, {@code getNamespace}, or
     * {@code getScope} change and a helper whose name appears inside a metadata getter.
     * A changed body reachable from a constructor, initializer, {@code @PostConstruct},
     * {@code afterPropertiesSet}, or a configured bean init or destroy method rebuilds instead,
     * including a helper reached through the overriding implementation of a superclass constructor
     * callback. A qualified init or destroy name is resolved against its declaring class, and a
     * configured name that exists only as an interface default is included. An unresolved qualified
     * name is unproved. A configured name that matches a no-argument static method is unproved,
     * including a qualified name when an instance overload was seeded; a bare name that matches no
     * method still skips. An interface call whose receiver is the
     * controller is resolved to the application implementation. An initializer call, or a call reached from a metadata getter or one of its
     * dependencies, on {@code System.getProperty}, {@code System.getProperties},
     * {@code System.setProperty}, or {@code System.clearProperty} is unproved, because the live
     * {@code Properties} object can run application code without the controller appearing as an
     * argument. A metadata getter that does not call that family is not a controller in-place skip.
     * A JDK method reached from initialization or such a getter
     * is unproved when it virtually dispatches to an overridable method whose implementation cannot
     * be proved free of application code. A final JDK method may still be followed.
     * {@code java.lang.Object.<init>} alone stays exempt. A parent registry that cannot be examined, because the
     * walk budget is exhausted or that registry was already visited, is also unproved. A chain that
     * is fully examined and has no capturing lifecycle method still skips. {@code java.lang.Object.<init>} and ordinary Groovy or
     * Grails scaffolding that does not name an application method stay exempt. A closure companion reached from
     * initialization or a metadata getter also rebuilds or notifies when its bytes differ, when an
     * owner method it calls is not proved unchanged, or when the companion cannot be proved. Companions are walked transitively. A reflective call is unproved. Missing previous bytes for a loaded class that declares an instance field are unproved, so a removed constructor assignment is not treated as safe. A framework or JDK superclass constructor, other than {@code java.lang.Object.<init>}, that can call an application override is an initialization dependency. A call
     * from initialization, a lifecycle method, or a metadata getter to another application method
     * is proved against that method's saved bytes. A reachable superclass method is compared with
     * the saved superclass generation. Missing previous bytes for that application dependency are
     * unprovable. A framework superclass that was not part of the reload is not such a dependency.
     * Clearing the MetaClass does not replace a singleton that already
     * captured the old value. A body-only
     * interceptor must still notify plugins: unchanged constructors can call helpers whose changed
     * bodies alter initialization, including interceptor {@code match()} state.
     * {@code GrailsApplication.refresh()} only re-scans every artefact handler, so a body-only
     * edit does not need it. Structural and newly created artefacts that require a context rebuild
     * never reach this check.</p>
     */
    private static boolean applicationRefreshRequired(final List<ChangedArtefact> artefacts) {
        return artefacts.stream().anyMatch(artefact -> artefact.structural() || artefact.newlyCreated());
    }

    static void snapshotPrevious(final Class<?> type) {
        if (type == null) {
            return;
        }
        final byte[] previous = ControllerRefreshEvidence.snapshotBytes(type);
        if (previous != null) {
            rememberPreviousClassBytes(type, previous);
        }
        ControllerRefreshEvidence.rememberCompanionSnapshots(type);
    }

    static void rememberPreviousClassBytes(final Class<?> type, final byte[] previousClassBytes) {
        if (type == null) {
            return;
        }
        if (previousClassBytes == null) {
            PREVIOUS_CLASS_BYTES.remove(type);
            return;
        }
        PREVIOUS_CLASS_BYTES.put(type, previousClassBytes.clone());
    }

    static byte[] previousClassBytes(final Class<?> type) {
        if (type == null) {
            return null;
        }
        final byte[] bytes = PREVIOUS_CLASS_BYTES.get(type);
        return bytes == null ? null : bytes.clone();
    }

    static void clearPreviousClassBytes() {
        PREVIOUS_CLASS_BYTES.clear();
        ControllerRefreshEvidence.clearCompanionSnapshots();
    }

    private static boolean instanceInitializerStale(
        final List<ChangedArtefact> loaded,
        final GrailsRuntime runtime,
        final boolean afterRedefinition
    ) {
        for (final ChangedArtefact artefact : loaded) {
            final Class<?> type = artefact.loadedClass();
            if (type == null) {
                continue;
            }
            final byte[] previous = PREVIOUS_CLASS_BYTES.get(type);
            if (ControllerRefreshEvidence.initializerChanged(type, previous,
                ControllerRefreshEvidence.configuredLifecycleMethods(
                    runtime.beanDefinitionRegistry().orElse(null), type))) {
                return true;
            }
            if (classifiedType(artefact) == GrailsArtefactType.CONTROLLER
                && (afterRedefinition || ControllerRefreshEvidence.unprovedStoredChange(type, previous,
                    runtime.beanDefinitionRegistry().orElse(null)))) {
                // No isolated request-only edit was proven for this controller.
                return true;
            }
        }
        return false;
    }

    private static boolean skipsPluginNotification(final ChangedArtefact artefact) {
        final GrailsArtefactType type = classifiedType(artefact);
        if (type == GrailsArtefactType.SERVICE || type == GrailsArtefactType.TAGLIB) {
            return true;
        }
        if (type != GrailsArtefactType.CONTROLLER) {
            return false;
        }
        return !ControllerRefreshEvidence.metadataChanged(
            artefact.loadedClass(), PREVIOUS_CLASS_BYTES.get(artefact.loadedClass()));
    }

    private static boolean controllerMetadataRequiresNotification(final ChangedArtefact artefact) {
        if (classifiedType(artefact) != GrailsArtefactType.CONTROLLER) {
            return false;
        }
        final Class<?> type = artefact.loadedClass();
        return type != null && ControllerRefreshEvidence.metadataChanged(type, PREVIOUS_CLASS_BYTES.get(type));
    }

    private static void recordEviction(
        final GrailsOperationResult result,
        final String step,
        final List<String> failedSteps
    ) {
        final GrailsOperationResult operationResult = Objects.requireNonNull(result, "runtime operation result");
        recordFailure(operationResult, step, failedSteps);
        if (operationResult.successful() && operationResult.completedCount() == 0) {
            failedSteps.add(step + ": the active context exposed no owning cache to clear");
        }
    }

    private static void recordFailure(
        final GrailsOperationResult result,
        final String step,
        final List<String> failedSteps
    ) {
        final GrailsOperationResult operationResult = Objects.requireNonNull(result, "runtime operation result");
        if (!operationResult.successful()) {
            failedSteps.add(step + ": " + String.join("; ", operationResult.failures()));
        }
    }

    private static GrailsArtefactType classifiedType(final ChangedArtefact artefact) {
        final GrailsArtefactType classified = ArtefactClassifier.classify(artefact.path());
        return classified == GrailsArtefactType.OTHER ? artefact.type() : classified;
    }

    /**
     * Orders loaded artefacts from their dependencies to their dependents.
     *
     * <p>Services are refreshed before controllers because a controller refreshed first can retain
     * a reference to the previous service instance. Grails applies plugin {@code influences}
     * ordering while handling each {@code informOfClassChange} notification, so that plugin-level
     * concern is deliberately not used to order application classes here.</p>
     *
     * @param artefacts changed artefacts in the batch
     * @return a non-null deterministically ordered list of loaded artefacts
     */
    static List<ChangedArtefact> orderedLoadedArtefacts(final List<ChangedArtefact> artefacts) {
        return artefacts.stream()
            .filter(artefact -> artefact.loadedClass() != null)
            .sorted(Comparator
                .comparingInt((ChangedArtefact artefact) -> dependencyRank(classifiedType(artefact)))
                .thenComparing(artefact -> artefact.loadedClass().getName()))
            .toList();
    }

    private static int dependencyRank(final GrailsArtefactType type) {
        return switch (type) {
            case DOMAIN -> 0;
            case SERVICE -> 1;
            case CONTROLLER, INTERCEPTOR -> 2;
            case TAGLIB -> 3;
            case URL_MAPPINGS -> 4;
            case COMMAND, VIEW, BOOTSTRAP, OTHER -> 5;
        };
    }

    private static Duration elapsed(final long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    /**
     * Whether Triumph already refreshed this path, so a plugin {@code onChange} must not run again.
     *
     * <p>Class artefacts are notified through {@code informOfClassChange}. An ordinary controller body
     * skips that walk so the controllers plugin does not re-register; the plugin bridge still delivers
     * {@code onChange} to the other plugins. GSP files are refreshed
     * by template-cache eviction. Message bundles are refreshed by message-source eviction. Other
     * watched files, including JSON views and third-party plugin resources, are not covered here.
     * The plugin bridge uses this predicate and must not fold its own notification back into
     * {@link #refresh}.</p>
     *
     * @param path changed source or resource path
     * @return {@code true} when Triumph's own refresh already owns the path
     */
    public static boolean refreshedByTriumph(final Path path) {
        final GrailsArtefactType type = ArtefactClassifier.classify(Objects.requireNonNull(path, "path"));
        return switch (type) {
            case CONTROLLER, SERVICE, DOMAIN, TAGLIB, URL_MAPPINGS, INTERCEPTOR, COMMAND, BOOTSTRAP -> true;
            case VIEW -> isGsp(path);
            case OTHER -> isMessageBundle(path);
        };
    }

    private static boolean isGsp(final Path path) {
        final Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".gsp");
    }

    private static boolean isMessageBundle(final Path path) {
        final Path fileName = path.getFileName();
        if (fileName == null || !fileName.toString().toLowerCase(Locale.ROOT).endsWith(".properties")) {
            return false;
        }
        final String filename = fileName.toString().toLowerCase(Locale.ROOT);
        if (filename.startsWith("messages")) {
            return true;
        }
        for (final Path part : path) {
            if (part.toString().equalsIgnoreCase("i18n")) {
                return true;
            }
        }
        return false;
    }

    /** A changed Grails artefact and its class-shape classification. */
    public record ChangedArtefact(
        Path path,
        GrailsArtefactType type,
        Class<?> loadedClass,
        boolean structural,
        boolean newlyCreated
    ) {
        /** Creates a validated changed artefact. */
        public ChangedArtefact {
            path = Objects.requireNonNull(path, "path");
            type = Objects.requireNonNull(type, "type");
        }
    }

    /** Observable result of processing one refresh batch. */
    public record RefreshReport(
        List<String> steps,
        boolean contextRebuildRequired,
        boolean jvmRestartRequired,
        boolean degraded,
        List<String> failedSteps,
        Duration duration
    ) {
        /** Creates a validated immutable report. */
        public RefreshReport {
            steps = List.copyOf(Objects.requireNonNull(steps, "steps"));
            failedSteps = List.copyOf(Objects.requireNonNull(failedSteps, "failedSteps"));
            duration = Objects.requireNonNull(duration, "duration");
            if (degraded != !failedSteps.isEmpty()) {
                throw new IllegalArgumentException("degraded must agree with failedSteps");
            }
            if (duration.isNegative()) {
                throw new IllegalArgumentException("duration must not be negative");
            }
        }
    }
}
