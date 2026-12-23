package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.agent.InstrumentationHolder;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Records use of application methods in Grails development launches. A request hit is never
 * sufficient by itself. The compiler must also prove an isolated executable literal change.
 * State belongs to the defining class, so retired deployment loaders can be reclaimed.
 */
public final class GrailsRequestExecution {
    private enum Observation {
        REQUEST,
        SERVLET_REQUEST,
        VETOED
    }

    // Keep evidence across class redefinition, but never retain a retired application loader.
    private static final java.util.Map<Class<?>, ConcurrentHashMap<String, Observation>> CALLS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    // SoftReference instances created by each class's own generated $getCallSiteArray().
    // Keyed weakly by Class<?> so retired application classloaders are reclaimed.
    private static final java.util.Map<Class<?>, KnownCallSiteRefs> KNOWN_CALL_SITE_REFS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static ConcurrentHashMap<String, Observation> callsFor(final Class<?> owner) {
        return CALLS.computeIfAbsent(owner, ignored -> new ConcurrentHashMap<>());
    }

    private static KnownCallSiteRefs knownCallSiteRefs(final Class<?> owner) {
        return KNOWN_CALL_SITE_REFS.computeIfAbsent(owner, ignored -> new KnownCallSiteRefs());
    }

    private static final class KnownCallSiteRefs {
        private volatile java.lang.ref.WeakReference<java.lang.ref.SoftReference<?>> latest =
            new java.lang.ref.WeakReference<>(null);
        private final java.util.Map<java.lang.ref.SoftReference<?>, Boolean> refs = new java.util.WeakHashMap<>();

        void record(final java.lang.ref.SoftReference<?> ref) {
            synchronized (refs) {
                refs.put(ref, Boolean.TRUE);
                latest = new java.lang.ref.WeakReference<>(ref);
            }
        }

        boolean contains(final Object ref) {
            if (ref == latest.get()) {
                return true;
            }
            synchronized (refs) {
                return refs.containsKey(ref);
            }
        }
    }

    /**
     * Called by instrumented {@code $getCallSiteArray()} right before {@code PUTSTATIC $callSiteArray}.
     * Registers genuine {@link java.lang.ref.SoftReference} instances created by the generated helper so
     * concurrent threads reading the field recognize them without a race.
     */
    public static void recordCallSiteReference(final java.lang.ref.SoftReference<?> ref, final Class<?> owner) {
        if (owner == null) {
            return;
        }
        if (ref == null || ref.getClass() != java.lang.ref.SoftReference.class) {
            callsFor(owner).put(VETO, Observation.VETOED);
            return;
        }
        final Object target = ref.get();
        if (!isCallSiteArray(target, owner)) {
            callsFor(owner).put(VETO, Observation.VETOED);
            return;
        }
        knownCallSiteRefs(owner).record(ref);
    }

    /**
     * Called by instrumented {@code $getCallSiteArray()} right before {@code SoftReference.get()} on the
     * exact reference object about to be dereferenced. Any externally replaced or subclassed reference
     * permanently vetoes the class before {@code get()} executes.
     */
    public static void checkCallSiteReference(final Object ref, final Class<?> owner) {
        if (ref == null || owner == null) {
            return;
        }
        if (ref.getClass() != java.lang.ref.SoftReference.class || !knownCallSiteRefs(owner).contains(ref)) {
            callsFor(owner).put(VETO, Observation.VETOED);
            return;
        }
        final Object target = ((java.lang.ref.SoftReference<?>) ref).get();
        if (!isCallSiteArray(target, owner)) {
            callsFor(owner).put(VETO, Observation.VETOED);
        }
    }

