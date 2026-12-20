package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import com.triumphinteractive.reload.engine.PostRedefinitionHandler;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

/** Applies result-bearing Grails framework refresh after successful JVM class redefinition. */
public final class GrailsPostRedefinitionHandler implements PostRedefinitionHandler {
    private final GrailsRefreshSequencer sequencer;
    private final GrailsRuntime runtime;
    private final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver;
    private final GrailsPluginChangeBridge pluginChanges;
    private boolean pluginRollbackUnsafe;
    private GrailsRequestExecution.Edit requestEdit;
    private boolean requestServletObserved;
    private Path requestSource;
    private Path finderScopeSource;
    private Class<?> unchangedImplementation;
    private GrailsCommandConstraints command;
    private java.lang.ref.WeakReference<Class<?>> pendingConstraintRollback;

    /**
     * Creates a Grails post-redefinition refresh handler.
     *
     * @param sequencer ordered Grails refresh sequencer
     * @param runtime active Grails runtime bridge
     * @param artefactResolver resolves changed sources to loaded Grails artefacts
     */
    public GrailsPostRedefinitionHandler(
        final GrailsRefreshSequencer sequencer,
        final GrailsRuntime runtime,
        final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver
    ) {
        this(sequencer, runtime, artefactResolver, GrailsPluginChangeBridge.none());
    }

    /**
     * Creates a handler that refreshes Grails artefacts and then notifies other watched plugins.
     *
     * @param sequencer ordered Grails refresh sequencer
     * @param runtime active Grails runtime bridge
     * @param artefactResolver resolves changed sources to loaded Grails artefacts
     * @param pluginChanges notifies plugins after Triumph's own refresh
     */
    public GrailsPostRedefinitionHandler(
        final GrailsRefreshSequencer sequencer,
        final GrailsRuntime runtime,
        final Function<List<Path>, List<GrailsRefreshSequencer.ChangedArtefact>> artefactResolver,
        final GrailsPluginChangeBridge pluginChanges
    ) {
        this.sequencer = Objects.requireNonNull(sequencer, "sequencer");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.artefactResolver = Objects.requireNonNull(artefactResolver, "artefactResolver");
        this.pluginChanges = Objects.requireNonNull(pluginChanges, "pluginChanges");
    }

    @Override
    public RedefinitionScope beforeBodyRedefinition(final List<Path> sources, final Class<?> owner,
        final byte[] previous, final byte[] candidate, final Class<?> unchangedSubclass) {
        if (owner == null || unchangedSubclass == null || sources.size() != 1 || ArtefactClassifier.classify(sources.getFirst()) != GrailsArtefactType.SERVICE
            || unchangedSubclass.getSuperclass() != owner || unchangedSubclass.getClassLoader() != owner.getClassLoader()
            || !unchangedSubclass.getName().equals(owner.getPackageName() + ".$" + owner.getSimpleName()
                + "Implementation")) {
            return beforeRedefinition(sources);
        }
        final RedefinitionScope scope = beforeBodyRedefinition(sources, owner, previous, candidate);
        if (requestEdit != null) {
            unchangedImplementation = unchangedSubclass;
        }
        return scope;
    }

