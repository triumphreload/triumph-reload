package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.agent.ClassBytesCache;
import com.triumphinteractive.reload.agent.InstrumentationHolder;
import grails.boot.GrailsApp;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class GrailsNativeReloadOwnership {
    static final String PROPERTY = "triumph.reload.grails.native-reload";
    private static boolean installed;

    private GrailsNativeReloadOwnership() {
    }

    /** Returns whether this JVM has taken the development reloading of Grails out of {@code GrailsApp}. */
    static synchronized boolean claimed() {
        return installed;
    }

    static synchronized void configure(final boolean active) {
        if (!active || "keep".equalsIgnoreCase(System.getProperty(PROPERTY)) || installed) {
            return;
        }
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow(() ->
            new IllegalStateException("Disabling Grails native reload requires the Triumph javaagent"));
        final byte[] original = ClassBytesCache.agentCache()
            .get(GrailsApp.class.getClassLoader(), GrailsApp.class.getName()).orElseThrow(() ->
                new IllegalStateException("GrailsApp bytes unavailable; start with the Triumph javaagent"));
        disable(instrumentation, original);
        installed = true;
        System.getLogger(GrailsNativeReloadOwnership.class.getName()).log(System.Logger.Level.INFO,
            "Grails native development reload disabled by Triumph; use -D" + PROPERTY + "=keep to opt out.");
    }

    static void disable(final Instrumentation instrumentation, final byte[] original) {
        if (GrailsApp.isDevelopmentModeActive()) {
            throw new IllegalStateException("Triumph must claim Grails native reload before GrailsApp.run completes");
        }
        try {
            instrumentation.redefineClasses(new ClassDefinition(GrailsApp.class, withoutWatcher(original)));
        } catch (ClassNotFoundException | UnmodifiableClassException exception) {
            throw new IllegalStateException("Could not disable Grails native development reload", exception);
        }
    }

    static byte[] withoutWatcher(final byte[] original) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        final int[] matches = {0};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                                              final String signature, final String[] exceptions) {
                final MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (name.equals("enableDevelopmentModeWatch") && descriptor.equals(
                    "(Lgrails/util/Environment;Lorg/springframework/context/ConfigurableApplicationContext;[Ljava/lang/String;)V")) {
                    matches[0]++;
                    method.visitCode();
                    method.visitInsn(Opcodes.RETURN);
                    method.visitMaxs(0, 4);
                    method.visitEnd();
                    return null;
                }
                return method;
            }
        }, 0);
        if (matches[0] != 1) {
            throw new IllegalStateException("Unsupported GrailsApp watcher hook; cannot safely claim native reload");
        }
        return writer.toByteArray();
    }
}
