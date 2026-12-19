package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.agent.InstrumentationHolder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** A single literal size limit in a plain Validateable command's existing constraints closure. */
record GrailsCommandConstraints(Class<?> closure, Class<?> root, Method clear) {
    static GrailsCommandConstraints detect(final Path source, final Class<?> closure,
        final byte[] previous, final byte[] candidate) {
        if (!source.getFileName().toString().endsWith("Command.groovy")
            || !source.toAbsolutePath().normalize().toString().replace('\\', '/').contains("/grails-app/controllers/")
            || !closure.getName().contains("$__clinit__closure")
            || !closure.getSuperclass().getName().equals("groovy.lang.Closure")) {
            return null;
        }
        final Class<?> root = closure.getEnclosingClass();
        if (root == null || root.getSuperclass() != Object.class || root.getClassLoader() != closure.getClassLoader()
            || !source.getFileName().toString().equals(root.getSimpleName() + ".groovy")
            || !closure.getName().startsWith(root.getName() + "$__clinit__closure")
            || Arrays.stream(root.getInterfaces()).noneMatch(t -> t.getName().equals("grails.validation.Validateable"))
            || Arrays.stream(root.getInterfaces()).anyMatch(t -> !java.util.Set.of("groovy.lang.GroovyObject",
                "grails.validation.Validateable", "grails.validation.Validateable$Trait$FieldHelper").contains(t.getName()))) {
            return null;
        }
        if (Arrays.stream(root.getDeclaredMethods()).anyMatch(m -> !m.isSynthetic()
                && Arrays.stream(m.getDeclaredAnnotations()).noneMatch(a ->
                    a.annotationType().getName().equals("groovy.transform.Generated")))
            || Arrays.stream(root.getDeclaredFields()).anyMatch(field -> Modifier.isStatic(field.getModifiers())
                && !field.isSynthetic() && !field.getName().equals("constraints")
                && !field.getName().equals("grails_validation_Validateable__constraintsMapInternal"))) {
            return null;
        }
        try {
            final Method clear = root.getDeclaredMethod("clearConstraintsMapCache");
            if (!Modifier.isStatic(clear.getModifiers()) || clear.getReturnType() != void.class
                || Arrays.stream(clear.getDeclaredAnnotations()).noneMatch(a ->
                    a.annotationType().getName().equals("org.codehaus.groovy.transform.trait.Traits$TraitBridge"))) {
                return null;
            }
            final var before = shape(root, closure, previous);
            final var after = shape(root, closure, candidate);
            return before != null && after != null && before.limit != after.limit
                && Arrays.equals(before.bytes, after.bytes) ? new GrailsCommandConstraints(closure, root, clear) : null;
        } catch (ReflectiveOperationException unsupported) {
            return null;
        }
    }

    // Subclasses cache inherited constraints separately. Require real servlet use of both
    // validate() and this closure, and veto any startup or non-request consumer.
    boolean eligible(final boolean requireHit) {
        return GrailsRequestExecution.commandUse(root, closure, requireHit)
            && InstrumentationHolder.get().map(agent -> Arrays.stream(agent.getAllLoadedClasses())
                .noneMatch(type -> type != root && root.isAssignableFrom(type))).orElse(false);
    }

    boolean refresh(final GrailsRefreshSequencer.ChangedArtefact artefact) {
        if (artefact.loadedClass() != root || artefact.type() != GrailsArtefactType.OTHER
            || artefact.newlyCreated() || artefact.structural()) {
            return false;
        }
        try {
            final Field field = root.getDeclaredField("constraints");
            return Modifier.isStatic(field.getModifiers()) && field.trySetAccessible()
                && closure.isInstance(field.get(null)) && clearCache();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    boolean clearCache() {
        try {
            clear.invoke(null);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    private record Shape(int limit, byte[] bytes) { }

    // Recognize Groovy's single property(sizeKey: integer) map call. Reject any additional instruction,
    // helper, branch or validator. Re-emit the entire class with only that integer normalized.
    private static Shape shape(final Class<?> root, final Class<?> closure, final byte[] bytes)
        throws NoSuchFieldException {
        final ClassReader reader = new ClassReader(bytes);
        if (!reader.getClassName().equals(Type.getInternalName(closure))) {
            return null;
        }
        final Map<Integer, String> sites = GrailsRequestExecution.callSiteNames(reader);
        if (sites.size() != 1 || !sites.containsKey(0)
            || Modifier.isStatic(root.getDeclaredField(sites.get(0)).getModifiers())) {
            return null;
        }
        final ClassNode node = new ClassNode();
        reader.accept(node, 0);
        final MethodNode body = node.methods.stream().filter(m -> m.name.equals("doCall")
            && m.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;")).findFirst().orElseThrow();
        final var code = Arrays.stream(body.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        final int[] pattern = {Opcodes.NOP, Opcodes.INVOKESTATIC, Opcodes.ASTORE, Opcodes.ALOAD, Opcodes.LDC,
            Opcodes.AALOAD, Opcodes.ALOAD, Opcodes.ICONST_2, Opcodes.ANEWARRAY, Opcodes.DUP, Opcodes.ICONST_0,
            Opcodes.LDC, Opcodes.AASTORE, Opcodes.DUP, Opcodes.ICONST_1, -1, Opcodes.INVOKESTATIC,
            Opcodes.AASTORE, Opcodes.INVOKESTATIC, Opcodes.INVOKEINTERFACE, Opcodes.ARETURN};
        if (code.size() != pattern.length || !body.tryCatchBlocks.isEmpty()) {
            return null;
        }
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i] >= 0 && code.get(i).getOpcode() != pattern[i]) {
                return null;
            }
        }
        final Object key = ((LdcInsnNode) code.get(11)).cst;
        if (!("maxSize".equals(key) || "minSize".equals(key))
            || !calls(code.get(1), node.name, "$getCallSiteArray")
            || !calls(code.get(16), "java/lang/Integer", "valueOf")
            || !calls(code.get(18), "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "createMap")
            || !calls(code.get(19), "org/codehaus/groovy/runtime/callsite/CallSite", "callCurrent")) {
            return null;
        }
        final AbstractInsnNode value = code.get(15);
        final int limit = switch (value) {
            case InsnNode n when n.getOpcode() >= Opcodes.ICONST_0 && n.getOpcode() <= Opcodes.ICONST_5 ->
                n.getOpcode() - Opcodes.ICONST_0;
            case IntInsnNode n when n.getOpcode() == Opcodes.BIPUSH || n.getOpcode() == Opcodes.SIPUSH -> n.operand;
            case LdcInsnNode n when n.cst instanceof Integer number -> number;
            default -> -1;
        };
        if (limit < 0) {
            return null;
        }
        body.instructions.set(value, new InsnNode(Opcodes.ICONST_0));
        final ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return new Shape(limit, writer.toByteArray());
    }

    private static boolean calls(final AbstractInsnNode instruction, final String owner, final String name) {
        return instruction instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name);
    }
}