    @Override
    public RedefinitionScope beforeBodyRedefinition(final List<Path> sources, final Class<?> owner,
        final byte[] previous, final byte[] candidate) {
        resetEvidence();
        if (sources.size() != 1 || owner == null || previous == null || candidate == null) {
            return beforeRedefinition(sources);
        }
        final GrailsArtefactType kind = ArtefactClassifier.classify(sources.getFirst());
        try {
            if (kind == GrailsArtefactType.OTHER) {
                final var detected = GrailsCommandConstraints.detect(sources.getFirst(), owner, previous, candidate);
                if (detected == null || !detected.eligible(true)) {
                    return beforeRedefinition(sources);
                }
                command = detected;
            } else {
                if (kind != GrailsArtefactType.CONTROLLER && kind != GrailsArtefactType.SERVICE
                    && kind != GrailsArtefactType.INTERCEPTOR && kind != GrailsArtefactType.TAGLIB) {
                    return beforeRedefinition(sources);
                }
                final var edit = GrailsRequestExecution.literalEdit(owner, previous, candidate);
                if (edit == null || !edit.requestOnly()) {
                    return beforeRedefinition(sources);
                }
                requestEdit = edit;
                requestServletObserved = edit.servletRequestOnly();
            }
        } catch (RuntimeException | LinkageError unsupported) {
            return beforeRedefinition(sources);
        }
        requestSource = sources.getFirst().toAbsolutePath().normalize();
        return () -> {
            unchangedImplementation = null;
            command = null;
            requestEdit = null;
            requestServletObserved = false;
            requestSource = null;
            GrailsRefreshSequencer.clearPreviousClassBytes();
        };
    }

    private void resetEvidence() {
        requestEdit = null;
        requestServletObserved = false;
        requestSource = null;
        finderScopeSource = null;
        unchangedImplementation = null;
        command = null;
        pendingConstraintRollback = null;
    }

    @Override
    public RedefinitionScope beforeFinderRedefinition(final List<Path> changedSources,
        final com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest request) {
        resetEvidence();
        if (request == null || !request.statelessGormFinder() || changedSources == null
            || changedSources.size() != 1
            || ArtefactClassifier.classify(changedSources.getFirst()) != GrailsArtefactType.SERVICE) {
            return beforeRedefinition(changedSources);
        }
        // A certified stateless finder skips initializer/companion snapshots on the refresh path.
        // Record the exact expected service source; if finder proof is lost after mutation,
        // afterFrameworkRefresh fails upward to a context rebuild instead of relying on missing snapshots.
        finderScopeSource = changedSources.getFirst().toAbsolutePath().normalize();
        return () -> {
            finderScopeSource = null;
            GrailsRefreshSequencer.clearPreviousClassBytes();
        };
    }

    @Override
    public RedefinitionScope beforeRedefinition(final List<Path> changedSources) {
        resetEvidence();
        try {
            final List<Path> sources = List.copyOf(Objects.requireNonNull(changedSources, "changedSources"));
            final List<GrailsRefreshSequencer.ChangedArtefact> artefacts = artefactResolver.apply(sources);
            if (artefacts != null) {
                for (final GrailsRefreshSequencer.ChangedArtefact artefact : artefacts) {
                    final Class<?> type = artefact.loadedClass();
                    if (type == null) {
                        continue;
                    }
                    GrailsRefreshSequencer.snapshotPrevious(type);
                }
            }
        } catch (final RuntimeException exception) {
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
        return GrailsRefreshSequencer::clearPreviousClassBytes;
    }

    @Override
    public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
        return afterRedefinition(changedSources, java.util.Optional.empty(), List.of());
    }

