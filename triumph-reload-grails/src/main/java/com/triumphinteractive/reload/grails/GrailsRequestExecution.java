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
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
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

    private static ConcurrentHashMap<String, Observation> callsFor(final Class<?> owner) {
        return CALLS.computeIfAbsent(owner, ignored -> new ConcurrentHashMap<>());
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
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override public MethodVisitor visitMethod(final int access, final String name, final String desc,
                final String signature, final String[] exceptions) {
                final MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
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
        return result != null && mayRetainValue(candidate, result.method()) ? null : result;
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
                    @Override public void visitLdcInsn(final Object value) {
                        if (index != null && value instanceof String site) {
                            names.merge(index, site, (a, b) -> "");
                        }
                        index = value instanceof Integer number ? number : null;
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
            final int callSiteLocal = webMethod
                ? findCallSiteArrayLocal(methodNode, classNode.name, firstLocalSlot, slotWrites, targetedLabels)
                : -1;
            final Set<AbstractInsnNode> safeArrayStores = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeCreateMapCalls = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeSiteLoads = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<AbstractInsnNode> safeExceptionInvokes = Collections.newSetFromMap(new IdentityHashMap<>());
            if (webMethod && callSiteLocal >= 0 && (methodNode.access & Opcodes.ACC_STATIC) == 0
                && slotWrites.getOrDefault(0, 0) == 0) {
                if (hasGrailsTraitRequest(classNode)) {
                    collectSafeRequestAttributeCalls(methodNode, sites, callSiteLocal, targetedLabels, safeSiteLoads);
                }
                if (controller) {
                    if (hasGrailsTraitRender(classNode)) {
                        collectSafeRenderCalls(methodNode, sites, callSiteLocal, targetedLabels,
                            safeArrayStores, safeCreateMapCalls, safeSiteLoads);
                    }
                    if (hasGrailsTraitExceptionHandler(classNode)) {
                        collectSafeExceptionHandlerInvokes(methodNode, sites, callSiteLocal, firstLocalSlot,
                            slotWrites, jumpTargetCounts, handlerLabels, targetedLabels,
                            safeArrayStores, safeExceptionInvokes, safeSiteLoads);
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
                if (insn instanceof FieldInsnNode || insn instanceof InvokeDynamicInsnNode) {
                    // Field access includes reads of maps/lazy fields; unknown invokedynamic
                    // bootstrap targets include property writes and require normal refresh.
                    unsafe = true;
                    callSiteLoaded = false;
                    callSiteIndex = null;
                } else if (insn instanceof VarInsnNode var && var.getOpcode() == Opcodes.ALOAD
                    && callSiteLocal >= 0 && var.var == callSiteLocal) {
                    callSiteLoaded = true;
                    callSiteIndex = null;
                } else if (insn instanceof LdcInsnNode ldc) {
                    callSiteIndex = callSiteLoaded && ldc.cst instanceof Integer number ? number : null;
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
                    } else if (opcode == Opcodes.AALOAD) {
                        final String site = callSiteIndex != null ? sites.get(callSiteIndex) : null;
                        unsafe |= !webMethod || site == null || !REQUEST_SITES.contains(site)
                            || !safeSiteLoads.contains(insn);
                    }
                    callSiteLoaded = false;
                    callSiteIndex = null;
                } else if (insn instanceof MethodInsnNode call) {
                    if (!(call.owner.equals(classNode.name) && call.name.equals("$getCallSiteArray"))) {
                        unsafe |= !webMethod || !switch (call.owner) {
                            case "org/codehaus/groovy/runtime/callsite/CallSite" ->
                                call.name.equals("call") || call.name.equals("callCurrent")
                                    || call.name.equals("callGetProperty")
                                    || call.name.equals("callGroovyObjectGetProperty");
                            case "org/codehaus/groovy/runtime/typehandling/DefaultTypeTransformation" ->
                                call.name.equals("booleanUnbox");
                            case "org/codehaus/groovy/runtime/ScriptBytecodeAdapter" ->
                                call.name.equals("createMap")
                                    ? safeCreateMapCalls.contains(call)
                                    : Set.of("compareEqual", "compareIdentical", "castToType").contains(call.name);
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
        final Map<Integer, Integer> slotWrites, final Set<LabelNode> targetedLabels) {
        int found = -1;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode call)
                || call.getOpcode() != Opcodes.INVOKESTATIC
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
        }
        return found;
    }

    private static final String RESPONSE_RENDERER_HELPER =
        "grails/artefact/controller/support/ResponseRenderer$Trait$Helper";
    private static final String RENDER_CONVERTER_HELPER =
        "org/grails/compiler/web/converters/RenderConverterTrait$Trait$Helper";
    private static final String SERVLET_ATTRIBUTES_HELPER =
        "grails/web/api/ServletAttributes$Trait$Helper";
    private static final String CONTROLLER_TRAIT_HELPER =
        "grails/artefact/Controller$Trait$Helper";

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
        final int callSiteLocal, final Set<LabelNode> targetedLabels, final Set<AbstractInsnNode> safeSiteLoads) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            final AbstractInsnNode afterLoad = matchVarInsn(insn, Opcodes.ALOAD, callSiteLocal, targetedLabels);
            final AbstractInsnNode ldcInsn = nextRealInsn(afterLoad, targetedLabels);
            if (!(ldcInsn instanceof LdcInsnNode ldc) || !(ldc.cst instanceof Integer idx)) {
                continue;
            }
            final String siteName = sites.get(idx);
            final boolean isSet = "setAttribute".equals(siteName);
            if (!isSet && !"getAttribute".equals(siteName) && !"removeAttribute".equals(siteName)) {
                continue;
            }
            final AbstractInsnNode attrOpLoad = nextRealInsn(ldcInsn.getNext(), targetedLabels);
            if (attrOpLoad == null || attrOpLoad.getOpcode() != Opcodes.AALOAD) {
                continue;
            }
            final AbstractInsnNode afterReqArr = matchVarInsn(attrOpLoad.getNext(), Opcodes.ALOAD,
                callSiteLocal, targetedLabels);
            final AbstractInsnNode reqLdc = nextRealInsn(afterReqArr, targetedLabels);
            if (!(reqLdc instanceof LdcInsnNode reqIdxLdc) || !(reqIdxLdc.cst instanceof Integer reqIdx)
                || !"request".equals(sites.get(reqIdx))) {
                continue;
            }
            final AbstractInsnNode reqLoad = nextRealInsn(reqLdc.getNext(), targetedLabels);
            if (reqLoad == null || reqLoad.getOpcode() != Opcodes.AALOAD) {
                continue;
            }
            AbstractInsnNode cursor = matchVarInsn(reqLoad.getNext(), Opcodes.ALOAD, 0, targetedLabels);
            cursor = matchMethodInsn(cursor, Opcodes.INVOKEINTERFACE, true,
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
                final AbstractInsnNode afterCall = matchMethodInsn(valueArg.getNext(), Opcodes.INVOKEINTERFACE, true,
                    "org/codehaus/groovy/runtime/callsite/CallSite", "call",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
                if (afterCall != null) {
                    safeSiteLoads.add(attrOpLoad);
                    safeSiteLoads.add(reqLoad);
                }
            } else {
                final AbstractInsnNode afterCall = matchMethodInsn(keyArg.getNext(), Opcodes.INVOKEINTERFACE, true,
                    "org/codehaus/groovy/runtime/callsite/CallSite", "call",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
                if (afterCall != null) {
                    safeSiteLoads.add(attrOpLoad);
                    safeSiteLoads.add(reqLoad);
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
        final Set<AbstractInsnNode> safeRenderLoads) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            final AbstractInsnNode afterLoad = matchVarInsn(insn, Opcodes.ALOAD, callSiteLocal, targetedLabels);
            final AbstractInsnNode ldcInsn = nextRealInsn(afterLoad, targetedLabels);
            if (!(ldcInsn instanceof LdcInsnNode ldc) || !(ldc.cst instanceof Integer idx)
                || !"render".equals(sites.get(idx))) {
                continue;
            }
            final AbstractInsnNode renderLoad = nextRealInsn(ldcInsn.getNext(), targetedLabels);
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
                }
                continue;
            }
            // Form 2: this.render(ScriptBytecodeAdapter.createMap(new Object[] { ... }))
            if (!isNonNegativeIntConstant(argStart)) {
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
                    if (isCallCurrentOneArg(renderCall)) {
                        safeStores.addAll(candidateStores);
                        safeCreateMapCalls.add(call);
                        safeRenderLoads.add(renderLoad);
                    }
                    break;
                }
                if (cursor.getOpcode() != Opcodes.DUP) {
                    break;
                }
                final AbstractInsnNode indexInsn = nextRealInsn(cursor.getNext(), targetedLabels);
                if (!isNonNegativeIntConstant(indexInsn)) {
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
        final Set<AbstractInsnNode> safeExceptionInvokes, final Set<AbstractInsnNode> safeSiteLoads) {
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
            cursor = matchMethodInsn(cursor, Opcodes.INVOKEINTERFACE, true,
                "org/codehaus/groovy/runtime/callsite/CallSite", "callGetProperty",
                "(Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
            // 7. invokeinterface CallSite.callCurrent:(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;
            cursor = matchMethodInsn(cursor, Opcodes.INVOKEINTERFACE, true,
                "org/codehaus/groovy/runtime/callsite/CallSite", "callCurrent",
                "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", targetedLabels);
            // 8. ldc Type(Ljava/lang/reflect/Method;)
            cursor = matchTypeLdc(cursor, "Ljava/lang/reflect/Method;", targetedLabels);
            // 9. invokestatic ScriptBytecodeAdapter.castToType:(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            cursor = matchMethodInsn(cursor, Opcodes.INVOKESTATIC, false,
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
            cursor = matchMethodInsn(cursor, Opcodes.INVOKESTATIC, false,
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
            cursor = matchMethodInsn(cursor, Opcodes.INVOKESTATIC, false,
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
            cursor = matchMethodInsn(cursor, Opcodes.INVOKESTATIC, false,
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
            }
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
        final AbstractInsnNode ldcInsn = nextRealInsn(afterLoad, targetedLabels);
        if (!(ldcInsn instanceof LdcInsnNode ldc) || !(ldc.cst instanceof Integer idx)
            || !expectedSite.equals(sites.get(idx))) {
            return null;
        }
        final AbstractInsnNode aaload = nextRealInsn(ldcInsn.getNext(), targetedLabels);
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

    private static boolean isNonNegativeIntConstant(final AbstractInsnNode node) {
        if (node instanceof InsnNode) {
            final int op = node.getOpcode();
            return op >= Opcodes.ICONST_0 && op <= Opcodes.ICONST_5;
        }
        if (node instanceof IntInsnNode intInsn) {
            final int op = intInsn.getOpcode();
            return (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) && intInsn.operand >= 0;
        }
        return node instanceof LdcInsnNode ldc && ldc.cst instanceof Integer value && value >= 0;
    }

    private static boolean isSimpleArrayLiteralValue(final AbstractInsnNode node) {
        if (node instanceof InsnNode) {
            return node.getOpcode() == Opcodes.ACONST_NULL;
        }
        return node instanceof LdcInsnNode ldc && !(ldc.cst instanceof Long) && !(ldc.cst instanceof Double);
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
