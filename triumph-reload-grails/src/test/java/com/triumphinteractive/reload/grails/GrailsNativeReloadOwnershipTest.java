package com.triumphinteractive.reload.grails;

import grails.boot.GrailsApp;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class GrailsNativeReloadOwnershipTest {
    @Test
    void replacesOnlyTheWatcherHookWithAnImmediateReturn() throws Exception {
        final byte[] original;
        try (var stream = GrailsApp.class.getResourceAsStream("GrailsApp.class")) {
            original = stream.readAllBytes();
        }
        final AtomicInteger redefinitions = new AtomicInteger();
        final Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {Instrumentation.class}, (proxy, method, args) -> {
                if (method.getName().equals("redefineClasses")) {
                    final var definitions = (java.lang.instrument.ClassDefinition[]) args[0];
                    assertEquals(GrailsApp.class, definitions[0].getDefinitionClass());
                    new ClassReader(definitions[0].getDefinitionClassFile()).accept(new ClassVisitor(Opcodes.ASM9) {
                        @Override
                        public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                                                          final String signature, final String[] exceptions) {
                            if (!name.equals("enableDevelopmentModeWatch")) {
                                return null;
                            }
                            return new MethodVisitor(Opcodes.ASM9) {
                                @Override
                                public void visitInsn(final int opcode) {
                                    assertEquals(Opcodes.RETURN, opcode);
                                    redefinitions.incrementAndGet();
                                }
                            };
                        }
                    }, 0);
                }
                return null;
            });
        GrailsNativeReloadOwnership.disable(instrumentation, original);
        assertEquals(1, redefinitions.get());
    }

    @Test
    void inactiveAndOptOutLaunchesDoNotRequireOrMutateInstrumentation() {
        GrailsNativeReloadOwnership.configure(false);
        System.setProperty("triumph.reload.grails.native-reload", "keep");
        try {
            GrailsNativeReloadOwnership.configure(true);
        } finally {
            System.clearProperty("triumph.reload.grails.native-reload");
        }
        assertThrows(IllegalStateException.class, () -> GrailsNativeReloadOwnership.configure(true));
    }
}