    @Override
    public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources,
        final java.util.Optional<com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest> request,
        final List<Class<?>> redefinedClasses) {
        return afterFrameworkRefresh(changedSources, request, redefinedClasses, false);
    }

    PostRedefinitionOutcome afterFrameworkRefresh(final List<Path> changedSources,
        final java.util.Optional<com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest> request,
        final List<Class<?>> redefinedClasses, final boolean gormDispatchRefreshed) {
        if (!gormDispatchRefreshed && request.isPresent() && request.orElseThrow().statelessGormFinder()) {
            return PostRedefinitionOutcome.contextRebuild(Duration.ZERO,
                "Generated finder dispatch was not verified by the GORM service handler.");
        }
        final long startedAt = System.nanoTime();
        pluginRollbackUnsafe = false;
        final List<Path> sources = List.copyOf(Objects.requireNonNull(changedSources, "changedSources"));
        final List<GrailsRefreshSequencer.ChangedArtefact> artefacts = List.copyOf(
            Objects.requireNonNull(artefactResolver.apply(sources), "artefactResolver result"));
        final ClassChangeTrackingRuntime tracked = new ClassChangeTrackingRuntime(runtime);
        final GrailsRefreshSequencer.RefreshReport report;
        try {
            final boolean isolated = requestSource != null && request.isEmpty() && sources.size() == 1
                && requestSource.equals(sources.getFirst().toAbsolutePath().normalize()) && artefacts.size() == 1;
            final boolean requestOnly = isolated && requestEdit != null && !requestEdit.vetoed()
                && expectedTargets(redefinedClasses) && belongsTo(requestEdit.owner(), artefacts.getFirst());
            // Verified literal edits do not use initializer or companion snapshots. If a
            // late load or non-request call invalidates the proof, ordinary refresh would
            // need those pre-mutation snapshots. Rebuild before touching any plugin instead.
            if (requestEdit != null && !requestOnly) {
                return PostRedefinitionOutcome.contextRebuild(Duration.ofNanos(System.nanoTime() - startedAt),
                    "Request-only edit evidence changed during redefinition.");
            }
            final boolean refreshedConstraints = isolated && command != null
                && redefinedClasses.equals(List.of(command.closure())) && command.eligible(false)
                && command.refresh(artefacts.getFirst());
            if (command != null && !refreshedConstraints) {
                // A rejected replacement rolls back after the scope closes. Never pin a retired loader.
                pendingConstraintRollback = new java.lang.ref.WeakReference<>(command.root());
                return PostRedefinitionOutcome.contextRebuild(Duration.ofNanos(System.nanoTime() - startedAt),
                    "Cannot verify the command constraints cache after redefinition.");
            }
            // Only generated initialization remains on a certified finder. The GORM handler
            // already checked the actual mutation family and invalidated both service instances.
            final boolean finder = gormDispatchRefreshed && request.isPresent() && request.orElseThrow().statelessGormFinder()
                && sources.size() == 1 && artefacts.size() == 1
                && artefacts.getFirst().type() == GrailsArtefactType.SERVICE
                && artefacts.getFirst().loadedClass() != null
                && redefinedClasses.contains(artefacts.getFirst().loadedClass());
            if (finderScopeSource != null && (!finder
                || !finderScopeSource.equals(sources.getFirst().toAbsolutePath().normalize()))) {
                return PostRedefinitionOutcome.contextRebuild(Duration.ofNanos(System.nanoTime() - startedAt),
                    "Certified finder scope evidence did not match post-redefinition state.");
            }
            final boolean plainJavaEnhanced = isApprovedPlainJavaEnhanced(request, sources, artefacts, redefinedClasses);
            if (request.isPresent() && !finder && !plainJavaEnhanced) {
                return PostRedefinitionOutcome.contextRebuild(Duration.ofNanos(System.nanoTime() - startedAt),
                    "Enhanced redefinition could not be verified as safe in place.");
            }
            // Compiled GSPs dispatch tag invocations dynamically through TagLibraryLookup to the
            // TagLib bean's closure. When only one isolated, direct tag-property closure's
            // servlet-observed doCall literal changed (and the enclosing TagLib metadata/namespace/
            // codecs did not change), preserving compiled GSP caches avoids needless page
            // recompilation on the next request.
            final boolean preserveTaglibTemplates = requestOnly && unchangedImplementation == null
                && requestServletObserved
                && artefacts.getFirst().type() == GrailsArtefactType.TAGLIB
                && ArtefactClassifier.classify(artefacts.getFirst().path()) == GrailsArtefactType.TAGLIB
                && requestEdit.method().startsWith("doCall(")
                && isDirectTagPropertyClosure(artefacts.getFirst().loadedClass(), requestEdit.owner());
            report = sequencer.refreshAfterRedefinition(artefacts, tracked,
                requestOnly || refreshedConstraints || finder || plainJavaEnhanced, preserveTaglibTemplates);
            if (plainJavaEnhanced && !report.jvmRestartRequired() && !report.contextRebuildRequired()
                && !report.degraded()) {
                org.springframework.util.ReflectionUtils.clearCache();
                org.springframework.core.annotation.AnnotationUtils.clearCache();
                org.springframework.core.ResolvableType.clearCache();
            }
        } finally {
            pluginRollbackUnsafe = tracked.attempted();
        }
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        if (report.jvmRestartRequired()) {
            return PostRedefinitionOutcome.failure(duration, "Grails refresh unexpectedly requires a JVM restart.");
        }
        if (report.contextRebuildRequired()) {
            if (command != null) {
                pendingConstraintRollback = new java.lang.ref.WeakReference<>(command.root());
            }
            return PostRedefinitionOutcome.contextRebuild(duration, "Grails refresh requires a context rebuild.");
        }
        if (report.degraded()) {
            return PostRedefinitionOutcome.failure(duration,
                "Grails refresh degraded; failed steps: " + String.join(" | ", report.failedSteps()));
        }
        final GrailsPluginChangeBridge.Dispatch dispatch = tracked.dispatch(pluginChanges, sources, artefacts);
        pluginRollbackUnsafe |= dispatch.attempted();
        final GrailsOperationResult plugins = dispatch.result();
        if (!plugins.successful()) {
            return PostRedefinitionOutcome.failure(duration,
                "Grails plugin refresh failed: " + String.join("; ", plugins.failures()));
        }
        return PostRedefinitionOutcome.success(duration, "Grails refresh completed in place.");
    }

    private boolean isApprovedPlainJavaEnhanced(
        final java.util.Optional<com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest> request,
        final List<Path> sources,
        final List<GrailsRefreshSequencer.ChangedArtefact> artefacts,
        final List<Class<?>> redefinedClasses
    ) {
        try {
            if (request == null || request.isEmpty() || redefinedClasses == null || requestEdit != null
                || command != null || finderScopeSource != null || sources.size() != 1 || artefacts.size() != 1) {
                return false;
            }
            final com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest enhanced = request.orElseThrow();
            if (enhanced.statelessGormFinder() || !enhanced.generatedOutputChanges().isEmpty()) {
                return false;
            }
            com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest.ClassChange structuralChange = null;
            for (final com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest.ClassChange candidate
                : enhanced.classChanges()) {
                if (candidate.delta().structural()) {
                    if (structuralChange != null) {
                        return false;
                    }
                    structuralChange = candidate;
                } else if (!candidate.previousShape().equals(candidate.currentShape())) {
                    return false;
                }
            }
            if (structuralChange == null) {
                return false;
            }
            final Path normalizedSource = sources.getFirst().toAbsolutePath().normalize();
            if (!normalizedSource.equals(structuralChange.owningSource())
                || !enhanced.changedSourcePaths().contains(normalizedSource)) {
                return false;
            }
            final GrailsRefreshSequencer.ChangedArtefact artefact = artefacts.getFirst();
            final Class<?> loadedClass = artefact.loadedClass();
            if (artefact.structural() || artefact.newlyCreated() || loadedClass == null
                || structuralChange.loadedClass().orElse(null) != loadedClass
                || !normalizedSource.equals(artefact.path().toAbsolutePath().normalize())
                || !redefinedClasses.equals(List.of(loadedClass))
                || groovy.lang.GroovyObject.class.isAssignableFrom(loadedClass)) {
                return false;
            }
            final com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest singleRequest =
                new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest(
                    enhanced.classifiedTier(), List.of(structuralChange.owningSource()), List.of(structuralChange));
            final GrailsArtefactType type = artefact.type();
            if (type == GrailsArtefactType.SERVICE) {
                if (ArtefactClassifier.classify(artefact.path()) != GrailsArtefactType.SERVICE
                    || !GrailsPlainJavaServiceEnhancedRedefinitionPolicy.allowsRequest(singleRequest)) {
                    return false;
                }
                final org.springframework.stereotype.Service annotation =
                    loadedClass.getDeclaredAnnotation(org.springframework.stereotype.Service.class);
                if (annotation == null || !annotation.value().isEmpty()) {
                    return false;
                }
            } else if (type == GrailsArtefactType.CONTROLLER) {
                if (ArtefactClassifier.classify(artefact.path()) != GrailsArtefactType.CONTROLLER
                    || !GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy.allowsRequest(singleRequest)
                    || runtime.controllerMetadata(loadedClass).isPresent()) {
                    return false;
                }
                final org.springframework.web.bind.annotation.RestController annotation =
                    loadedClass.getDeclaredAnnotation(org.springframework.web.bind.annotation.RestController.class);
                if (annotation == null || !annotation.value().isEmpty()) {
                    return false;
                }
            } else {
                return false;
            }
            final byte[] previousBytes = GrailsRefreshSequencer.previousClassBytes(loadedClass);
            if (previousBytes == null) {
                return false;
            }
            final org.springframework.beans.factory.support.BeanDefinitionRegistry registry =
                runtime.beanDefinitionRegistry().orElse(null);
            if (registry == null) {
                return false;
            }
            final java.util.Set<String> configuredLifecycle =
                ControllerRefreshEvidence.plainJavaConfiguredLifecycleMethods(registry, loadedClass);
            if (ControllerRefreshEvidence.plainJavaInitializerChanged(loadedClass, previousBytes, configuredLifecycle)) {
                return false;
            }
            if (ControllerRefreshEvidence.plainJavaExternalCaptureUnproved(loadedClass, previousBytes, registry)) {
                return false;
            }
            return type != GrailsArtefactType.CONTROLLER
                || !ControllerRefreshEvidence.metadataChanged(loadedClass, previousBytes);
        } catch (final RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private boolean expectedTargets(final List<Class<?>> redefined) {
        return unchangedImplementation == null ? redefined.equals(List.of(requestEdit.owner()))
            : redefined.size() == 2 && redefined.contains(unchangedImplementation)
                && redefined.contains(requestEdit.owner());
    }

    private static boolean belongsTo(final Class<?> owner, final GrailsRefreshSequencer.ChangedArtefact artefact) {
        final Class<?> root = artefact.loadedClass();
        return root != null && !artefact.structural() && !artefact.newlyCreated()
            && (root == owner || artefact.type() == GrailsArtefactType.TAGLIB
                && root.getClassLoader() == owner.getClassLoader()
                && owner.getName().startsWith(root.getName() + "$_closure"));
    }

    private static final java.util.Set<String> NON_TAG_PROPERTIES = java.util.Set.of(
        "metaClass", "namespace", "returnObjectForTags", "defaultEncodeAs", "encodeAsForTags");

    /**
     * Proves that {@code owner} is a direct Groovy generated closure of {@code root} assigned to a
     * non-static tag property field in {@code root}'s constructor (not a nested closure or unrelated
     * class sharing a name prefix).
     */
    static boolean isDirectTagPropertyClosure(final Class<?> root, final Class<?> owner) {
        if (root == null || owner == null || root == owner
            || root.getClassLoader() != owner.getClassLoader()) {
            return false;
        }
        final String prefix = root.getName() + "$_closure";
        final String ownerName = owner.getName();
        if (!ownerName.startsWith(prefix) || ownerName.length() == prefix.length()) {
            return false;
        }
        for (int i = prefix.length(); i < ownerName.length(); i++) {
            final char c = ownerName.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        final Class<?> superType = owner.getSuperclass();
        if (superType == null || !"groovy.lang.Closure".equals(superType.getName())) {
            return false;
        }
        boolean generatedClosure = false;
        for (final Class<?> iface : owner.getInterfaces()) {
            if ("org.codehaus.groovy.runtime.GeneratedClosure".equals(iface.getName())) {
                generatedClosure = true;
                break;
            }
        }
        if (!generatedClosure || owner.getNestHost() != root) {
            return false;
        }
        final byte[] rootBytes = ControllerRefreshEvidence.snapshotBytes(root);
        if (rootBytes == null) {
            return false;
        }
        return assignedToTagProperty(root, rootBytes, ownerName.replace('.', '/'));
    }

    private static boolean assignedToTagProperty(final Class<?> root, final byte[] rootBytes,
        final String closureInternal) {
        final String rootInternal = root.getName().replace('.', '/');
        final java.util.Set<String> candidateFields = new java.util.HashSet<>();
        final java.util.Set<String> assignedFields = new java.util.HashSet<>();
        final java.util.Set<String> getters = new java.util.HashSet<>();
        final boolean[] otherUse = {false};
        final int[] directInstantiations = {0};
        new org.objectweb.asm.ClassReader(rootBytes).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(final int access, final String name,
                final String descriptor, final String signature, final Object value) {
                if ((access & (org.objectweb.asm.Opcodes.ACC_STATIC | org.objectweb.asm.Opcodes.ACC_SYNTHETIC)) == 0
                    && !name.contains("$") && !NON_TAG_PROPERTIES.contains(name)
                    && ("Lgroovy/lang/Closure;".equals(descriptor) || "Ljava/lang/Object;".equals(descriptor))) {
                    candidateFields.add(name);
                }
                return null;
            }

            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(final int access, final String name,
                final String descriptor, final String signature, final String[] exceptions) {
                final boolean getterCandidate = (access & org.objectweb.asm.Opcodes.ACC_PUBLIC) != 0
                    && (access & (org.objectweb.asm.Opcodes.ACC_STATIC | org.objectweb.asm.Opcodes.ACC_SYNTHETIC)) == 0
                    && name.startsWith("get") && name.length() > 3
                    && ("()Lgroovy/lang/Closure;".equals(descriptor) || "()Ljava/lang/Object;".equals(descriptor));
                final String getterProperty = getterCandidate
                    ? java.beans.Introspector.decapitalize(name.substring(3)) : null;
                final boolean init = "<init>".equals(name);
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    private boolean instantiated;
                    // Track exact trivial getter pattern: ALOAD 0; GETFIELD root.<prop>; ARETURN.
                    private int getterStep = getterProperty != null ? 0 : -1;

                    private void clearIfPending() {
                        if (instantiated) {
                            otherUse[0] = true;
                            instantiated = false;
                        }
                    }

                    @Override
                    public void visitTypeInsn(final int opcode, final String type) {
                        clearIfPending();
                        getterStep = -1;
                        if (closureInternal.equals(type) && (!init || opcode != org.objectweb.asm.Opcodes.NEW)) {
                            otherUse[0] = true;
                        }
                    }

                    @Override
                    public void visitMethodInsn(final int opcode, final String owner, final String mName,
                        final String desc, final boolean isInterface) {
                        clearIfPending();
                        getterStep = -1;
                        if (closureInternal.equals(owner)) {
                            if (init && opcode == org.objectweb.asm.Opcodes.INVOKESPECIAL
                                && "<init>".equals(mName) && "(Ljava/lang/Object;Ljava/lang/Object;)V".equals(desc)) {
                                instantiated = true;
                                directInstantiations[0]++;
                            } else {
                                otherUse[0] = true;
                            }
                        }
                    }

                    @Override
                    public void visitFieldInsn(final int opcode, final String owner, final String fName,
                        final String desc) {
                        if (getterStep == 1 && opcode == org.objectweb.asm.Opcodes.GETFIELD
                            && rootInternal.equals(owner) && getterProperty.equals(fName)
                            && ("Lgroovy/lang/Closure;".equals(desc) || "Ljava/lang/Object;".equals(desc))) {
                            getterStep = 2;
                        } else {
                            getterStep = -1;
                        }
                        if (instantiated && init && opcode == org.objectweb.asm.Opcodes.PUTFIELD
                            && rootInternal.equals(owner)) {
                            assignedFields.add(fName);
                            instantiated = false;
                            return;
                        }
                        clearIfPending();
                        if (closureInternal.equals(owner) || desc.contains("L" + closureInternal + ";")) {
                            otherUse[0] = true;
                        }
                    }

                    @Override
                    public void visitVarInsn(final int opcode, final int varIndex) {
                        if (getterStep == 0 && opcode == org.objectweb.asm.Opcodes.ALOAD && varIndex == 0) {
                            getterStep = 1;
                        } else {
                            getterStep = -1;
                        }
                        if (!(instantiated && opcode == org.objectweb.asm.Opcodes.ALOAD && varIndex == 0)) {
                            clearIfPending();
                        }
                    }

                    @Override
                    public void visitInsn(final int opcode) {
                        if (getterStep == 2 && opcode == org.objectweb.asm.Opcodes.ARETURN) {
                            getterStep = 3;
                        } else if (opcode != org.objectweb.asm.Opcodes.NOP) {
                            getterStep = -1;
                        }
                        if (!(instantiated && opcode == org.objectweb.asm.Opcodes.SWAP)) {
                            clearIfPending();
                        }
                    }

                    @Override
                    public void visitJumpInsn(final int opcode, final org.objectweb.asm.Label label) {
                        clearIfPending();
                        getterStep = -1;
                    }

                    @Override
                    public void visitIntInsn(final int opcode, final int operand) {
                        clearIfPending();
                        getterStep = -1;
                    }

                    @Override
                    public void visitIincInsn(final int varIndex, final int increment) {
                        clearIfPending();
                        getterStep = -1;
                    }

                    @Override
                    public void visitLdcInsn(final Object value) {
                        clearIfPending();
                        getterStep = -1;
                        if (value instanceof org.objectweb.asm.Type t && closureInternal.equals(t.getInternalName())) {
                            otherUse[0] = true;
                        }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(final String n, final String d,
                        final org.objectweb.asm.Handle bsm, final Object... args) {
                        clearIfPending();
                        getterStep = -1;
                    }

                    @Override
                    public void visitEnd() {
                        clearIfPending();
                        if (getterStep == 3) {
                            getters.add(getterProperty);
                        }
                    }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        if (otherUse[0] || directInstantiations[0] != 1 || assignedFields.size() != 1) {
            return false;
        }
        final String field = assignedFields.iterator().next();
        return candidateFields.contains(field) && getters.contains(field);
    }

    @Override
    public PostRedefinitionOutcome afterPublication(final List<Path> changedSources) {
        command = null;
        pendingConstraintRollback = null;
        final long startedAt = System.nanoTime();
        pluginRollbackUnsafe = false;
        // Do not resolve or eagerly load classes that only needed output publication.
        final GrailsPluginChangeBridge.Dispatch dispatch = pluginChanges.dispatch(changedSources, List.of());
        pluginRollbackUnsafe = dispatch.attempted();
        final Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
        if (!dispatch.result().successful()) {
            return PostRedefinitionOutcome.failure(duration,
                "Grails plugin refresh failed: " + String.join("; ", dispatch.result().failures()));
        }
        return PostRedefinitionOutcome.success(duration, "Grails plugins notified after class publication.");
    }

    private static boolean clearRestoredCache(final Class<?> root) {
        if (root == null) {
            return false;
        }
        try {
            root.getDeclaredMethod("clearConstraintsMapCache").invoke(null);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    @Override
    public PostRedefinitionOutcome afterRollback(final List<Path> changedSources) {
        final var pending = pendingConstraintRollback;
        pendingConstraintRollback = null;
        final var active = command;
        command = null;
        if (active != null ? !active.clearCache() : pending != null && !clearRestoredCache(pending.get())) {
            return PostRedefinitionOutcome.failure(Duration.ZERO, "Failed to clear restored command constraints.");
        }
        if (pluginRollbackUnsafe) {
            return PostRedefinitionOutcome.failure(Duration.ZERO,
                "Grails plugin state cannot be proven to match the restored class generation; JVM restart required.");
        }
        return PostRedefinitionOutcome.success(Duration.ZERO, "No Grails plugin deliveries require reconciliation.");
    }
}