    private static boolean isCallSiteArray(final Object target, final Class<?> owner) {
        if (target == null) {
            return true;
        }
        final Class<?> type = target.getClass();
        if (!type.getName().equals("org.codehaus.groovy.runtime.callsite.CallSiteArray")) {
            return false;
        }
        try {
            return Class.forName("org.codehaus.groovy.runtime.callsite.CallSiteArray", false,
                owner.getClassLoader()) == type;
        } catch (final ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    private static final java.util.Set<String> PACKAGES = ConcurrentHashMap.newKeySet();
    private static final String VETO = "<unobserved>";
    private static boolean installed;

    private static final StackWalker STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private GrailsRequestExecution() { }

    static synchronized void install(final Class<?> application) {
        final var instrumentation = InstrumentationHolder.get();
        if (instrumentation.isEmpty()) {
            return;
        }
        final String main = System.getProperty("triumph.reload.application-main-class",
            application == null ? "" : application.getName());
        final int last = main.lastIndexOf('.');
        if (last < 1 || main.startsWith("java.") || main.startsWith("javax.") || main.startsWith("jakarta.")
            || main.startsWith("org.springframework.") || main.startsWith("grails.") || main.startsWith("org.grails.")) {
            return;
        }
        PACKAGES.add(main.substring(0, last).replace('.', '/') + "/");
        if (!installed && !PACKAGES.isEmpty()) {
            instrumentation.get().addTransformer(new Observer(), false);
            installed = true;
        }
    }

    /** Called by instrumented development classes. Any non-request use is a permanent veto. */
    public static void record(final Class<?> owner, final String method) {
        final var calls = callsFor(owner);
        if (calls.containsKey(VETO) || calls.get(method) == Observation.VETOED) {
            return;
        }
        final var attributes = RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            calls.put(method, Observation.VETOED);
            return;
        }
        final Observation observed = classifyUse(owner, method, attributes);
        if (observed == Observation.VETOED) {
            calls.put(method, Observation.VETOED);
        } else {
            calls.merge(method, observed, (existing, incoming) ->
                existing == Observation.VETOED ? Observation.VETOED
                    : existing == Observation.SERVLET_REQUEST || incoming == Observation.SERVLET_REQUEST
                        ? Observation.SERVLET_REQUEST : Observation.REQUEST);
        }
    }

    // A request can trigger lazy singleton creation. Its constructor or Spring factory can
    // retain the old value even though the request itself successfully returned it.
    private static Observation classifyUse(final Class<?> owner, final String observed,
        final org.springframework.web.context.request.RequestAttributes attributes) {
        final String name = owner.getName();
        final int closure = name.indexOf("$__clinit__closure");
        final boolean constraintRead = closure >= 0 && name.substring(0, closure).endsWith("Command")
            || name.endsWith("Command") && observed.startsWith("getConstraints");
        final String command = closure >= 0 ? name.substring(0, closure) : name;
        final boolean servletAttributes = attributes
            instanceof org.springframework.web.context.request.ServletRequestAttributes;
        return STACK.walk(frames -> {
            boolean servlet = false;
            boolean ownValidation = !constraintRead;
            for (var it = frames.iterator(); it.hasNext();) {
                final var frame = it.next();
                final String method = frame.getMethodName();
                final String type = frame.getClassName();
                if (constraintRead) {
                    // An importing command can retain a separate copy even during a servlet request.
                    if (method.equals("handleImportFrom")) {
                        return Observation.VETOED;
                    }
                    ownValidation |= method.equals("validate") && type.equals(command)
                        && frame.getDeclaringClass().getClassLoader() == owner.getClassLoader();
                }
                servlet |= type.equals("jakarta.servlet.http.HttpServlet")
                    || type.equals("org.springframework.web.servlet.FrameworkServlet")
                    || type.equals("org.apache.catalina.core.ApplicationFilterChain");
                if (method.equals("<init>") || method.equals("<clinit>")
                    || method.equals("getDefaultAction") || method.equals("getNamespace") || method.equals("getScope")
                    || type.startsWith("org.springframework.cache.interceptor.")
                    || type.startsWith("org.springframework.beans.factory.support.")
                        && (method.endsWith("FactoryBean") || method.endsWith("Bean") || method.startsWith("autowire")
                            || method.equals("invokeInitMethods") || method.equals("applyBeanPropertyValues"))) {
                    return Observation.VETOED;
                }
            }
            // Inherited request attributes on a worker are not a servlet invocation.
            if (!ownValidation || !servlet && servletAttributes) {
                return Observation.VETOED;
            }
            return servlet && servletAttributes ? Observation.SERVLET_REQUEST : Observation.REQUEST;
        });
    }

    static void retireObservations(final Class<?> type) {
        callsFor(type).values().removeIf(obs -> obs != Observation.VETOED);
    }

    private static final class Observer implements ClassFileTransformer {
        @Override
        public byte[] transform(final ClassLoader loader, final String name, final Class<?> redefined,
                                final ProtectionDomain domain, final byte[] bytes) {
            if (loader == null || name == null || !candidate(name)
                || PACKAGES.stream().noneMatch(name::startsWith)) {
                return null;
            }
            try {
                if (redefined != null) {
                    retireObservations(redefined);
                }
                if (Class.forName(GrailsRequestExecution.class.getName(), false, loader) != GrailsRequestExecution.class) {
                    return null;
                }
                return instrument(bytes);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                if (redefined != null) {
                    callsFor(redefined).put(VETO, Observation.VETOED);
                }
                return null;
            }
        }
    }

    private static boolean candidate(final String owner) {
        return owner.endsWith("Controller") || owner.endsWith("Service") || owner.endsWith("Interceptor")
            || owner.endsWith("TagLib") || owner.contains("TagLib$_closure")
            || owner.endsWith("Command") || owner.contains("Command$__clinit__closure");
    }

    static boolean commandUse(final Class<?> root, final Class<?> closure, final boolean requireHit) {
        final var validation = callsFor(root);
        final var constraints = callsFor(closure);
        final Observation validateObs = validation.get("validate()Z");
        final Observation closureObs = constraints.get("doCall(Ljava/lang/Object;)Ljava/lang/Object;");
        return !validation.containsValue(Observation.VETOED) && !constraints.containsValue(Observation.VETOED)
            && (!requireHit || (validateObs == Observation.REQUEST || validateObs == Observation.SERVLET_REQUEST)
                && (closureObs == Observation.REQUEST || closureObs == Observation.SERVLET_REQUEST));
    }

    static byte[] instrument(final byte[] bytes) {
        final ClassReader reader = new ClassReader(bytes);
        final String owner = reader.getClassName();
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        final boolean[] modified = {false};
        final boolean[] hasStaticSoftRefCallSiteField = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override public org.objectweb.asm.FieldVisitor visitField(final int access, final String name,
                final String desc, final String signature, final Object value) {
                if (name.equals(CALL_SITE_FIELD) && (access & Opcodes.ACC_STATIC) != 0
                    && desc.equals("L" + SOFT_REFERENCE + ";")) {
                    hasStaticSoftRefCallSiteField[0] = true;
                }
                return super.visitField(access, name, desc, signature, value);
            }

            @Override public MethodVisitor visitMethod(final int access, final String name, final String desc,
                final String signature, final String[] exceptions) {
                final MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                if (hasStaticSoftRefCallSiteField[0] && name.equals(GET_CALL_SITES)
                    && desc.equals("()[Lorg/codehaus/groovy/runtime/callsite/CallSite;")
                    && (access & Opcodes.ACC_STATIC) != 0 && (access & Opcodes.ACC_ABSTRACT) == 0) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitMethodInsn(final int opcode, final String mOwner,
                            final String mName, final String mDesc, final boolean isInterface) {
                            if (opcode == Opcodes.INVOKEVIRTUAL && mOwner.equals(SOFT_REFERENCE)
                                && mName.equals("get") && mDesc.equals("()Ljava/lang/Object;")) {
                                modified[0] = true;
                                super.visitInsn(Opcodes.DUP);
                                super.visitLdcInsn(Type.getObjectType(owner));
                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    Type.getInternalName(GrailsRequestExecution.class),
                                    "checkCallSiteReference", "(Ljava/lang/Object;Ljava/lang/Class;)V", false);
                            }
                            super.visitMethodInsn(opcode, mOwner, mName, mDesc, isInterface);
                        }

                        @Override public void visitFieldInsn(final int opcode, final String fOwner,
                            final String fName, final String fDesc) {
                            if (opcode == Opcodes.PUTSTATIC && fOwner.equals(owner)
                                && fName.equals(CALL_SITE_FIELD) && fDesc.equals("L" + SOFT_REFERENCE + ";")) {
                                modified[0] = true;
                                super.visitInsn(Opcodes.DUP);
                                super.visitLdcInsn(Type.getObjectType(owner));
                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    Type.getInternalName(GrailsRequestExecution.class),
                                    "recordCallSiteReference",
                                    "(Ljava/lang/ref/SoftReference;Ljava/lang/Class;)V", false);
                            }
                            super.visitFieldInsn(opcode, fOwner, fName, fDesc);
                        }
                    };
                }
                final boolean observeCommand = owner.endsWith("Command") && (name.equals("validate")
                    || name.equals("getConstraintsMap") || name.equals("getConstraints"))
                    || owner.contains("Command$__clinit__closure") && name.equals("doCall");
                if ((!observeCommand && (access & Opcodes.ACC_STATIC) != 0)
                    || (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_ABSTRACT)) != 0
                    || (access & Opcodes.ACC_PUBLIC) == 0 || name.contains("$") || name.startsWith("<")) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean action;

                    @Override public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
                        action |= visible && descriptor.equals("Lgrails/web/Action;");
                        return super.visitAnnotation(descriptor, visible);
                    }

                    @Override public void visitCode() {
                        super.visitCode();
                        if (observeCommand || owner.endsWith("Controller") && action
                            || owner.endsWith("Interceptor") && name.equals("before") && desc.equals("()Z")
                            || owner.contains("TagLib$_closure") && name.equals("doCall")
                            || (owner.endsWith("Service") || owner.endsWith("TagLib"))
                                && desc.equals("()Ljava/lang/String;")
                                && !name.startsWith("get") && !name.equals("toString")) {
                            modified[0] = true;
                            super.visitLdcInsn(Type.getObjectType(owner));
                            super.visitLdcInsn(name + desc);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(GrailsRequestExecution.class),
                                "record", "(Ljava/lang/Class;Ljava/lang/String;)V", false);
                        }
                    }
                };
            }
        }, 0);
        return modified[0] ? writer.toByteArray() : null;
    }

    record Edit(Class<?> owner, String method) {
        boolean requestOnly() {
            if (vetoed()) {
                return false;
            }
            final Observation obs = callsFor(owner).get(method);
            return obs == Observation.REQUEST || obs == Observation.SERVLET_REQUEST;
        }

        boolean servletRequestOnly() {
            return !vetoed() && callsFor(owner).get(method) == Observation.SERVLET_REQUEST;
        }

        boolean vetoed() {
            final var calls = callsFor(owner);
            return calls.containsKey(VETO) || calls.get(method) == Observation.VETOED;
        }
    }

    private record Literal(String method, String text) { }

    // Re-emit both classes with a new constant pool. Exactly one LDC operand may differ.
    // A helper, initializer, metadata change or a renumbered closure cannot piggyback on it.
    static Edit literalEdit(final Class<?> owner, final byte[] previous, final byte[] candidate) {
        if (owner == null || previous == null || candidate == null
            || !new ClassReader(previous).getClassName().equals(Type.getInternalName(owner))) {
            return null;
        }
        final List<Literal> oldValues = new java.util.ArrayList<>();
        final List<Literal> newValues = new java.util.ArrayList<>();
        final byte[] oldShape = mask(previous, oldValues);
        final byte[] newShape = mask(candidate, newValues);
        if (!Arrays.equals(oldShape, newShape) || oldValues.size() != newValues.size()) {
            return null;
        }
        Edit result = null;
        for (int index = 0; index < oldValues.size(); index++) {
            final Literal old = oldValues.get(index);
            final Literal next = newValues.get(index);
            if (!old.equals(next)) {
                if (result != null || !old.method().equals(next.method())) {
                    return null;
                }
                result = new Edit(owner, old.method());
            }
        }
        return result != null && (mayRetainValue(previous, result.method())
            || mayRetainValue(candidate, result.method())) ? null : result;
    }

    // In classic Groovy the JVM target is just CallSite.call. Resolve every array index
    // in the edited method to its Groovy name, including the generated Grails action wrapper.
    private static final Set<String> REQUEST_SITES = Set.of("getAttribute", "request", "setAttribute",
        "removeAttribute", "render", "getExceptionHandlerMethodFor", "class");

    static Map<Integer, String> callSiteNames(final ClassReader reader) {
        final Map<Integer, String> names = new java.util.HashMap<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(final int access, final String name, final String desc,
                final String signature, final String[] exceptions) {
                if (!name.startsWith("$createCallSiteArray_") || !desc.equals("([Ljava/lang/String;)V")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    private Integer index;
                    @Override public void visitInsn(final int opcode) {
                        if (opcode >= Opcodes.ICONST_0 && opcode <= Opcodes.ICONST_5) {
                            index = opcode - Opcodes.ICONST_0;
                        } else {
                            index = null;
                        }
                    }
                    @Override public void visitIntInsn(final int opcode, final int operand) {
                        if ((opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) && operand >= 0) {
                            index = operand;
                        } else {
                            index = null;
                        }
                    }
                    @Override public void visitLdcInsn(final Object value) {
                        if (index != null && value instanceof String site) {
                            names.merge(index, site, (a, b) -> "");
                        }
                        index = value instanceof Integer number && number >= 0 ? number : null;
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return names;
    }

    private static boolean mayRetainValue(final byte[] bytes, final String edited) {
        final ClassReader reader = new ClassReader(bytes);
        final Map<Integer, String> sites = callSiteNames(reader);
        final ClassNode classNode = new ClassNode();
        reader.accept(classNode, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        final boolean controller = classNode.name.endsWith("Controller");
        final boolean webMethod = controller || classNode.name.endsWith("Interceptor");
        if (hasCacheAnnotation(classNode.visibleAnnotations) || hasCacheAnnotation(classNode.invisibleAnnotations)) {
            return true;
        }
        // The edited method and the Grails trait delegates it may use can all open with this call.
        if (callsOwnCallSiteArray(classNode) && !hasGeneratedCallSiteArray(classNode)) {
            return true;
        }
        boolean unsafe = false;
        for (final MethodNode methodNode : classNode.methods) {
            if (!edited.equals(methodNode.name + methodNode.desc)) {
                continue;
            }
            if (hasCacheAnnotation(methodNode.visibleAnnotations)
                || hasCacheAnnotation(methodNode.invisibleAnnotations)) {
                return true;
            }
            final Map<LabelNode, Integer> jumpTargetCounts = collectJumpTargetCounts(methodNode);
            final Set<LabelNode> handlerLabels = collectHandlerLabels(methodNode);
            final Set<LabelNode> targetedLabels = Collections.newSetFromMap(new IdentityHashMap<>());
            targetedLabels.addAll(jumpTargetCounts.keySet());
            targetedLabels.addAll(handlerLabels);
            final int firstLocalSlot = firstNonParameterSlot(methodNode);
            final Map<Integer, Integer> slotWrites = countSlotWrites(methodNode);
            final Set<AbstractInsnNode> safeGetCallSiteArrayCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            // Classic Groovy opens every method with this prologue, even one that only returns a literal.
            // Its helpers are proven above to be the compiler's own, so it cannot run application code or
            // retain the value. Using a call site still needs its own proof.
            final int callSiteLocal = findCallSiteArrayLocal(methodNode, classNode.name, firstLocalSlot,
                slotWrites, targetedLabels, safeGetCallSiteArrayCalls);
            final Set<AbstractInsnNode> safeArrayStores = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeCreateMapCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeSiteLoads = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeClassicCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeBooleanUnboxCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeCastToTypeCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeCompareEqualCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeCompareIdenticalCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeExceptionInvokes = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeIndyInsns = Collections.newSetFromMap(new IdentityHashMap<>());
            if (webMethod && (methodNode.access & Opcodes.ACC_STATIC) == 0
                && slotWrites.getOrDefault(0, 0) == 0) {
                if (callSiteLocal >= 0) {
                    if (hasGrailsTraitRequest(classNode)) {
                        collectSafeRequestAttributeCalls(methodNode, sites, callSiteLocal, firstLocalSlot,
                            targetedLabels, safeSiteLoads, safeClassicCalls, safeBooleanUnboxCalls,
                            safeCompareEqualCalls);
                    }
                    if (controller) {
                        if (hasGrailsTraitRender(classNode)) {
                            collectSafeRenderCalls(methodNode, sites, callSiteLocal, targetedLabels,
                                safeArrayStores, safeCreateMapCalls, safeSiteLoads, safeClassicCalls);
                        }
                        if (hasGrailsTraitExceptionHandler(classNode)) {
                            collectSafeExceptionHandlerInvokes(methodNode, sites, callSiteLocal, firstLocalSlot,
                                slotWrites, jumpTargetCounts, handlerLabels, targetedLabels,
                                safeArrayStores, safeExceptionInvokes, safeSiteLoads, safeClassicCalls,
                                safeBooleanUnboxCalls, safeCastToTypeCalls, safeCompareIdenticalCalls);
                        }
                    }
                } else {
                    if (hasGrailsTraitRequest(classNode)) {
                        collectSafeIndyRequestAttributeCalls(classNode, methodNode, firstLocalSlot, targetedLabels,
                            safeIndyInsns, safeCompareEqualCalls);
                    }
                    if (controller) {
                        if (hasGrailsTraitRender(classNode)) {
                            collectSafeIndyRenderCalls(classNode, methodNode, targetedLabels,
                                safeArrayStores, safeCreateMapCalls, safeIndyInsns);
                        }
                        if (hasGrailsTraitExceptionHandler(classNode)) {
                            collectSafeIndyExceptionHandlerInvokes(classNode, methodNode, firstLocalSlot,
                                slotWrites, jumpTargetCounts, handlerLabels, targetedLabels,
                                safeArrayStores, safeExceptionInvokes, safeIndyInsns, safeCompareIdenticalCalls);
                        }
                    }
                }
            }
            boolean callSiteLoaded = false;
            Integer callSiteIndex = null;
            for (AbstractInsnNode insn = methodNode.instructions.getFirst();
                 insn != null && !unsafe;
                 insn = insn.getNext()) {
                if (insn instanceof LineNumberNode || insn instanceof FrameNode) {
                    continue;
                }
                if (insn instanceof LabelNode label) {
                    if (targetedLabels.contains(label)) {
                        callSiteLoaded = false;
                        callSiteIndex = null;
                    }
                    continue;
                }
                if (insn instanceof FieldInsnNode) {
                    // Field access includes reads of maps/lazy fields and requires normal refresh.
                    unsafe = true;
                    callSiteLoaded = false;
                    callSiteIndex = null;
                } else if (insn instanceof InvokeDynamicInsnNode) {
                    // Unknown invokedynamic bootstrap targets include property writes and arbitrary
                    // dispatch; only proven Groovy 6 IndyInterface sequences are permitted.
                    if (!webMethod || callSiteLocal >= 0 || !safeIndyInsns.contains(insn)) {
                        unsafe = true;
                    }
                    callSiteLoaded = false;
                    callSiteIndex = null;
                } else if (insn instanceof VarInsnNode var && var.getOpcode() == Opcodes.ALOAD
                    && callSiteLocal >= 0 && var.var == callSiteLocal) {
                    callSiteLoaded = true;
                    callSiteIndex = null;
                } else if (insn instanceof LdcInsnNode ldc) {
                    if (ldc.cst instanceof ConstantDynamic) {
                        unsafe = true;
                    }
                    callSiteIndex = callSiteLoaded && ldc.cst instanceof Integer number && number >= 0 ? number : null;
                    callSiteLoaded = false;
                } else if (insn instanceof IntInsnNode intInsn) {
                    final int idx = callSiteLoaded ? nonNegativeIntConstant(intInsn) : -1;
                    callSiteIndex = idx >= 0 ? idx : null;
                    callSiteLoaded = false;
                } else if (insn instanceof InsnNode) {
                    final int opcode = insn.getOpcode();
                    if (opcode >= Opcodes.IASTORE && opcode <= Opcodes.SASTORE) {
                        // Writing into a caller-supplied or escaping array can retain stale state
                        // across requests; only freshly allocated local Object[] arrays passed
                        // immediately to ScriptBytecodeAdapter.createMap or a proven controller
                        // exception-handler Method.invoke are permitted.
                        if (opcode != Opcodes.AASTORE || !safeArrayStores.contains(insn)) {
                            unsafe = true;
                        }
                        callSiteLoaded = false;
                        callSiteIndex = null;
                    } else if (opcode == Opcodes.AALOAD) {
                        final String site = callSiteIndex != null ? sites.get(callSiteIndex) : null;
                        unsafe |= !webMethod || callSiteLocal < 0 || site == null || !REQUEST_SITES.contains(site)
                            || !safeSiteLoads.contains(insn);
                        callSiteLoaded = false;
                        callSiteIndex = null;
                    } else if (callSiteLoaded && opcode >= Opcodes.ICONST_0 && opcode <= Opcodes.ICONST_5) {
                        callSiteIndex = opcode - Opcodes.ICONST_0;
                        callSiteLoaded = false;
                    } else {
                        callSiteLoaded = false;
                        callSiteIndex = null;
                    }
                } else if (insn instanceof MethodInsnNode call) {
                    if (call.owner.equals(classNode.name) && call.name.equals("$getCallSiteArray")) {
                        unsafe |= callSiteLocal < 0 || !safeGetCallSiteArrayCalls.contains(call);
                    } else {
                        unsafe |= !webMethod || !switch (call.owner) {
                            case "org/codehaus/groovy/runtime/callsite/CallSite" ->
                                callSiteLocal >= 0 && safeClassicCalls.contains(call);
                            case "org/codehaus/groovy/runtime/typehandling/DefaultTypeTransformation" ->
                                safeBooleanUnboxCalls.contains(call);
                            case "org/codehaus/groovy/runtime/ScriptBytecodeAdapter" ->
                                switch (call.name) {
                                    case "createMap" -> safeCreateMapCalls.contains(call);
                                    case "castToType" -> safeCastToTypeCalls.contains(call);
                                    case "compareEqual" -> safeCompareEqualCalls.contains(call);
                                    case "compareIdentical" -> safeCompareIdenticalCalls.contains(call);
                                    default -> false;
                                };
                            case "java/lang/reflect/Method" ->
                                safeExceptionInvokes.contains(call);
                            default -> false;
                        };
                    }
                    callSiteLoaded = false;
                    callSiteIndex = null;
                } else {
                    callSiteLoaded = false;
                    callSiteIndex = null;
                }
            }
        }
        return unsafe;
    }

    private static boolean hasCacheAnnotation(final List<AnnotationNode> annotations) {
        if (annotations == null) {
            return false;
        }
        for (final AnnotationNode annotation : annotations) {
            final String descriptor = annotation.desc;
            if (descriptor != null && (descriptor.contains("/cache/") || descriptor.endsWith("/Memoized;")
                || descriptor.endsWith("/Cacheable;"))) {
                return true;
            }
        }
        return false;
    }

    private static Map<LabelNode, Integer> collectJumpTargetCounts(final MethodNode method) {
        final Map<LabelNode, Integer> counts = new IdentityHashMap<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof JumpInsnNode jump) {
                counts.merge(jump.label, 1, Integer::sum);
            } else if (insn instanceof TableSwitchInsnNode sw) {
                counts.merge(sw.dflt, 1, Integer::sum);
                for (final LabelNode label : sw.labels) {
                    counts.merge(label, 1, Integer::sum);
                }
            } else if (insn instanceof LookupSwitchInsnNode sw) {
                counts.merge(sw.dflt, 1, Integer::sum);
                for (final LabelNode label : sw.labels) {
                    counts.merge(label, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private static Set<LabelNode> collectHandlerLabels(final MethodNode method) {
        final Set<LabelNode> handlers = Collections.newSetFromMap(new IdentityHashMap<>());
        if (method.tryCatchBlocks != null) {
            for (final TryCatchBlockNode block : method.tryCatchBlocks) {
                if (block.handler != null) {
                    handlers.add(block.handler);
                }
            }
        }
        return handlers;
    }

    private static int firstNonParameterSlot(final MethodNode method) {
        final int argSlotsIncludingThis = Type.getArgumentsAndReturnSizes(method.desc) >> 2;
        return (method.access & Opcodes.ACC_STATIC) != 0 ? argSlotsIncludingThis - 1 : argSlotsIncludingThis;
    }

    private static Map<Integer, Integer> countSlotWrites(final MethodNode method) {
        final Map<Integer, Integer> writes = new HashMap<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof VarInsnNode var) {
                final int op = var.getOpcode();
                if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE) {
                    writes.merge(var.var, 1, Integer::sum);
                    if (op == Opcodes.LSTORE || op == Opcodes.DSTORE) {
                        writes.merge(var.var + 1, 1, Integer::sum);
                    }
                }
            } else if (insn instanceof IincInsnNode iinc) {
                writes.merge(iinc.var, 1, Integer::sum);
            }
        }
        return writes;
    }

    private static int findCallSiteArrayLocal(final MethodNode method, final String owner, final int firstLocalSlot,
        final Map<Integer, Integer> slotWrites, final Set<LabelNode> targetedLabels,
        final Set<AbstractInsnNode> safeGetCallSiteArrayCalls) {
        int found = -1;
        AbstractInsnNode initCall = null;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode call)
                || call.getOpcode() != Opcodes.INVOKESTATIC
                || call.itf
                || !owner.equals(call.owner)
                || !"$getCallSiteArray".equals(call.name)
                || !"()[Lorg/codehaus/groovy/runtime/callsite/CallSite;".equals(call.desc)) {
                continue;
            }
            final AbstractInsnNode next = nextRealInsn(call.getNext(), targetedLabels);
            if (!(next instanceof VarInsnNode store) || store.getOpcode() != Opcodes.ASTORE) {
                continue;
            }
            if (store.var < firstLocalSlot || slotWrites.getOrDefault(store.var, 0) != 1) {
                continue;
            }
            if (found >= 0 && found != store.var) {
                return -1;
            }
            found = store.var;
            initCall = call;
        }
        if (found >= 0 && initCall != null) {
            safeGetCallSiteArrayCalls.add(initCall);
        }
        return found;
    }

    private static final String GET_CALL_SITES = "$getCallSiteArray";
    private static final String CREATE_CALL_SITES = "$createCallSiteArray";
    private static final String CALL_SITE_FIELD = "$callSiteArray";
    private static final String CALL_SITE_ARRAY = "org/codehaus/groovy/runtime/callsite/CallSiteArray";
    private static final String SOFT_REFERENCE = "java/lang/ref/SoftReference";
    private static final int GENERATED_ACCESS = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;

    private static boolean callsOwnCallSiteArray(final ClassNode classNode) {
        for (final MethodNode method : classNode.methods) {
            for (final AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(classNode.name)
                    && call.name.equals(GET_CALL_SITES)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Proves that {@code $getCallSiteArray()} and every helper below it are exactly what Groovy's
     * {@code CallSiteWriter} emits: a lazily created {@code CallSiteArray} of literal names, held by a
     * private {@code SoftReference} field that other methods may only clear directly. Any runtime
     * replacement of {@code $callSiteArray} through handles, reflection, dynamic dispatch, or another
     * class is vetoed by {@link #checkCallSiteReference(Object, Class)} before {@code SoftReference.get()} runs.
     */
    private static boolean hasGeneratedCallSiteArray(final ClassNode classNode) {
        final String owner = classNode.name;
        final String referenceType = "L" + SOFT_REFERENCE + ";";
        boolean declared = false;
        for (final FieldNode field : classNode.fields) {
            if (field.name.equals(CALL_SITE_FIELD)) {
                if (declared || field.access != GENERATED_ACCESS || !field.desc.equals(referenceType)
                    || field.value != null) {
                    return false;
                }
                declared = true;
            }
        }
        if (!declared) {
            return false;
        }
        final String getDescriptor = "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;";
        int creators = 0;
        for (final MethodNode method : classNode.methods) {
            if (method.name.startsWith(CREATE_CALL_SITES)) {
                creators++;
            }
            if (!method.name.equals(GET_CALL_SITES) || !method.desc.equals(getDescriptor)) {
                for (final AbstractInsnNode insn : method.instructions) {
                    // The compiler's __$swapInit() clears the reference. That only makes the helpers run again.
                    if (insn instanceof FieldInsnNode access && access.name.equals(CALL_SITE_FIELD)
                        && (access.getOpcode() != Opcodes.PUTSTATIC || access.getPrevious() == null
                            || access.getPrevious().getOpcode() != Opcodes.ACONST_NULL)) {
                        return false;
                    }
                }
            }
        }

        final String field = " " + owner + "." + CALL_SITE_FIELD + ":" + referenceType;
        final String createDescriptor = "()L" + CALL_SITE_ARRAY + ";";
        if (!List.of(
            Opcodes.GETSTATIC + field,
            Opcodes.IFNULL + " 8",
            Opcodes.GETSTATIC + field,
            Opcodes.INVOKEVIRTUAL + " " + SOFT_REFERENCE + ".get()Ljava/lang/Object;",
            Opcodes.CHECKCAST + " " + CALL_SITE_ARRAY,
            Opcodes.DUP + "",
            Opcodes.ASTORE + " 0",
            Opcodes.IFNONNULL + " 15",
            Opcodes.INVOKESTATIC + " " + owner + "." + CREATE_CALL_SITES + createDescriptor,
            Opcodes.ASTORE + " 0",
            Opcodes.NEW + " " + SOFT_REFERENCE,
            Opcodes.DUP + "",
            Opcodes.ALOAD + " 0",
            Opcodes.INVOKESPECIAL + " " + SOFT_REFERENCE + ".<init>(Ljava/lang/Object;)V",
            Opcodes.PUTSTATIC + field,
            Opcodes.ALOAD + " 0",
            Opcodes.GETFIELD + " " + CALL_SITE_ARRAY + ".array:[Lorg/codehaus/groovy/runtime/callsite/CallSite;",
            Opcodes.ARETURN + "").equals(generatedCode(classNode, GET_CALL_SITES, getDescriptor))) {
            return false;
        }

        // Groovy starts another numbered helper after every 5000 names. Without names there is none.
        final String namesDescriptor = "([Ljava/lang/String;)V";
        final List<String> chunkCalls = new ArrayList<>();
        int size = 0;
        for (int chunk = 1; chunk < creators; chunk++) {
            final String name = CREATE_CALL_SITES + "_" + chunk;
            final List<String> code = generatedCode(classNode, name, namesDescriptor);
            final List<String> expected = new ArrayList<>();
            for (int remaining = code.size() / 4; remaining > 0; remaining--) {
                expected.addAll(List.of(Opcodes.ALOAD + " 0", "int " + size++, "string", Opcodes.AASTORE + ""));
            }
            expected.add(Opcodes.RETURN + "");
            if (!code.equals(expected)) {
                return false;
            }
            chunkCalls.add(Opcodes.ALOAD + " 0");
            chunkCalls.add(Opcodes.INVOKESTATIC + " " + owner + "." + name + namesDescriptor);
        }
        final List<String> create = new ArrayList<>(List.of(
            "int " + size, Opcodes.ANEWARRAY + " java/lang/String", Opcodes.ASTORE + " 0"));
        create.addAll(chunkCalls);
        create.addAll(List.of(
            Opcodes.NEW + " " + CALL_SITE_ARRAY,
            Opcodes.DUP + "",
            "class L" + owner + ";",
            Opcodes.ALOAD + " 0",
            Opcodes.INVOKESPECIAL + " " + CALL_SITE_ARRAY + ".<init>(Ljava/lang/Class;[Ljava/lang/String;)V",
            Opcodes.ARETURN + ""));
        return create.equals(generatedCode(classNode, CREATE_CALL_SITES, createDescriptor));
    }

    /**
     * Renders a generated helper with one entry per instruction, or nothing when it is missing or is not a
     * plain private synthetic method. A jump names the index of its target. Constants that Groovy versions
     * encode differently read the same, and an instruction the helpers never use reads as {@code "?"}.
     */
    private static List<String> generatedCode(final ClassNode classNode, final String name, final String descriptor) {
        final List<String> code = new ArrayList<>();
        for (final MethodNode method : classNode.methods) {
            if (!method.name.equals(name) || !method.desc.equals(descriptor)) {
                continue;
            }
            if (method.access != GENERATED_ACCESS || !method.tryCatchBlocks.isEmpty()) {
                return List.of();
            }
            final Map<LabelNode, Integer> targets = new IdentityHashMap<>();
            int position = 0;
            for (final AbstractInsnNode insn : method.instructions) {
                if (insn instanceof LabelNode label) {
                    targets.put(label, position);
                } else if (insn.getOpcode() >= 0) {
                    position++;
                }
            }
            for (final AbstractInsnNode insn : method.instructions) {
                if (insn.getOpcode() >= 0) {
                    code.add(generatedInstruction(insn, targets));
                }
            }
        }
        return code;
    }

    private static String generatedInstruction(final AbstractInsnNode insn, final Map<LabelNode, Integer> targets) {
        final int constant = nonNegativeIntConstant(insn);
        if (constant >= 0) {
            return "int " + constant;
        }
        final int opcode = insn.getOpcode();
        return switch (insn) {
            case InsnNode ignored -> Integer.toString(opcode);
            case VarInsnNode variable -> opcode + " " + variable.var;
            case TypeInsnNode type -> opcode + " " + type.desc;
            case JumpInsnNode jump -> opcode + " " + targets.get(jump.label);
            case FieldInsnNode field -> opcode + " " + field.owner + "." + field.name + ":" + field.desc;
            case MethodInsnNode call when !call.itf -> opcode + " " + call.owner + "." + call.name + call.desc;
            case LdcInsnNode ldc when ldc.cst instanceof String -> "string";
            case LdcInsnNode ldc when ldc.cst instanceof Type type -> "class " + type.getDescriptor();
            default -> "?";
        };
    }

    private static final String RESPONSE_RENDERER_HELPER =
        "grails/artefact/controller/support/ResponseRenderer$Trait$Helper";
    private static final String RENDER_CONVERTER_HELPER =
        "org/grails/compiler/web/converters/RenderConverterTrait$Trait$Helper";
    private static final String SERVLET_ATTRIBUTES_HELPER =
        "grails/web/api/ServletAttributes$Trait$Helper";
    private static final String CONTROLLER_TRAIT_HELPER =
        "grails/artefact/Controller$Trait$Helper";
    private static final String INDY_OWNER = "org/codehaus/groovy/vmplugin/v8/IndyInterface";
    private static final String INDY_METHOD = "bootstrap";
    private static final String INDY_DESC =
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;I)"
            + "Ljava/lang/invoke/CallSite;";
    private static final int INDY_THIS_CALL = 2;
    private static final int INDY_GROOVY_OBJECT = 4;
    private static final int INDY_IMPLICIT_THIS = 8;

    private static boolean hasCleanGroovyDispatch(final ClassNode classNode) {
        if (!"java/lang/Object".equals(classNode.superName)) {
            return false;
        }
        for (final MethodNode method : classNode.methods) {
            if ("invokeMethod".equals(method.name) || "getProperty".equals(method.name)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Proves that every {@code render} overload on a controller delegates directly to Grails'
     * {@code ResponseRenderer} / {@code RenderConverterTrait} helpers, that {@code render(Map)}
     * delegates to {@code ResponseRenderer$Trait$Helper}, and that neither a custom superclass
     * nor an {@code invokeMethod}/{@code getProperty} override can intercept dispatch.
     */
    private static boolean hasGrailsTraitRender(final ClassNode classNode) {
        if (!hasCleanGroovyDispatch(classNode)) {
            return false;
        }
        boolean foundTraitRenderMap = false;
        for (final MethodNode method : classNode.methods) {
            if (!"render".equals(method.name)) {
                continue;
            }
            if (!isGrailsTraitRenderDelegate(classNode.name, method)) {
                return false;
            }
            if ("(Ljava/util/Map;)V".equals(method.desc)) {
                foundTraitRenderMap = true;
            }
        }
        return foundTraitRenderMap;
    }

    private static boolean hasGrailsTraitRequest(final ClassNode classNode) {
        if (!hasCleanGroovyDispatch(classNode)) {
            return false;
        }
        boolean found = false;
        for (final MethodNode method : classNode.methods) {
            if (!"getRequest".equals(method.name)) {
                continue;
            }
            if (!"()Ljakarta/servlet/http/HttpServletRequest;".equals(method.desc)
                || !isGrailsTraitStaticDelegate(classNode.name, method, SERVLET_ATTRIBUTES_HELPER, "getRequest",
                    "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", Opcodes.ARETURN)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean hasGrailsTraitExceptionHandler(final ClassNode classNode) {
        if (!hasCleanGroovyDispatch(classNode)) {
            return false;
        }
        boolean found = false;
        for (final MethodNode method : classNode.methods) {
            if (!"getExceptionHandlerMethodFor".equals(method.name)) {
                continue;
            }
            if (!"(Ljava/lang/Class;)Ljava/lang/reflect/Method;".equals(method.desc)
                || !isGrailsTraitStaticDelegate(classNode.name, method, CONTROLLER_TRAIT_HELPER,
                    "getExceptionHandlerMethodFor",
                    "(Lgrails/artefact/Controller;Ljava/lang/Class;)Ljava/lang/reflect/Method;", Opcodes.ARETURN)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean isGrailsTraitStaticDelegate(final String owner, final MethodNode method,
        final String helperOwner, final String helperName, final String helperDesc, final int returnOpcode) {
        if ((method.access & Opcodes.ACC_PUBLIC) == 0
            || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0
            || (method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty())) {
            return false;
        }
        final Type[] argTypes = Type.getArgumentTypes(method.desc);
        for (final Type argType : argTypes) {
            if (argType.getSort() != Type.OBJECT && argType.getSort() != Type.ARRAY) {
                return false;
            }
        }
        final List<AbstractInsnNode> ops = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof LineNumberNode || insn instanceof FrameNode || insn instanceof LabelNode
                || insn.getOpcode() == Opcodes.NOP) {
                continue;
            }
            ops.add(insn);
        }
        int cursor = 0;
        if (ops.size() >= 2
            && ops.get(0) instanceof MethodInsnNode getSites
            && getSites.getOpcode() == Opcodes.INVOKESTATIC
            && owner.equals(getSites.owner)
            && "$getCallSiteArray".equals(getSites.name)
            && "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;".equals(getSites.desc)
            && ops.get(1) instanceof VarInsnNode store
            && store.getOpcode() == Opcodes.ASTORE
            && store.var > argTypes.length) {
            cursor = 2;
        }
        if (ops.size() - cursor != argTypes.length + 3) {
            return false;
        }
        for (int slot = 0; slot <= argTypes.length; slot++) {
            final AbstractInsnNode load = ops.get(cursor + slot);
            if (!(load instanceof VarInsnNode var) || var.getOpcode() != Opcodes.ALOAD || var.var != slot) {
                return false;
            }
        }
        final AbstractInsnNode callNode = ops.get(cursor + argTypes.length + 1);
        final AbstractInsnNode retNode = ops.get(cursor + argTypes.length + 2);
        return callNode instanceof MethodInsnNode call
            && call.getOpcode() == Opcodes.INVOKESTATIC
            && !call.itf
            && helperOwner.equals(call.owner)
            && helperName.equals(call.name)
            && helperDesc.equals(call.desc)
            && retNode.getOpcode() == returnOpcode;
    }

    /**
     * Identifies {@code this.request.getAttribute(lit)}, {@code this.request.removeAttribute(lit)},
     * and {@code this.request.setAttribute(lit, lit)} call-site loads when targeting the current
     * {@code HttpServletRequest} via Grails' {@code ServletAttributes} trait (slot 0 never written),
     * preventing attribute mutations on unrelated or shared receivers.
     */
    private static void collectSafeRequestAttributeCalls(final MethodNode method, final Map<Integer, String> sites,
        final int callSiteLocal, final int firstLocalSlot, final Set<LabelNode> targetedLabels,
        final Set<AbstractInsnNode> safeSiteLoads, final Set<AbstractInsnNode> safeClassicCalls,
        final Set<AbstractInsnNode> safeBooleanUnboxCalls, final Set<AbstractInsnNode> safeCompareEqualCalls) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            final AbstractInsnNode afterLoad = matchVarInsn(insn, Opcodes.ALOAD, callSiteLocal, targetedLabels);
            final AbstractInsnNode idxInsn = nextRealInsn(afterLoad, targetedLabels);
            final int idx = nonNegativeIntConstant(idxInsn);
            if (idx < 0) {
                continue;
            }
            final String siteName = sites.get(idx);
            final boolean isSet = "setAttribute".equals(siteName);
            if (!isSet && !"getAttribute".equals(siteName) && !"removeAttribute".equals(siteName)) {
                continue;
            }
            final AbstractInsnNode attrOpLoad = nextRealInsn(idxInsn.getNext(), targetedLabels);
            if (attrOpLoad == null || attrOpLoad.getOpcode() != Opcodes.AALOAD) {
                continue;
            }
            final AbstractInsnNode afterReqArr = matchVarInsn(attrOpLoad.getNext(), Opcodes.ALOAD,
                callSiteLocal, targetedLabels);
            final AbstractInsnNode reqIdxInsn = nextRealInsn(afterReqArr, targetedLabels);
            final int reqIdx = nonNegativeIntConstant(reqIdxInsn);
            if (reqIdx < 0 || !"request".equals(sites.get(reqIdx))) {
                continue;
            }
            final AbstractInsnNode reqLoad = nextRealInsn(reqIdxInsn.getNext(), targetedLabels);
            if (reqLoad == null || reqLoad.getOpcode() != Opcodes.AALOAD) {
                continue;
            }
            AbstractInsnNode cursor = matchVarInsn(reqLoad.getNext(), Opcodes.ALOAD, 0, targetedLabels);
            final AbstractInsnNode reqPropCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(reqPropCall, Opcodes.INVOKEINTERFACE, true,
                "org/codehaus/groovy/runtime/callsite/CallSite", "callGroovyObjectGetProperty",
                "(Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
            final AbstractInsnNode keyArg = nextRealInsn(cursor, targetedLabels);
            if (!isSimpleArrayLiteralValue(keyArg)) {
                continue;
            }
            if (isSet) {
                final AbstractInsnNode valueArg = nextRealInsn(keyArg.getNext(), targetedLabels);
                if (!isSimpleArrayLiteralValue(valueArg)) {
                    continue;
                }
                final AbstractInsnNode attrCall = nextRealInsn(valueArg.getNext(), targetedLabels);
                final AbstractInsnNode afterCall = matchMethodInsn(attrCall, Opcodes.INVOKEINTERFACE, true,
                    "org/codehaus/groovy/runtime/callsite/CallSite", "call",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
                if (afterCall != null) {
                    safeSiteLoads.add(attrOpLoad);
                    safeSiteLoads.add(reqLoad);
                    safeClassicCalls.add(reqPropCall);
                    safeClassicCalls.add(attrCall);
                }
            } else {
                final AbstractInsnNode attrCall = nextRealInsn(keyArg.getNext(), targetedLabels);
                final AbstractInsnNode afterCall = matchMethodInsn(attrCall, Opcodes.INVOKEINTERFACE, true,
                    "org/codehaus/groovy/runtime/callsite/CallSite", "call",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
                if (afterCall != null) {
                    safeSiteLoads.add(attrOpLoad);
                    safeSiteLoads.add(reqLoad);
                    safeClassicCalls.add(reqPropCall);
                    safeClassicCalls.add(attrCall);
                    if ("getAttribute".equals(siteName) && isAllowedMethodsHandledKey(keyArg)) {
                        final AbstractInsnNode maybeUnbox = nextRealInsn(afterCall, targetedLabels);
                        final AbstractInsnNode afterUnbox = matchMethodInsn(maybeUnbox, Opcodes.INVOKESTATIC, false,
                            "org/codehaus/groovy/runtime/typehandling/DefaultTypeTransformation", "booleanUnbox",
                            "(Ljava/lang/Object;)Z", targetedLabels);
                        final AbstractInsnNode branch = nextRealInsn(afterUnbox, targetedLabels);
                        if (branch instanceof JumpInsnNode
                            && (branch.getOpcode() == Opcodes.IFEQ || branch.getOpcode() == Opcodes.IFNE)) {
                            safeBooleanUnboxCalls.add(maybeUnbox);
                        } else {
                            matchAllowedMethodsCompareEqual(method, afterCall, firstLocalSlot, callSiteLocal,
                                targetedLabels, safeCompareEqualCalls);
                        }
                    }
                }
            }
        }
    }

    private static boolean isGrailsTraitRenderDelegate(final String owner, final MethodNode method) {
        if ((method.access & Opcodes.ACC_PUBLIC) == 0
            || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0
            || (method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty())) {
            return false;
        }
        final Type[] argTypes = Type.getArgumentTypes(method.desc);
        if (argTypes.length == 0 || Type.getReturnType(method.desc) != Type.VOID_TYPE) {
            return false;
        }
        for (final Type argType : argTypes) {
            if (argType.getSort() != Type.OBJECT && argType.getSort() != Type.ARRAY) {
                return false;
            }
        }
        final List<AbstractInsnNode> ops = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof LineNumberNode || insn instanceof FrameNode || insn instanceof LabelNode
                || insn.getOpcode() == Opcodes.NOP) {
                continue;
            }
            ops.add(insn);
        }
        int cursor = 0;
        if (ops.size() >= 2
            && ops.get(0) instanceof MethodInsnNode getSites
            && getSites.getOpcode() == Opcodes.INVOKESTATIC
            && owner.equals(getSites.owner)
            && "$getCallSiteArray".equals(getSites.name)
            && "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;".equals(getSites.desc)
            && ops.get(1) instanceof VarInsnNode store
            && store.getOpcode() == Opcodes.ASTORE
            && store.var > argTypes.length) {
            cursor = 2;
        }
        // Expect: ALOAD 0, ALOAD 1..N, INVOKESTATIC <TraitHelper>.render, RETURN.
        if (ops.size() - cursor != argTypes.length + 3) {
            return false;
        }
        for (int slot = 0; slot <= argTypes.length; slot++) {
            final AbstractInsnNode load = ops.get(cursor + slot);
            if (!(load instanceof VarInsnNode var) || var.getOpcode() != Opcodes.ALOAD || var.var != slot) {
                return false;
            }
        }
        final AbstractInsnNode callNode = ops.get(cursor + argTypes.length + 1);
        final AbstractInsnNode retNode = ops.get(cursor + argTypes.length + 2);
        if (!(callNode instanceof MethodInsnNode call)
            || call.getOpcode() != Opcodes.INVOKESTATIC
            || call.itf
            || !"render".equals(call.name)
            || retNode.getOpcode() != Opcodes.RETURN) {
            return false;
        }
        final String expectedParams = method.desc.substring(1); // includes ")V"
        if (RESPONSE_RENDERER_HELPER.equals(call.owner)) {
            return ("(Lgrails/artefact/controller/support/ResponseRenderer;" + expectedParams).equals(call.desc);
        }
        if (RENDER_CONVERTER_HELPER.equals(call.owner)) {
            return "(Lorg/grails/web/converters/Converter;)V".equals(method.desc)
                && "(Lorg/grails/compiler/web/converters/RenderConverterTrait;Lorg/grails/web/converters/Converter;)V"
                    .equals(call.desc);
        }
        return false;
    }

    /**
     * Identifies controller {@code render} call-site loads (and, for named-argument map literals,
     * the {@code ScriptBytecodeAdapter.createMap(Object[])} call and its populating {@code AASTORE}
     * instructions) strictly when the receiver is proven to be {@code this} (slot 0 never written)
     * and the call dispatches directly through {@code CallSite.callCurrent(GroovyObject, Object)},
     * with no branch or exception-handler target entering mid-sequence.
     */
    private static void collectSafeRenderCalls(final MethodNode method, final Map<Integer, String> sites,
        final int callSiteLocal, final Set<LabelNode> targetedLabels,
        final Set<AbstractInsnNode> safeStores, final Set<AbstractInsnNode> safeCreateMapCalls,
        final Set<AbstractInsnNode> safeRenderLoads, final Set<AbstractInsnNode> safeClassicCalls) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            final AbstractInsnNode afterLoad = matchVarInsn(insn, Opcodes.ALOAD, callSiteLocal, targetedLabels);
            final AbstractInsnNode idxInsn = nextRealInsn(afterLoad, targetedLabels);
            final int idx = nonNegativeIntConstant(idxInsn);
            if (idx < 0 || !"render".equals(sites.get(idx))) {
                continue;
            }
            final AbstractInsnNode renderLoad = nextRealInsn(idxInsn.getNext(), targetedLabels);
            if (renderLoad == null || renderLoad.getOpcode() != Opcodes.AALOAD) {
                continue;
            }
            AbstractInsnNode cursor = matchVarInsn(renderLoad.getNext(), Opcodes.ALOAD, 0, targetedLabels);
            final AbstractInsnNode argStart = nextRealInsn(cursor, targetedLabels);
            if (argStart == null) {
                continue;
            }
            // Form 1: this.render("literal")
            if (isSimpleArrayLiteralValue(argStart)) {
                final AbstractInsnNode renderCall = nextRealInsn(argStart.getNext(), targetedLabels);
                if (isCallCurrentOneArg(renderCall)) {
                    safeRenderLoads.add(renderLoad);
                    safeClassicCalls.add(renderCall);
                }
                continue;
            }
            // Form 2: this.render(ScriptBytecodeAdapter.createMap(new Object[] { ... }))
            final int expectedLen = nonNegativeIntConstant(argStart);
            if (expectedLen < 0 || (expectedLen & 1) != 0) {
                continue;
            }
            cursor = matchTypeInsn(argStart.getNext(), Opcodes.ANEWARRAY, "java/lang/Object", targetedLabels);
            if (cursor == null) {
                continue;
            }
            final List<AbstractInsnNode> candidateStores = new ArrayList<>();
            cursor = nextRealInsn(cursor, targetedLabels);
            while (cursor != null) {
                if (cursor instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC
                    && !call.itf
                    && "org/codehaus/groovy/runtime/ScriptBytecodeAdapter".equals(call.owner)
                    && "createMap".equals(call.name)
                    && "([Ljava/lang/Object;)Ljava/util/Map;".equals(call.desc)) {
                    final AbstractInsnNode renderCall = nextRealInsn(call.getNext(), targetedLabels);
                    if (candidateStores.size() == expectedLen && isCallCurrentOneArg(renderCall)) {
                        safeStores.addAll(candidateStores);
                        safeCreateMapCalls.add(call);
                        safeRenderLoads.add(renderLoad);
                        safeClassicCalls.add(renderCall);
                    }
                    break;
                }
                if (cursor.getOpcode() != Opcodes.DUP) {
                    break;
                }
                final AbstractInsnNode indexInsn = nextRealInsn(cursor.getNext(), targetedLabels);
                if (nonNegativeIntConstant(indexInsn) != candidateStores.size()) {
                    break;
                }
                final AbstractInsnNode valueInsn = nextRealInsn(indexInsn.getNext(), targetedLabels);
                if (!isSimpleArrayLiteralValue(valueInsn)) {
                    break;
                }
                final AbstractInsnNode storeInsn = nextRealInsn(valueInsn.getNext(), targetedLabels);
                if (storeInsn == null || storeInsn.getOpcode() != Opcodes.AASTORE) {
                    break;
                }
                candidateStores.add(storeInsn);
                cursor = nextRealInsn(storeInsn.getNext(), targetedLabels);
            }
        }
    }

    private static boolean isCallCurrentOneArg(final AbstractInsnNode node) {
        return node instanceof MethodInsnNode invoke
            && invoke.getOpcode() == Opcodes.INVOKEINTERFACE
            && invoke.itf
            && "org/codehaus/groovy/runtime/callsite/CallSite".equals(invoke.owner)
            && "callCurrent".equals(invoke.name)
            && "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;".equals(invoke.desc);
    }

    /**
     * Verifies Grails 8's generated controller exception-handler dispatch block anchored at a
     * {@code catch (Exception)} handler label: proves that the invoked {@link java.lang.reflect.Method}
     * comes directly from {@code getExceptionHandlerMethodFor(ex.class)} stored in a write-once
     * local, the receiver is {@code this}, and the sole argument array contains only the caught
     * exception local (either cast to {@code Object[]} or wrapped in a fresh 1-element
     * {@code Object[]}), with no external control-flow entry anywhere in the block.
     */
    private static void collectSafeExceptionHandlerInvokes(final MethodNode method, final Map<Integer, String> sites,
        final int callSiteLocal, final int firstLocalSlot, final Map<Integer, Integer> slotWrites,
        final Map<LabelNode, Integer> jumpTargetCounts, final Set<LabelNode> handlerLabels,
        final Set<LabelNode> targetedLabels, final Set<AbstractInsnNode> safeArrayStores,
        final Set<AbstractInsnNode> safeExceptionInvokes, final Set<AbstractInsnNode> safeSiteLoads,
        final Set<AbstractInsnNode> safeClassicCalls, final Set<AbstractInsnNode> safeBooleanUnboxCalls,
        final Set<AbstractInsnNode> safeCastToTypeCalls, final Set<AbstractInsnNode> safeCompareIdenticalCalls) {
        if (method.tryCatchBlocks == null || (method.access & Opcodes.ACC_STATIC) != 0) {
            return;
        }
        for (final LabelNode catchLabel : handlerLabels) {
            if (jumpTargetCounts.getOrDefault(catchLabel, 0) != 0 || !isCatchOnlyExceptionHandler(method, catchLabel)
                || !precededByUnconditionalTransfer(catchLabel)) {
                continue;
            }
            // 1. astore <exLocal> (write-once non-parameter local)
            final AbstractInsnNode exStore = nextRealInsn(catchLabel.getNext(), targetedLabels);
            if (!(exStore instanceof VarInsnNode exStoreVar) || exStoreVar.getOpcode() != Opcodes.ASTORE
                || exStoreVar.var < firstLocalSlot || exStoreVar.var == callSiteLocal
                || slotWrites.getOrDefault(exStoreVar.var, 0) != 1) {
                continue;
            }
            final int exLocal = exStoreVar.var;
            // 2. aload <callSiteLocal>; ldc <getExceptionHandlerMethodFor>; aaload
            final AbstractInsnNode handlerSiteLoad = findCallSiteLoadInsn(exStore.getNext(), callSiteLocal,
                "getExceptionHandlerMethodFor", sites, targetedLabels);
            if (handlerSiteLoad == null) {
                continue;
            }
            // 3. aload_0
            AbstractInsnNode cursor = matchVarInsn(handlerSiteLoad.getNext(), Opcodes.ALOAD, 0, targetedLabels);
            // 4. aload <callSiteLocal>; ldc <class>; aaload
            final AbstractInsnNode classSiteLoad = findCallSiteLoadInsn(cursor, callSiteLocal,
                "class", sites, targetedLabels);
            if (classSiteLoad == null) {
                continue;
            }
            // 5. aload <exLocal>
            cursor = matchVarInsn(classSiteLoad.getNext(), Opcodes.ALOAD, exLocal, targetedLabels);
            // 6. invokeinterface CallSite.callGetProperty:(Ljava/lang/Object;)Ljava/lang/Object;
            final AbstractInsnNode classGetCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(classGetCall, Opcodes.INVOKEINTERFACE, true,
                "org/codehaus/groovy/runtime/callsite/CallSite", "callGetProperty",
                "(Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
            // 7. invokeinterface CallSite.callCurrent:(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;
            final AbstractInsnNode handlerGetCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(handlerGetCall, Opcodes.INVOKEINTERFACE, true,
                "org/codehaus/groovy/runtime/callsite/CallSite", "callCurrent",
                "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
            // 8. ldc Type(Ljava/lang/reflect/Method;)
            cursor = matchTypeLdc(cursor, "Ljava/lang/reflect/Method;", targetedLabels);
            // 9. invokestatic ScriptBytecodeAdapter.castToType:(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            final AbstractInsnNode methodCastCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(methodCastCall, Opcodes.INVOKESTATIC, false,
                "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "castToType",
                "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", targetedLabels);
            // 10. checkcast java/lang/reflect/Method
            cursor = matchTypeInsn(cursor, Opcodes.CHECKCAST, "java/lang/reflect/Method", targetedLabels);
            // 11. astore <methodLocal> (write-once non-parameter local)
            final AbstractInsnNode methodStore = nextRealInsn(cursor, targetedLabels);
            if (!(methodStore instanceof VarInsnNode methodStoreVar) || methodStoreVar.getOpcode() != Opcodes.ASTORE
                || methodStoreVar.var < firstLocalSlot || methodStoreVar.var == callSiteLocal
                || methodStoreVar.var == exLocal || slotWrites.getOrDefault(methodStoreVar.var, 0) != 1) {
                continue;
            }
            final int methodLocal = methodStoreVar.var;
            // 12-14. aload <methodLocal>; invokestatic booleanUnbox; ifeq <notFound>
            cursor = matchVarInsn(methodStore.getNext(), Opcodes.ALOAD, methodLocal, targetedLabels);
            final AbstractInsnNode boolUnboxCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(boolUnboxCall, Opcodes.INVOKESTATIC, false,
                "org/codehaus/groovy/runtime/typehandling/DefaultTypeTransformation", "booleanUnbox",
                "(Ljava/lang/Object;)Z", targetedLabels);
            final AbstractInsnNode ifNullJump = nextRealInsn(cursor, targetedLabels);
            if (!(ifNullJump instanceof JumpInsnNode) || ifNullJump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }
            // 15-16. aload <methodLocal>; aload_0
            cursor = matchVarInsn(ifNullJump.getNext(), Opcodes.ALOAD, methodLocal, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, 0, targetedLabels);
            // 17. aconst_null; aload <exLocal>; invokestatic compareIdentical; ifne <trueLabel>
            cursor = matchSimpleOpcode(cursor, Opcodes.ACONST_NULL, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, exLocal, targetedLabels);
            final AbstractInsnNode compareIdenticalCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(compareIdenticalCall, Opcodes.INVOKESTATIC, false,
                "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "compareIdentical",
                "(Ljava/lang/Object;Ljava/lang/Object;)Z", targetedLabels);
            final AbstractInsnNode ifIdentical = nextRealInsn(cursor, targetedLabels);
            if (!(ifIdentical instanceof JumpInsnNode ifIdenticalJump)
                || ifIdenticalJump.getOpcode() != Opcodes.IFNE) {
                continue;
            }
            final LabelNode trueLabel = ifIdenticalJump.label;
            // 18. aload <exLocal>; instanceof [Ljava/lang/Object;; ifeq <falseLabel>
            cursor = matchVarInsn(ifIdenticalJump.getNext(), Opcodes.ALOAD, exLocal, targetedLabels);
            cursor = matchTypeInsn(cursor, Opcodes.INSTANCEOF, "[Ljava/lang/Object;", targetedLabels);
            final AbstractInsnNode ifNotArray = nextRealInsn(cursor, targetedLabels);
            if (!(ifNotArray instanceof JumpInsnNode ifNotArrayJump)
                || ifNotArrayJump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }
            final LabelNode falseLabel = ifNotArrayJump.label;
            // 19. <trueLabel>: iconst_1; goto <condMerge>
            cursor = matchExpectedSingleTargetLabel(ifNotArrayJump.getNext(), trueLabel, jumpTargetCounts,
                handlerLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_1, targetedLabels);
            final AbstractInsnNode gotoCondMerge = nextRealInsn(cursor, targetedLabels);
            if (!(gotoCondMerge instanceof JumpInsnNode gotoCondMergeJump)
                || gotoCondMergeJump.getOpcode() != Opcodes.GOTO) {
                continue;
            }
            final LabelNode condMerge = gotoCondMergeJump.label;
            // 20. <falseLabel>: iconst_0
            cursor = matchExpectedSingleTargetLabel(gotoCondMergeJump.getNext(), falseLabel, jumpTargetCounts,
                handlerLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_0, targetedLabels);
            // 21. <condMerge>: ifeq <wrapLabel>
            cursor = matchExpectedSingleTargetLabel(cursor, condMerge, jumpTargetCounts, handlerLabels);
            final AbstractInsnNode ifWrap = nextRealInsn(cursor, targetedLabels);
            if (!(ifWrap instanceof JumpInsnNode ifWrapJump) || ifWrapJump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }
            final LabelNode wrapLabel = ifWrapJump.label;
            // 22. aload <exLocal>; ldc [Ljava/lang/Object;; castToType; checkcast [Ljava/lang/Object;; goto <invokeMerge>
            cursor = matchVarInsn(ifWrapJump.getNext(), Opcodes.ALOAD, exLocal, targetedLabels);
            cursor = matchTypeLdc(cursor, "[Ljava/lang/Object;", targetedLabels);
            final AbstractInsnNode arrayCastCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(arrayCastCall, Opcodes.INVOKESTATIC, false,
                "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "castToType",
                "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", targetedLabels);
            cursor = matchTypeInsn(cursor, Opcodes.CHECKCAST, "[Ljava/lang/Object;", targetedLabels);
            final AbstractInsnNode gotoInvoke = nextRealInsn(cursor, targetedLabels);
            if (!(gotoInvoke instanceof JumpInsnNode gotoInvokeJump)
                || gotoInvokeJump.getOpcode() != Opcodes.GOTO) {
                continue;
            }
            final LabelNode invokeMerge = gotoInvokeJump.label;
            // 23. <wrapLabel>: iconst_1; anewarray java/lang/Object; dup; iconst_0; aload <exLocal>; aastore
            cursor = matchExpectedSingleTargetLabel(gotoInvokeJump.getNext(), wrapLabel, jumpTargetCounts,
                handlerLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_1, targetedLabels);
            cursor = matchTypeInsn(cursor, Opcodes.ANEWARRAY, "java/lang/Object", targetedLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.DUP, targetedLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_0, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, exLocal, targetedLabels);
            final AbstractInsnNode storeInsn = nextRealInsn(cursor, targetedLabels);
            if (storeInsn == null || storeInsn.getOpcode() != Opcodes.AASTORE) {
                continue;
            }
            // 24. <invokeMerge>: invokevirtual java/lang/reflect/Method.invoke:(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;
            cursor = matchExpectedSingleTargetLabel(storeInsn.getNext(), invokeMerge, jumpTargetCounts, handlerLabels);
            final AbstractInsnNode invokeInsn = nextRealInsn(cursor, targetedLabels);
            if (invokeInsn instanceof MethodInsnNode call
                && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                && !call.itf
                && "java/lang/reflect/Method".equals(call.owner)
                && "invoke".equals(call.name)
                && "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) {
                safeArrayStores.add(storeInsn);
                safeExceptionInvokes.add(invokeInsn);
                safeSiteLoads.add(handlerSiteLoad);
                safeSiteLoads.add(classSiteLoad);
                safeClassicCalls.add(classGetCall);
                safeClassicCalls.add(handlerGetCall);
                safeBooleanUnboxCalls.add(boolUnboxCall);
                safeCastToTypeCalls.add(methodCastCall);
                safeCastToTypeCalls.add(arrayCastCall);
                safeCompareIdenticalCalls.add(compareIdenticalCall);
            }
        }
    }

    /**
     * Matches Grails' {@code ControllerActionTransformer} cleanup check immediately after
     * {@code request.getAttribute("ALLOWED_METHODS_HANDLED")}:
     * {@code astore tmp; ldc <method.name>; aload tmp; ScriptBytecodeAdapter.compareEqual; ifeq/ifne}.
     */
    private static void matchAllowedMethodsCompareEqual(final MethodNode method, final AbstractInsnNode afterGetAttr,
        final int firstLocalSlot, final int callSiteLocal, final Set<LabelNode> targetedLabels,
        final Set<AbstractInsnNode> safeCompareEqualCalls) {
        final AbstractInsnNode storeNode = nextRealInsn(afterGetAttr, targetedLabels);
        if (!(storeNode instanceof VarInsnNode storeVar) || storeVar.getOpcode() != Opcodes.ASTORE
            || storeVar.var < firstLocalSlot || storeVar.var == callSiteLocal) {
            return;
        }
        final AbstractInsnNode nameNode = nextRealInsn(storeNode.getNext(), targetedLabels);
        if (!(nameNode instanceof LdcInsnNode nameLdc) || !method.name.equals(nameLdc.cst)) {
            return;
        }
        final AbstractInsnNode afterLoad = matchVarInsn(nameNode.getNext(), Opcodes.ALOAD, storeVar.var,
            targetedLabels);
        final AbstractInsnNode compareNode = nextRealInsn(afterLoad, targetedLabels);
        final AbstractInsnNode afterCompare = matchMethodInsn(compareNode, Opcodes.INVOKESTATIC, false,
            "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "compareEqual",
            "(Ljava/lang/Object;Ljava/lang/Object;)Z", targetedLabels);
        final AbstractInsnNode branch = nextRealInsn(afterCompare, targetedLabels);
        if (branch instanceof JumpInsnNode
            && (branch.getOpcode() == Opcodes.IFEQ || branch.getOpcode() == Opcodes.IFNE)) {
            safeCompareEqualCalls.add(compareNode);
        }
    }

    private static boolean isCatchOnlyExceptionHandler(final MethodNode method, final LabelNode catchLabel) {
        boolean matched = false;
        for (final TryCatchBlockNode block : method.tryCatchBlocks) {
            if (block.handler == catchLabel) {
                if (!"java/lang/Exception".equals(block.type) && !"java/lang/Throwable".equals(block.type)) {
                    return false;
                }
                matched = true;
            }
        }
        return matched;
    }

    private static boolean precededByUnconditionalTransfer(final LabelNode label) {
        AbstractInsnNode prev = label.getPrevious();
        while (prev instanceof LineNumberNode || prev instanceof FrameNode || prev instanceof LabelNode) {
            prev = prev.getPrevious();
        }
        if (prev == null) {
            return false;
        }
        final int op = prev.getOpcode();
        return op == Opcodes.GOTO || op == Opcodes.ATHROW || op == Opcodes.TABLESWITCH
            || op == Opcodes.LOOKUPSWITCH || (op >= Opcodes.IRETURN && op <= Opcodes.RETURN);
    }

    private static AbstractInsnNode findCallSiteLoadInsn(final AbstractInsnNode start, final int callSiteLocal,
        final String expectedSite, final Map<Integer, String> sites, final Set<LabelNode> targetedLabels) {
        final AbstractInsnNode afterLoad = matchVarInsn(start, Opcodes.ALOAD, callSiteLocal, targetedLabels);
        final AbstractInsnNode idxInsn = nextRealInsn(afterLoad, targetedLabels);
        final int idx = nonNegativeIntConstant(idxInsn);
        if (idx < 0 || !expectedSite.equals(sites.get(idx))) {
            return null;
        }
        final AbstractInsnNode aaload = nextRealInsn(idxInsn.getNext(), targetedLabels);
        return aaload != null && aaload.getOpcode() == Opcodes.AALOAD ? aaload : null;
    }

    private static AbstractInsnNode matchVarInsn(final AbstractInsnNode start, final int opcode, final int varIndex,
        final Set<LabelNode> targetedLabels) {
        final AbstractInsnNode insn = nextRealInsn(start, targetedLabels);
        return insn instanceof VarInsnNode var && var.getOpcode() == opcode && var.var == varIndex
            ? insn.getNext() : null;
    }

    private static AbstractInsnNode matchSimpleOpcode(final AbstractInsnNode start, final int opcode,
        final Set<LabelNode> targetedLabels) {
        final AbstractInsnNode insn = nextRealInsn(start, targetedLabels);
        return insn != null && insn.getOpcode() == opcode ? insn.getNext() : null;
    }

    private static AbstractInsnNode matchTypeInsn(final AbstractInsnNode start, final int opcode, final String desc,
        final Set<LabelNode> targetedLabels) {
        final AbstractInsnNode insn = nextRealInsn(start, targetedLabels);
        return insn instanceof TypeInsnNode type && type.getOpcode() == opcode && desc.equals(type.desc)
            ? insn.getNext() : null;
    }

    private static AbstractInsnNode matchTypeLdc(final AbstractInsnNode start, final String typeDescriptor,
        final Set<LabelNode> targetedLabels) {
        final AbstractInsnNode insn = nextRealInsn(start, targetedLabels);
        return insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type type
            && typeDescriptor.equals(type.getDescriptor()) ? insn.getNext() : null;
    }

    private static AbstractInsnNode matchMethodInsn(final AbstractInsnNode start, final int opcode, final boolean itf,
        final String owner, final String name, final String desc, final Set<LabelNode> targetedLabels) {
        final AbstractInsnNode insn = nextRealInsn(start, targetedLabels);
        return insn instanceof MethodInsnNode call && call.getOpcode() == opcode && call.itf == itf
            && owner.equals(call.owner) && name.equals(call.name) && desc.equals(call.desc)
            ? insn.getNext() : null;
    }

    private static AbstractInsnNode matchExpectedSingleTargetLabel(AbstractInsnNode node, final LabelNode expected,
        final Map<LabelNode, Integer> jumpTargetCounts, final Set<LabelNode> handlerLabels) {
        if (node == null || jumpTargetCounts.getOrDefault(expected, 0) != 1 || handlerLabels.contains(expected)) {
            return null;
        }
        boolean sawExpected = false;
        while (node != null) {
            if (node instanceof LineNumberNode || node instanceof FrameNode) {
                node = node.getNext();
            } else if (node instanceof LabelNode label) {
                if (label == expected) {
                    sawExpected = true;
                    node = node.getNext();
                } else if (jumpTargetCounts.containsKey(label) || handlerLabels.contains(label)) {
                    return null;
                } else {
                    node = node.getNext();
                }
            } else {
                return sawExpected ? node : null;
            }
        }
        return null;
    }

    private static AbstractInsnNode nextRealInsn(AbstractInsnNode node, final Set<LabelNode> targetedLabels) {
        while (node != null) {
            if (node instanceof LineNumberNode || node instanceof FrameNode) {
                node = node.getNext();
            } else if (node instanceof LabelNode label) {
                if (targetedLabels.contains(label)) {
                    return null;
                }
                node = node.getNext();
            } else {
                return node;
            }
        }
        return null;
    }

    private static int nonNegativeIntConstant(final AbstractInsnNode node) {
        if (node instanceof InsnNode) {
            final int op = node.getOpcode();
            return op >= Opcodes.ICONST_0 && op <= Opcodes.ICONST_5 ? op - Opcodes.ICONST_0 : -1;
        }
        if (node instanceof IntInsnNode intInsn) {
            final int op = intInsn.getOpcode();
            return (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) && intInsn.operand >= 0 ? intInsn.operand : -1;
        }
        return node instanceof LdcInsnNode ldc && ldc.cst instanceof Integer value && value >= 0 ? value : -1;
    }

    private static boolean isSimpleArrayLiteralValue(final AbstractInsnNode node) {
        if (node instanceof InsnNode) {
            return node.getOpcode() == Opcodes.ACONST_NULL;
        }
        if (!(node instanceof LdcInsnNode ldc)) {
            return false;
        }
        final Object cst = ldc.cst;
        return cst instanceof String
            || cst instanceof Integer
            || cst instanceof Float
            || (cst instanceof Type type && type.getSort() != Type.METHOD);
    }

    private static boolean isAllowedMethodsHandledKey(final AbstractInsnNode node) {
        return node instanceof LdcInsnNode ldc && "ALLOWED_METHODS_HANDLED".equals(ldc.cst);
    }

    private static boolean isGroovyIndy(final AbstractInsnNode node, final String callType, final String targetName,
        final int requiredFlags, final int allowedFlags) {
        if (!(node instanceof InvokeDynamicInsnNode indy)
            || !callType.equals(indy.name)
            || indy.bsm == null
            || indy.bsm.getTag() != Opcodes.H_INVOKESTATIC
            || indy.bsm.isInterface()
            || !INDY_OWNER.equals(indy.bsm.getOwner())
            || !INDY_METHOD.equals(indy.bsm.getName())
            || !INDY_DESC.equals(indy.bsm.getDesc())
            || indy.bsmArgs == null
            || indy.bsmArgs.length != 2
            || !targetName.equals(indy.bsmArgs[0])
            || !(indy.bsmArgs[1] instanceof Integer flags)) {
            return false;
        }
        return (flags & ~allowedFlags) == 0 && (flags & requiredFlags) == requiredFlags;
    }

    private static boolean isSafeIndyLiteralArg(final AbstractInsnNode node, final Type expectedType) {
        if (!isSimpleArrayLiteralValue(node)) {
            return false;
        }
        if (node instanceof InsnNode) {
            return expectedType.getSort() == Type.OBJECT || expectedType.getSort() == Type.ARRAY;
        }
        final Object cst = ((LdcInsnNode) node).cst;
        if (cst instanceof String) {
            return "Ljava/lang/String;".equals(expectedType.getDescriptor())
                || "Ljava/lang/Object;".equals(expectedType.getDescriptor())
                || "Ljava/lang/CharSequence;".equals(expectedType.getDescriptor());
        }
        if (cst instanceof Integer) {
            return expectedType.getSort() == Type.INT || "Ljava/lang/Object;".equals(expectedType.getDescriptor());
        }
        if (cst instanceof Float) {
            return expectedType.getSort() == Type.FLOAT || "Ljava/lang/Object;".equals(expectedType.getDescriptor());
        }
        if (cst instanceof Type) {
            return "Ljava/lang/Class;".equals(expectedType.getDescriptor())
                || "Ljava/lang/Object;".equals(expectedType.getDescriptor());
        }
        return false;
    }

    /**
     * Groovy 6 invokedynamic counterpart to {@link #collectSafeRequestAttributeCalls}: recognizes
     * {@code this.request.getAttribute(lit)}, {@code this.request.removeAttribute(lit)}, and
     * {@code this.request.setAttribute(lit, lit)} (plus an immediate boolean truthiness cast on a
     * proven {@code getAttribute} result) when targeting the current {@code HttpServletRequest}
     * via Grails' {@code ServletAttributes} trait.
     */
    private static void collectSafeIndyRequestAttributeCalls(final ClassNode classNode, final MethodNode method,
        final int firstLocalSlot, final Set<LabelNode> targetedLabels, final Set<AbstractInsnNode> safeIndyInsns,
        final Set<AbstractInsnNode> safeCompareEqualCalls) {
        final String ownerDesc = "L" + classNode.name + ";";
        final String reqGetDesc = "(" + ownerDesc + ")Ljava/lang/Object;";
        final int reqAllowedFlags = INDY_GROOVY_OBJECT | INDY_THIS_CALL | INDY_IMPLICIT_THIS;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            final AbstractInsnNode afterThis = matchVarInsn(insn, Opcodes.ALOAD, 0, targetedLabels);
            final AbstractInsnNode reqGet = nextRealInsn(afterThis, targetedLabels);
            if (!isGroovyIndy(reqGet, "getProperty", "request", INDY_GROOVY_OBJECT, reqAllowedFlags)) {
                continue;
            }
            final InvokeDynamicInsnNode reqIndy = (InvokeDynamicInsnNode) reqGet;
            final int reqFlags = (Integer) reqIndy.bsmArgs[1];
            if ((reqFlags & (INDY_THIS_CALL | INDY_IMPLICIT_THIS)) == 0 || !reqGetDesc.equals(reqIndy.desc)) {
                continue;
            }
            final AbstractInsnNode keyArg = nextRealInsn(reqGet.getNext(), targetedLabels);
            if (!isSimpleArrayLiteralValue(keyArg)) {
                continue;
            }
            final AbstractInsnNode next = nextRealInsn(keyArg.getNext(), targetedLabels);
            if (isGroovyIndy(next, "invoke", "getAttribute", 0, 0)
                || isGroovyIndy(next, "invoke", "removeAttribute", 0, 0)) {
                final InvokeDynamicInsnNode attrCall = (InvokeDynamicInsnNode) next;
                final Type[] args = Type.getArgumentTypes(attrCall.desc);
                if (args.length == 2
                    && "Ljava/lang/Object;".equals(args[0].getDescriptor())
                    && isSafeIndyLiteralArg(keyArg, args[1])
                    && "Ljava/lang/Object;".equals(Type.getReturnType(attrCall.desc).getDescriptor())) {
                    safeIndyInsns.add(reqGet);
                    safeIndyInsns.add(attrCall);
                    if ("getAttribute".equals(attrCall.bsmArgs[0]) && isAllowedMethodsHandledKey(keyArg)) {
                        final AbstractInsnNode maybeCast = nextRealInsn(attrCall.getNext(), targetedLabels);
                        if (isGroovyIndy(maybeCast, "cast", "()", 0, 0)
                            && "(Ljava/lang/Object;)Z".equals(((InvokeDynamicInsnNode) maybeCast).desc)) {
                            final AbstractInsnNode branch = nextRealInsn(maybeCast.getNext(), targetedLabels);
                            if (branch instanceof JumpInsnNode
                                && (branch.getOpcode() == Opcodes.IFEQ || branch.getOpcode() == Opcodes.IFNE)) {
                                safeIndyInsns.add(maybeCast);
                            }
                        } else {
                            matchAllowedMethodsCompareEqual(method, attrCall.getNext(), firstLocalSlot, -1,
                                targetedLabels, safeCompareEqualCalls);
                        }
                    }
                }
                continue;
            }
            if (!isSimpleArrayLiteralValue(next)) {
                continue;
            }
            final AbstractInsnNode setCallNode = nextRealInsn(next.getNext(), targetedLabels);
            if (isGroovyIndy(setCallNode, "invoke", "setAttribute", 0, 0)) {
                final InvokeDynamicInsnNode setCall = (InvokeDynamicInsnNode) setCallNode;
                final Type[] args = Type.getArgumentTypes(setCall.desc);
                if (args.length == 3
                    && "Ljava/lang/Object;".equals(args[0].getDescriptor())
                    && isSafeIndyLiteralArg(keyArg, args[1])
                    && isSafeIndyLiteralArg(next, args[2])
                    && "Ljava/lang/Object;".equals(Type.getReturnType(setCall.desc).getDescriptor())) {
                    safeIndyInsns.add(reqGet);
                    safeIndyInsns.add(setCall);
                }
            }
        }
    }

    /**
     * Groovy 6 invokedynamic counterpart to {@link #collectSafeRenderCalls}: recognizes controller
     * {@code this.render("literal")} and {@code this.render(ScriptBytecodeAdapter.createMap(...))}
     * when dispatched through {@code IndyInterface.bootstrap} with {@code THIS_CALL} on slot 0.
     */
    private static void collectSafeIndyRenderCalls(final ClassNode classNode, final MethodNode method,
        final Set<LabelNode> targetedLabels, final Set<AbstractInsnNode> safeStores,
        final Set<AbstractInsnNode> safeCreateMapCalls, final Set<AbstractInsnNode> safeIndyInsns) {
        final String ownerDesc = "L" + classNode.name + ";";
        final int renderAllowedFlags = INDY_THIS_CALL | INDY_IMPLICIT_THIS;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            final AbstractInsnNode afterThis = matchVarInsn(insn, Opcodes.ALOAD, 0, targetedLabels);
            final AbstractInsnNode argStart = nextRealInsn(afterThis, targetedLabels);
            if (argStart == null) {
                continue;
            }
            // Form 1: this.render("literal")
            if (isSimpleArrayLiteralValue(argStart)) {
                final AbstractInsnNode renderNode = nextRealInsn(argStart.getNext(), targetedLabels);
                if (isGroovyIndy(renderNode, "invoke", "render", INDY_THIS_CALL, renderAllowedFlags)) {
                    final InvokeDynamicInsnNode renderCall = (InvokeDynamicInsnNode) renderNode;
                    final Type[] args = Type.getArgumentTypes(renderCall.desc);
                    final String retDesc = Type.getReturnType(renderCall.desc).getDescriptor();
                    if (args.length == 2
                        && ownerDesc.equals(args[0].getDescriptor())
                        && isSafeIndyLiteralArg(argStart, args[1])
                        && ("Ljava/lang/Object;".equals(retDesc) || "V".equals(retDesc))) {
                        safeIndyInsns.add(renderCall);
                    }
                }
                continue;
            }
            // Form 2: this.render(ScriptBytecodeAdapter.createMap(new Object[] { ... }))
            final int expectedLen = nonNegativeIntConstant(argStart);
            if (expectedLen < 0 || (expectedLen & 1) != 0) {
                continue;
            }
            AbstractInsnNode cursor = matchTypeInsn(argStart.getNext(), Opcodes.ANEWARRAY, "java/lang/Object",
                targetedLabels);
            if (cursor == null) {
                continue;
            }
            final List<AbstractInsnNode> candidateStores = new ArrayList<>();
            cursor = nextRealInsn(cursor, targetedLabels);
            while (cursor != null) {
                if (cursor instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC
                    && !call.itf
                    && "org/codehaus/groovy/runtime/ScriptBytecodeAdapter".equals(call.owner)
                    && "createMap".equals(call.name)
                    && "([Ljava/lang/Object;)Ljava/util/Map;".equals(call.desc)) {
                    final AbstractInsnNode renderNode = nextRealInsn(call.getNext(), targetedLabels);
                    if (candidateStores.size() == expectedLen
                        && isGroovyIndy(renderNode, "invoke", "render", INDY_THIS_CALL, renderAllowedFlags)) {
                        final InvokeDynamicInsnNode renderCall = (InvokeDynamicInsnNode) renderNode;
                        final Type[] args = Type.getArgumentTypes(renderCall.desc);
                        final String retDesc = Type.getReturnType(renderCall.desc).getDescriptor();
                        if (args.length == 2
                            && ownerDesc.equals(args[0].getDescriptor())
                            && ("Ljava/util/Map;".equals(args[1].getDescriptor())
                                || "Ljava/lang/Object;".equals(args[1].getDescriptor()))
                            && ("Ljava/lang/Object;".equals(retDesc) || "V".equals(retDesc))) {
                            safeStores.addAll(candidateStores);
                            safeCreateMapCalls.add(call);
                            safeIndyInsns.add(renderCall);
                        }
                    }
                    break;
                }
                if (cursor.getOpcode() != Opcodes.DUP) {
                    break;
                }
                final AbstractInsnNode indexInsn = nextRealInsn(cursor.getNext(), targetedLabels);
                if (nonNegativeIntConstant(indexInsn) != candidateStores.size()) {
                    break;
                }
                final AbstractInsnNode valueInsn = nextRealInsn(indexInsn.getNext(), targetedLabels);
                if (!isSimpleArrayLiteralValue(valueInsn)) {
                    break;
                }
                final AbstractInsnNode storeInsn = nextRealInsn(valueInsn.getNext(), targetedLabels);
                if (storeInsn == null || storeInsn.getOpcode() != Opcodes.AASTORE) {
                    break;
                }
                candidateStores.add(storeInsn);
                cursor = nextRealInsn(storeInsn.getNext(), targetedLabels);
            }
        }
    }

    /**
     * Groovy 6 invokedynamic counterpart to {@link #collectSafeExceptionHandlerInvokes}: verifies
     * Grails 9's generated controller {@code catch (Exception)} dispatch block anchored at a
     * catch-only handler label.
     */
    private static void collectSafeIndyExceptionHandlerInvokes(final ClassNode classNode, final MethodNode method,
        final int firstLocalSlot, final Map<Integer, Integer> slotWrites,
        final Map<LabelNode, Integer> jumpTargetCounts, final Set<LabelNode> handlerLabels,
        final Set<LabelNode> targetedLabels, final Set<AbstractInsnNode> safeArrayStores,
        final Set<AbstractInsnNode> safeExceptionInvokes, final Set<AbstractInsnNode> safeIndyInsns,
        final Set<AbstractInsnNode> safeCompareIdenticalCalls) {
        if (method.tryCatchBlocks == null || (method.access & Opcodes.ACC_STATIC) != 0) {
            return;
        }
        final String ownerDesc = "L" + classNode.name + ";";
        final String handlerCallDesc = "(" + ownerDesc + "Ljava/lang/Object;)Ljava/lang/Object;";
        final int handlerAllowedFlags = INDY_THIS_CALL | INDY_IMPLICIT_THIS;
        for (final LabelNode catchLabel : handlerLabels) {
            if (jumpTargetCounts.getOrDefault(catchLabel, 0) != 0 || !isCatchOnlyExceptionHandler(method, catchLabel)
                || !precededByUnconditionalTransfer(catchLabel)) {
                continue;
            }
            // 1. astore <exLocal> (write-once non-parameter local)
            final AbstractInsnNode exStore = nextRealInsn(catchLabel.getNext(), targetedLabels);
            if (!(exStore instanceof VarInsnNode exStoreVar) || exStoreVar.getOpcode() != Opcodes.ASTORE
                || exStoreVar.var < firstLocalSlot
                || slotWrites.getOrDefault(exStoreVar.var, 0) != 1) {
                continue;
            }
            final int exLocal = exStoreVar.var;
            // 2-3. aload_0; aload <exLocal>
            AbstractInsnNode cursor = matchVarInsn(exStore.getNext(), Opcodes.ALOAD, 0, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, exLocal, targetedLabels);
            // 4. invokedynamic getProperty "class" (Ljava/lang/Exception;|Ljava/lang/Throwable;|Ljava/lang/Object;)Ljava/lang/Object;
            final AbstractInsnNode classPropNode = nextRealInsn(cursor, targetedLabels);
            if (!isGroovyIndy(classPropNode, "getProperty", "class", 0, 0)) {
                continue;
            }
            final String classPropDesc = ((InvokeDynamicInsnNode) classPropNode).desc;
            if (!"(Ljava/lang/Exception;)Ljava/lang/Object;".equals(classPropDesc)
                && !"(Ljava/lang/Throwable;)Ljava/lang/Object;".equals(classPropDesc)
                && !"(Ljava/lang/Object;)Ljava/lang/Object;".equals(classPropDesc)) {
                continue;
            }
            // 5. invokedynamic invoke "getExceptionHandlerMethodFor" (L<owner>;Ljava/lang/Object;)Ljava/lang/Object;
            final AbstractInsnNode handlerCallNode = nextRealInsn(classPropNode.getNext(), targetedLabels);
            if (!isGroovyIndy(handlerCallNode, "invoke", "getExceptionHandlerMethodFor",
                INDY_THIS_CALL, handlerAllowedFlags)
                || !handlerCallDesc.equals(((InvokeDynamicInsnNode) handlerCallNode).desc)) {
                continue;
            }
            // 6. invokedynamic cast "()" (Ljava/lang/Object;)Ljava/lang/reflect/Method;
            final AbstractInsnNode methodCastNode = nextRealInsn(handlerCallNode.getNext(), targetedLabels);
            if (!isGroovyIndy(methodCastNode, "cast", "()", 0, 0)
                || !"(Ljava/lang/Object;)Ljava/lang/reflect/Method;".equals(((InvokeDynamicInsnNode) methodCastNode).desc)) {
                continue;
            }
            // 7. astore <methodLocal> (write-once non-parameter local != exLocal)
            final AbstractInsnNode methodStore = nextRealInsn(methodCastNode.getNext(), targetedLabels);
            if (!(methodStore instanceof VarInsnNode methodStoreVar) || methodStoreVar.getOpcode() != Opcodes.ASTORE
                || methodStoreVar.var < firstLocalSlot
                || methodStoreVar.var == exLocal
                || slotWrites.getOrDefault(methodStoreVar.var, 0) != 1) {
                continue;
            }
            final int methodLocal = methodStoreVar.var;
            // 8-10. aload <methodLocal>; invokedynamic cast (Ljava/lang/reflect/Method;)Z; ifeq <notFound>
            cursor = matchVarInsn(methodStore.getNext(), Opcodes.ALOAD, methodLocal, targetedLabels);
            final AbstractInsnNode boolCastNode = nextRealInsn(cursor, targetedLabels);
            if (!isGroovyIndy(boolCastNode, "cast", "()", 0, 0)
                || !"(Ljava/lang/reflect/Method;)Z".equals(((InvokeDynamicInsnNode) boolCastNode).desc)) {
                continue;
            }
            final AbstractInsnNode ifNullJump = nextRealInsn(boolCastNode.getNext(), targetedLabels);
            if (!(ifNullJump instanceof JumpInsnNode) || ifNullJump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }
            // 11-12. aload <methodLocal>; aload_0
            cursor = matchVarInsn(ifNullJump.getNext(), Opcodes.ALOAD, methodLocal, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, 0, targetedLabels);
            // 13. aconst_null; aload <exLocal>; invokestatic compareIdentical; ifne <trueLabel>
            cursor = matchSimpleOpcode(cursor, Opcodes.ACONST_NULL, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, exLocal, targetedLabels);
            final AbstractInsnNode compareIdenticalCall = nextRealInsn(cursor, targetedLabels);
            cursor = matchMethodInsn(compareIdenticalCall, Opcodes.INVOKESTATIC, false,
                "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "compareIdentical",
                "(Ljava/lang/Object;Ljava/lang/Object;)Z", targetedLabels);
            final AbstractInsnNode ifIdentical = nextRealInsn(cursor, targetedLabels);
            if (!(ifIdentical instanceof JumpInsnNode ifIdenticalJump)
                || ifIdenticalJump.getOpcode() != Opcodes.IFNE) {
                continue;
            }
            final LabelNode trueLabel = ifIdenticalJump.label;
            // 14. aload <exLocal>; instanceof [Ljava/lang/Object;; ifeq <falseLabel>
            cursor = matchVarInsn(ifIdenticalJump.getNext(), Opcodes.ALOAD, exLocal, targetedLabels);
            cursor = matchTypeInsn(cursor, Opcodes.INSTANCEOF, "[Ljava/lang/Object;", targetedLabels);
            final AbstractInsnNode ifNotArray = nextRealInsn(cursor, targetedLabels);
            if (!(ifNotArray instanceof JumpInsnNode ifNotArrayJump)
                || ifNotArrayJump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }
            final LabelNode falseLabel = ifNotArrayJump.label;
            // 15. <trueLabel>: iconst_1; goto <condMerge>
            cursor = matchExpectedSingleTargetLabel(ifNotArrayJump.getNext(), trueLabel, jumpTargetCounts,
                handlerLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_1, targetedLabels);
            final AbstractInsnNode gotoCondMerge = nextRealInsn(cursor, targetedLabels);
            if (!(gotoCondMerge instanceof JumpInsnNode gotoCondMergeJump)
                || gotoCondMergeJump.getOpcode() != Opcodes.GOTO) {
                continue;
            }
            final LabelNode condMerge = gotoCondMergeJump.label;
            // 16. <falseLabel>: iconst_0
            cursor = matchExpectedSingleTargetLabel(gotoCondMergeJump.getNext(), falseLabel, jumpTargetCounts,
                handlerLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_0, targetedLabels);
            // 17. <condMerge>: ifeq <wrapLabel>
            cursor = matchExpectedSingleTargetLabel(cursor, condMerge, jumpTargetCounts, handlerLabels);
            final AbstractInsnNode ifWrap = nextRealInsn(cursor, targetedLabels);
            if (!(ifWrap instanceof JumpInsnNode ifWrapJump) || ifWrapJump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }
            final LabelNode wrapLabel = ifWrapJump.label;
            // 18. aload <exLocal>; invokedynamic cast (Ljava/lang/Exception;)[Ljava/lang/Object;; goto <invokeMerge>
            cursor = matchVarInsn(ifWrapJump.getNext(), Opcodes.ALOAD, exLocal, targetedLabels);
            final AbstractInsnNode arrayCastNode = nextRealInsn(cursor, targetedLabels);
            if (!isGroovyIndy(arrayCastNode, "cast", "()", 0, 0)) {
                continue;
            }
            final String arrayCastDesc = ((InvokeDynamicInsnNode) arrayCastNode).desc;
            if (!"(Ljava/lang/Exception;)[Ljava/lang/Object;".equals(arrayCastDesc)
                && !"(Ljava/lang/Throwable;)[Ljava/lang/Object;".equals(arrayCastDesc)
                && !"(Ljava/lang/Object;)[Ljava/lang/Object;".equals(arrayCastDesc)) {
                continue;
            }
            final AbstractInsnNode gotoInvoke = nextRealInsn(arrayCastNode.getNext(), targetedLabels);
            if (!(gotoInvoke instanceof JumpInsnNode gotoInvokeJump)
                || gotoInvokeJump.getOpcode() != Opcodes.GOTO) {
                continue;
            }
            final LabelNode invokeMerge = gotoInvokeJump.label;
            // 19. <wrapLabel>: iconst_1; anewarray java/lang/Object; dup; iconst_0; aload <exLocal>; aastore
            cursor = matchExpectedSingleTargetLabel(gotoInvokeJump.getNext(), wrapLabel, jumpTargetCounts,
                handlerLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_1, targetedLabels);
            cursor = matchTypeInsn(cursor, Opcodes.ANEWARRAY, "java/lang/Object", targetedLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.DUP, targetedLabels);
            cursor = matchSimpleOpcode(cursor, Opcodes.ICONST_0, targetedLabels);
            cursor = matchVarInsn(cursor, Opcodes.ALOAD, exLocal, targetedLabels);
            final AbstractInsnNode storeInsn = nextRealInsn(cursor, targetedLabels);
            if (storeInsn == null || storeInsn.getOpcode() != Opcodes.AASTORE) {
                continue;
            }
            // 20. <invokeMerge>: invokevirtual java/lang/reflect/Method.invoke:(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;
            cursor = matchExpectedSingleTargetLabel(storeInsn.getNext(), invokeMerge, jumpTargetCounts, handlerLabels);
            final AbstractInsnNode invokeInsn = nextRealInsn(cursor, targetedLabels);
            if (invokeInsn instanceof MethodInsnNode call
                && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                && !call.itf
                && "java/lang/reflect/Method".equals(call.owner)
                && "invoke".equals(call.name)
                && "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) {
                safeArrayStores.add(storeInsn);
                safeExceptionInvokes.add(invokeInsn);
                safeIndyInsns.add(classPropNode);
                safeIndyInsns.add(handlerCallNode);
                safeIndyInsns.add(methodCastNode);
                safeIndyInsns.add(boolCastNode);
                safeIndyInsns.add(arrayCastNode);
                safeCompareIdenticalCalls.add(compareIdenticalCall);
            }
        }
    }

    private static byte[] mask(final byte[] bytes, final List<Literal> values) {
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    @Override public void visitLdcInsn(final Object value) {
                        if (value instanceof String text) {
                            values.add(new Literal(name + descriptor, text));
                            super.visitLdcInsn("");
                        } else {
                            super.visitLdcInsn(value);
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }
}
